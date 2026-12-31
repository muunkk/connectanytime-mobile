// Runs the tunnel's real start (Tunnel/PacketTunnelProvider.swift) on this Mac, with the
// stand-ins in startup-retry-shims.swift for iOS, the network and the OpenConnect bridge.
// Checks when it tries to rejoin the saved session while the network is down, comes back,
// flaps or misbehaves, and that Connect logs in only when rejoining can't work. One case per process, in real time: scripts/test-startup-retry.sh
// runs them side by side.
import Foundation
import NetworkExtension

setvbuf(stdout, nil, _IOLBF, 0)

final class Start: @unchecked Sendable {
    let provider = PacketTunnelProvider()
    let done = DispatchSemaphore(value: 0)
    nonisolated(unsafe) var error: Error?
    nonisolated(unsafe) var finished: Double?

    init(manual: Bool = false, candidate: String? = nil, session: Bool = true) {
        let proto = NETunnelProviderProtocol()
        proto.username = "demo"
        proto.serverAddress = "vpn.example.invalid"
        provider.protocolConfiguration = proto
        if session {
            let saved = SavedSession(server: "vpn.example.invalid", user: "demo", url: "https://vpn.example.invalid/",
                                     cookie: "saved", dnsName: "vpn.example.invalid", ip: "192.0.2.1", candidate: candidate)
            KeychainItem.save(saved.json!, as: SavedSessionItem.account)
        }
        SharedKeychain.save("stub")
        Bridge.t0 = .now
        provider.startTunnel(options: manual ? [AppConfig.manualStartKey: true as NSNumber] : nil) { [self] e in
            error = e
            finished = Bridge.time
            done.signal()
        }
    }
    func stop(_ reason: NEProviderStopReason = .userInitiated) { provider.stopTunnel(with: reason) {} }
    /// How the start ended, or nil if it hasn't within `seconds`.
    @discardableResult func wait(_ seconds: Double) -> Bool { done.wait(timeout: .now() + seconds) == .success }
}

var failures = 0
func check(_ ok: Bool, _ what: String) {
    print("\(ok ? "ok  " : "FAIL") \(what)")
    if !ok { failures += 1 }
}
/// Strict timers: asyncAfter may be late by a tenth of the delay, which bunches events.
nonisolated(unsafe) var timers: [DispatchSourceTimer] = []
func at(_ t: Double, _ f: @escaping @Sendable () -> Void) {
    let timer = DispatchSource.makeTimerSource(flags: .strict, queue: .global(qos: .userInteractive))
    timer.schedule(deadline: .now() + max(0, t - Bridge.time), leeway: .nanoseconds(0))
    timer.setEventHandler(handler: f)
    timer.resume()
    timers.append(timer)
}
/// The network returns for good. The clock for "usable again" starts here.
nonisolated(unsafe) var usable = 0.0
@Sendable func back() { Net.lock.withLock { Net.works = true }; usable = Bridge.time; Net.report(.satisfied) }
var logins: [Double] { Bridge.lock.withLock { Bridge.logins } }
var clients: Int { Bridge.lock.withLock { Bridge.alive.count } }
var watchers: Int { Net.lock.withLock { Net.monitors.count + Net.lookups.count } }
var attempts: [Bridge.Attempt] { Bridge.lock.withLock { Bridge.attempts } }
var times: String { attempts.map { String(format: "%.2f", $0.at) }.joined(separator: " ") }
/// An attempt started at `t`, or up to 0.6 s later: when the waits polled every 0.25 s,
/// that's how far the schedule could drift by the last one.
func tried(at t: Double) -> Bool { attempts.contains { $0.at > t - 0.05 && $0.at < t + 0.6 } }
/// The scheduled attempts, when each fails at once.
func fullSchedule() -> Bool { [0, 5, 15, 30].allSatisfy { tried(at: $0) } }
func nothingLeft() {
    Thread.sleep(forTimeInterval: 0.2)
    let (monitors, lookups) = Net.lock.withLock { (Net.monitors.count, Net.lookups.count) }
    let (alive, misused) = Bridge.lock.withLock { (Bridge.alive.count, Bridge.misused) }
    check(monitors == 0 && lookups == 0, "no network monitor or lookup left (\(monitors), \(lookups))")
    check(alive == 0 && misused == 0, "every client freed, none used after (\(alive), \(misused))")
}
func failedLikeMain(_ s: Start) {
    check(s.finished.map { $0 > 29.9 && $0 < 30.9 } ?? false, "gave up on time (\(s.finished ?? -1))")
    check(KeychainItem.read(SavedSessionItem.account) != nil, "the saved session is kept")
    check(logins.isEmpty, "no login")
}

let cases: [(String, () -> Void)] = [
    ("returns-1s", { returns(1) }),
    ("returns-4s", { returns(4) }),
    ("returns-12s", { returns(12) }),
    ("no-path-events", {
        // Down throughout, and iOS never says a word: exactly the four scheduled attempts.
        Net.silent = true
        let s = Start()
        check(s.wait(33), "ended")
        check(attempts.count == 4 && fullSchedule(), "the four scheduled attempts, on time (\(times))")
        failedLikeMain(s); nothingLeft()
    }),
    ("already-satisfied", {
        // The path was fine all along; it's the server that can't be reached. Repeats of
        // the same path aren't a return.
        Net.status = .satisfied
        Bridge.onResume = { _ in .unreachable }
        let s = Start()
        for t in stride(from: 0.5, to: 29, by: 0.5) { at(t) { Net.report(.satisfied) } }
        check(s.wait(33), "ended")
        check(attempts.count == 4 && fullSchedule(), "the four scheduled attempts, on time (\(times))")
        failedLikeMain(s); nothingLeft()
    }),
    ("flaps", {
        // Up and down four times a second and never usable: one extra attempt in each
        // wait at most, and all the scheduled ones.
        Bridge.onResume = { _ in .unreachable }
        let s = Start()
        for i in 1..<116 { at(Double(i) * 0.25) { Net.report(i % 2 == 0 ? .unsatisfied : .satisfied) } }
        check(s.wait(33), "ended")
        check(fullSchedule(), "all four scheduled attempts, on time (\(times))")
        check(attempts.count <= 7, "at most three extra (\(attempts.count - 4))")
        failedLikeMain(s); nothingLeft()
    }),
    ("usable-later-than-reported", {
        // iOS reports the network a second in, but it only works from 4.5 s: the early
        // attempt fails, and the one at 5 s still gets through.
        let s = Start()
        at(1) { Net.report(.satisfied) }
        at(4.5) { Net.lock.withLock { Net.works = true } }
        check(s.wait(7) && s.error == nil, "connected")
        check(s.finished.map { $0 < 5.7 } ?? false && tried(at: 5), "on the 5 s attempt (\(times))")
        s.stop(); nothingLeft()
    }),
    ("no-dns-yet", {
        // The path is back but names don't resolve until 2 s: waits for that, rather than
        // spending the early attempt.
        Net.dns = false
        let s = Start()
        at(1) { Net.lock.withLock { Net.works = true }; Net.report(.satisfied) }
        at(2) { Net.names(true) }
        check(s.wait(7) && s.error == nil, "connected")
        check(attempts.count == 2 && attempts[1].at > 1.99 && attempts[1].at < 2.3, "once names resolve (\(times))")
        s.stop(); nothingLeft()
    }),
    ("lost-again-before-dns", {
        Net.dns = false
        let s = Start()
        at(1) { Net.report(.satisfied) }
        at(2) { Net.report(.unsatisfied) }
        at(2.5) { Net.names(true) }
        Thread.sleep(forTimeInterval: 4)
        check(attempts.count == 1, "no attempt on a network that has gone (\(times))")
        s.stop(); check(s.wait(1), "ended"); nothingLeft()
    }),
    ("early-attempt-hangs", {
        // The first network swallows the early attempt; a working one is there by 5 s.
        Bridge.onResume = { $0 == 0 || Bridge.time > 4.5 ? .normal : .hangs }
        let s = Start()
        at(1, back)
        check(s.wait(8) && s.error == nil, "connected")
        check(s.finished.map { $0 < 5.7 } ?? false && tried(at: 5), "the 5 s attempt isn't held up (\(times))")
        check(attempts.filter { $0.at < 4.5 }.dropFirst().allSatisfy { $0.stop == "detach" }, "the early one was detached, not logged out")
        s.stop(); nothingLeft()
    }),
    ("early-attempt-stuck-in-dns", {
        // As above, stuck in a name lookup, which a detach can't interrupt.
        Bridge.onResume = { $0 == 0 || Bridge.time > 4.5 ? .normal : .hangsInDNS(9) }
        let s = Start()
        at(1, back)
        check(s.wait(8) && s.error == nil, "connected")
        check(s.finished.map { $0 < 5.7 } ?? false && tried(at: 5), "the 5 s attempt isn't held up (\(times))")
        Thread.sleep(forTimeInterval: 5.5) // the lookup returns, long after
        check(clients == 1, "the stuck client is freed, the connected one isn't")
        s.stop(); nothingLeft()
    }),
    ("early-attempt-succeeds-at-the-deadline", { succeeds(at: 5) }),
    ("early-attempt-fails-at-the-deadline", { fails(at: 5) }),
    ("stuck-lookups-dont-pile-up", {
        Bridge.onResume = { _ in [1, 6, 16].contains(Int(Bridge.time)) ? .hangsInDNS(40) : .unreachable }
        let s = Start()
        for t in [1, 6, 16] as [Double] { at(t) { Net.report(.unsatisfied); Net.report(.satisfied) } }
        check(s.wait(33), "ended")
        check(fullSchedule(), "all four scheduled attempts, on time (\(times))")
        check(attempts.count <= 5, "no second early attempt after one was given up on (\(attempts.count - 4) extra)")
        failedLikeMain(s)
    }),
    ("no-early-attempt-after-one-hung", {
        // Likewise when it did end as soon as it was detached.
        Bridge.onResume = { _ in [1, 6, 16].contains(Int(Bridge.time)) ? .hangs : .unreachable }
        let s = Start()
        for t in [1, 6, 16] as [Double] { at(t) { Net.report(.unsatisfied); Net.report(.satisfied) } }
        check(s.wait(33), "ended")
        check(fullSchedule() && attempts.count <= 5, "all four scheduled attempts, on time, and one extra at most (\(times))")
        failedLikeMain(s); nothingLeft()
    }),
    ("refused", {
        // The server says the session is over. It's cleared, and an automatic start doesn't log in.
        Bridge.onResume = { $0 == 0 ? .unreachable : .refused }
        let s = Start(candidate: "newer")
        at(1, back)
        check(s.wait(7) && s.error != nil, "failed")
        check(attempts.map(\.cookie) == ["saved", "saved", "newer"], "the saved key, then the newer one, once")
        check(KeychainItem.read(SavedSessionItem.account) == nil, "the session is cleared")
        check(logins.isEmpty, "no login"); nothingLeft()
    }),
    ("captive-portal", {
        // The path is satisfied and names resolve, but the portal's certificate is refused
        // until you sign in at 12 s.
        Bridge.onResume = { _ in Bridge.time < 12 ? .unreachable : .normal }
        let s = Start()
        at(1, back)
        check(s.wait(18) && s.error == nil, "connected")
        check(tried(at: 5) && tried(at: 15) && attempts.count <= 5, "the scheduled attempts, one extra at most (\(times))")
        s.stop(); nothingLeft()
    }),
    ("stop-while-waiting", {
        let s = Start()
        Thread.sleep(forTimeInterval: 1.1)
        let t = Bridge.time
        s.stop()
        check(s.wait(2), "ended")
        check((s.finished ?? 99) - t < 0.05, String(format: "at once (%.1f ms)", ((s.finished ?? 99) - t) * 1000))
        Net.lock.withLock { Net.works = true }
        Net.reportLate(.satisfied) // after the stop
        Thread.sleep(forTimeInterval: 0.3)
        check(attempts.count == 1, "nothing tried after it")
        nothingLeft()
    }),
    ("stop-during-early-attempt", {
        Bridge.onResume = { $0 == 0 ? .unreachable : .hangsInDNS(3) }
        let s = Start()
        at(1, back)
        Thread.sleep(forTimeInterval: 1.5)
        s.stop()
        check(s.wait(0.3), "ended at once, though the lookup hasn't")
        Thread.sleep(forTimeInterval: 3)
        check(attempts.count == 2 && attempts[1].stop == "cancel", "nothing tried after it (\(times))")
        nothingLeft()
    }),
    ("sleep-while-waiting", {
        // The phone sleeps for an hour a second into the wait: due as soon as it wakes.
        ContinuousClock.canSleep = true
        let s = Start()
        at(1) { s.provider.sleep {} }
        at(1.2) { Net.lock.withLock { Net.works = true }; ContinuousClock.deviceSleeps(.seconds(3600)); s.provider.wake() }
        check(s.wait(3) && s.error == nil, "connected")
        check(attempts.count == 2 && attempts[1].at < 1.6, "on waking (\(times))")
        s.stop(); nothingLeft()
    }),
    ("sleep-during-early-attempt", {
        // It slept through the early attempt, whose connection is dead by now.
        ContinuousClock.canSleep = true
        Bridge.onResume = { $0 == 0 || Bridge.time > 1.9 ? .normal : .hangs }
        let s = Start()
        at(1, back)
        at(2) { ContinuousClock.deviceSleeps(.seconds(3600)) }
        check(s.wait(4) && s.error == nil && attempts.last!.at < 2.5, "the scheduled attempt goes ahead on waking (\(times))")
        s.stop(); nothingLeft()
    }),
    ("manual-login", {
        // No session, Connect tapped: three login attempts at fixed times, whatever
        // the path does.
        let s = Start(manual: true, session: false)
        for t in [0.5, 1.5, 4, 6] as [Double] { at(t) { Net.report(.unsatisfied); Net.report(.satisfied) } }
        check(s.wait(11), "ended")
        let l = logins
        check(l.count == 3 && l[1] > 2.95 && l[1] < 3.3 && l[2] > 8.95 && l[2] < 9.6, "three logins, at 0, 3 and 9 s")
        check(attempts.isEmpty, "nothing to rejoin"); nothingLeft()
    }),
    // Connect tapped with a saved session. The first login attempt never gets through; the
    // next are due 3 and 9 s in.
    ("manual-with-session", {
        SessionClock.loggedIn(at: Date(timeIntervalSince1970: 1000))
        let s = Start(manual: true)
        at(1, back)
        check(s.wait(11) && s.error == nil, "connected")
        check(attempts.last?.result == 0 && logins.count == 1, "rejoined before the second login (\(times))")
        check(SessionClock.loginAt == Date(timeIntervalSince1970: 1000), "it's still the old login's session")
        s.stop(); nothingLeft()
    }),
    ("manual-back-during-the-second-wait", {
        let s = Start(manual: true)
        at(5, back)
        check(s.wait(11) && s.error == nil, "connected")
        check(attempts.last?.result == 0 && logins.count == 2, "rejoined before the third login (\(times))")
        s.stop(); nothingLeft()
    }),
    ("manual-never-reached", {
        let s = Start(manual: true)
        check(s.wait(12) && s.error != nil, "failed")
        loginsOnTime(3)
        check(attempts.count > 3 && attempts.count <= 10, "at most nine more rejoins (\(times))")
        check(KeychainItem.read(SavedSessionItem.account) != nil, "the saved session is kept"); nothingLeft()
    }),
    ("manual-retry-hangs", {
        // Each retry connects to something that never answers: the logins don't wait for it.
        Bridge.onResume = { $0 == 0 ? .unreachable : .hangs }
        let s = Start(manual: true)
        check(s.wait(12), "ended")
        loginsOnTime(3)
        check(attempts.count == 3 && attempts.dropFirst().allSatisfy { $0.stop == "detach" }, "one in each wait, detached, not logged out (\(times))")
        nothingLeft()
    }),
    ("manual-retry-stuck-in-dns", {
        Bridge.onResume = { $0 == 0 ? .unreachable : .hangsInDNS(12) }
        let s = Start(manual: true)
        check(s.wait(12), "ended")
        loginsOnTime(3)
        check(attempts.count == 2, "no more while that lookup is stuck (\(times))")
        Thread.sleep(forTimeInterval: 4); nothingLeft()
    }),
    ("manual-retry-succeeds-at-the-deadline", {
        Bridge.onResume = { $0 == 0 ? .unreachable : .succeeds(after: 3 - Bridge.time) }
        Bridge.onLogin = { _ in Bridge.time < 2 ? OCB_UNREACHABLE : 0 }
        let s = Start(manual: true)
        check(s.wait(5) && s.error == nil, "connected")
        Thread.sleep(forTimeInterval: 0.2)
        let left = Bridge.lock.withLock { Bridge.alive }.compactMap(Bridge.client)
        check(left.count == 1 && left.allSatisfy { $0.stopped == nil }, "one connection, not detached")
        s.stop(); nothingLeft()
    }),
    ("manual-ended-while-waiting", {
        // The server is back, and has ended the session: one login, when it was due.
        Bridge.onResume = { $0 == 0 ? .unreachable : .refused }
        Bridge.onLogin = { _ in Bridge.time < 2 ? OCB_UNREACHABLE : 0 }
        let s = Start(manual: true)
        check(s.wait(5) && s.error == nil, "connected")
        loginsOnTime(2)
        check(attempts.count == 2, "not asked again once it has answered (\(times))")
        s.stop(); nothingLeft()
    }),
    ("manual-answered", { answered(.answered) }),
    ("manual-ended", { answered(.refused) }),
    ("manual-candidate", {
        // The server refuses the saved key, and the answer about the newer one is lost.
        Bridge.onResume = { [.refused, .unreachable, .refused][min($0, 2)] }
        let first = Bridge.onResume
        Bridge.onResume = { $0 < 3 ? first($0) : .succeeds(after: 0.02) }
        let s = Start(manual: true, candidate: "newer")
        check(s.wait(3) && s.error == nil, "connected")
        check(attempts.map(\.cookie) == ["saved", "newer", "saved", "newer"] && logins.count == 1, "both keys again, and no second login")
        s.stop(); nothingLeft()
    }),
    ("manual-login-fails", {
        // A wrong password, or Duo denied: said at once, with nothing tried after it.
        Bridge.loginResult = -1
        let s = Start(manual: true)
        check(s.wait(2) && s.error != nil, "failed at once")
        Thread.sleep(forTimeInterval: 4)
        check(attempts.count == 1 && logins.count == 1, "one login, and no rejoin after it"); nothingLeft()
    }),
    ("manual-stop-between-retries", { stops(at: 1.2, during: .unreachable) }),
    ("manual-stop-during-a-retry", { stops(at: 1.2, during: .hangs) }),
    ("manual-stop-during-a-lookup", { stops(at: 1.2, during: .hangsInDNS(3)) }),
    ("manual-stop-in-the-second-wait", { stops(at: 5.2, during: .hangs) }),
    ("interfaces", {
        let s = Start()
        at(0.5, back)
        check(s.wait(7) && s.error == nil, "connected")
        Thread.sleep(forTimeInterval: 0.2)
        check(Net.lock.withLock { Net.prohibited } == [.other, .loopback], "the tunnel's own interface and loopback don't count")
        s.stop(); nothingLeft()
    }),
]

/// `n` logins, when they're due without any rejoin in between. The first follows a rejoin.
func loginsOnTime(_ n: Int) {
    let l = logins, due = [0.0, 3, 9]
    check(l.count == n && zip(l, due).allSatisfy { $0 > $1 - 0.05 && $0 < $1 + 0.6 },
          "\(n) logins, on time (\(l.map { String(format: "%.2f", $0) }.joined(separator: " ")))")
}

/// The server answers the first rejoin, so there's nothing more to ask it.
func answered(_ reply: Reply) {
    Bridge.onResume = { _ in reply }
    let s = Start(manual: true)
    check(s.wait(12), "ended")
    loginsOnTime(3)
    check(attempts.count == 1, "one rejoin (\(times))"); nothingLeft()
}

/// Disconnect while Connect keeps trying the saved session.
func stops(at t: Double, during reply: Reply) {
    Bridge.onResume = { $0 == 0 ? .unreachable : reply }
    let s = Start(manual: true)
    Thread.sleep(forTimeInterval: t)
    let (tries, before, now) = (attempts.count, logins.count, Bridge.time)
    s.stop()
    check(s.wait(2) && s.error != nil && s.finished! - now < 0.3, "ended at once")
    Thread.sleep(forTimeInterval: 4)
    check(attempts.count == tries && logins.count == before && tries > 1, "nothing tried after it (\(times))")
    check(KeychainItem.read(SavedSessionItem.account) == nil, "logged out"); nothingLeft()
}

/// An early attempt that gets through just as the scheduled one is due. Whichever wins,
/// there's one connection, and it's never one that was told to stop.
func succeeds(at t: Double) {
    Bridge.onResume = { $0 == 1 ? .succeeds(after: t - Bridge.time) : .normal }
    let s = Start()
    at(1, back)
    check(s.wait(8) && s.error == nil && s.finished! < 5.7, "connected on time (\(times))")
    Thread.sleep(forTimeInterval: 0.2)
    let left = Bridge.lock.withLock { Bridge.alive }.compactMap(Bridge.client)
    check(left.count == 1 && left.allSatisfy { $0.stopped == nil }, "one connection, not detached")
    s.stop(); nothingLeft()
}

/// An early attempt that fails just as the scheduled one starts: it frees its own client,
/// not the scheduled one's, which is still connecting.
func fails(at t: Double) {
    Bridge.onResume = { i in
        if i == 1 { Thread.sleep(forTimeInterval: max(0, t - Bridge.time)); return .unreachable }
        return i == 0 ? .unreachable : .succeeds(after: 0.2)
    }
    let s = Start()
    at(1, back)
    check(s.wait(8) && s.error == nil && s.finished! < 5.9, "connected on time (\(times))")
    Thread.sleep(forTimeInterval: 0.2)
    let left = Bridge.lock.withLock { Bridge.alive }.compactMap(Bridge.client)
    check(left.count == 1 && left.allSatisfy { $0.stopped == nil }, "the scheduled attempt's client is still there")
    s.stop(); nothingLeft()
}

func returns(_ t: Double) {
    let s = Start()
    at(t, back)
    check(s.wait(20) && s.error == nil, "connected")
    let next = attempts.last { $0.at >= usable }!
    check(next.at - usable < 0.1, String(format: "tried %.1f ms after the network returned", (next.at - usable) * 1000))
    check(logins.isEmpty, "no login")
    s.stop(); nothingLeft()
}

let args = CommandLine.arguments
switch args.dropFirst().first {
case "list": cases.forEach { print($0.0) }
case "bench": // bench <seconds>: ms from the network's return to the next attempt
    let s = Start()
    at(Double(args[2])!, back)
    _ = s.wait(40)
    print(String(format: "%.3f", (attempts.last { $0.at >= usable }!.at - usable) * 1000))
case "edge", "edge-fails": // ms around the deadline
    (args[1] == "edge" ? succeeds : fails)(5 + Double(args[2])! / 1000); print("attempts \(attempts.count)"); exit(failures == 0 ? 0 : 1)
case "random": // random <seed>: a start under random path events, as one line to compare
    var seed = UInt64(args[2])! &* 0x9E3779B97F4A7C15 | 1
    func r(_ n: Int) -> Int { seed ^= seed << 13; seed ^= seed >> 7; seed ^= seed << 17; return Int(seed % UInt64(n)) }
    let manual = r(5) == 0, session = !manual || r(2) == 0
    let good = r(3) == 0 ? 1e9 : Double(r(32000)) / 1000 // when the server becomes reachable
    let hang = r(4), stall = Double(r(30000)) / 1000 // attempts in the 3 s from here hang
    Bridge.onResume = { _ in
        let t = Bridge.time
        if hang < 2, t >= stall, t < stall + 3 { return hang == 0 ? .hangs : .hangsInDNS(4) }
        return t >= good ? .succeeds(after: 0.02) : .unreachable
    }
    let events = (0..<(20 + r(200))).map { _ in (Double(r(31000)) / 1000, r(2) == 0) }
    let s = Start(manual: manual, session: session)
    for (t, up) in events { at(t) { Net.report(up ? .satisfied : .unsatisfied) } }
    let ended = s.wait(70)
    let connected = ended && s.error == nil
    s.stop()
    Thread.sleep(forTimeInterval: 4.3)
    print(args[2], manual ? "manual" : "auto", hang < 2 ? "hangs" : "fails", connected ? "connected" : "failed",
          String(format: "%.2f", s.finished ?? -1), attempts.count, logins.count,
          watchers, clients, Bridge.lock.withLock { Bridge.misused })
case let name?:
    guard let c = cases.first(where: { $0.0 == name }) else { print("no such case: \(name)"); exit(2) }
    c.1()
    exit(failures == 0 ? 0 : 1)
default: print("usage: startup-retry-test list | <case> | bench <seconds> | edge[-fails] <ms> | random <seed>"); exit(2)
}
exit(0)
