// Runs the tunnel's real PacketTunnelProvider against a stand-in network and OpenConnect
// (stale-rejoin-shims.swift): once the VPN's connection has ended and the app is rejoining
// the session by itself, what a network change does to a rejoin that's stuck, and when the
// next one comes. One case per process, in real time. See scripts/test-stale-rejoin.sh.
import Foundation
import NetworkExtension

setvbuf(stdout, nil, _IOLBF, 0)
var failed = false
func expect(_ ok: Bool, _ what: @autoclosure () -> String) {
    if !ok { failed = true; print("FAIL \(what())") }
}
func wait(_ seconds: Double) { Thread.sleep(forTimeInterval: seconds) }

let provider = PacketTunnelProvider()
let session = Data(#"{"cookie":"a","candidate":"b","server":"192.0.2.10","url":"https://192.0.2.10/","user":"demo"}"#.utf8)
/// Times are from here: the last mark().
var zero = 0.0
func mark() { zero = now() }
func times(_ what: String) -> [Double] { Record.events.filter { $0.at >= zero && $0.what.hasPrefix(what) }.map { $0.at - zero } }
func count(_ what: String) -> Int { times(what).count }
/// Rejoins began at these times, give or take what a busy Mac adds. Dispatch lets its
/// timers slip in proportion to their length.
func expectRejoins(_ at: [Double], line: Int = #line) {
    let got = times("rejoin a")
    let ok = got.count == at.count && zip(got, at).allSatisfy { $0 > $1 - 0.1 && $0 < $1 * 1.1 + 0.7 }
    expect(ok, "line \(line): rejoins at \(got.map { String(format: "%.2f", $0) }), expected \(at)")
}
/// It's up on one connection, which nothing has told to reconnect or stop since the mark.
func expectUpOnce(line: Int = #line) {
    expect(count("up") == 1 && count("kick") == 0 && Record.clients == 1, "line \(line): up \(count("up")), kicked \(count("kick")), clients \(Record.clients)")
}
func printEvents() { for e in Record.events { print(String(format: "  %+.2f %@", e.at - zero, e.what)) } }
/// The connection ends, and rejoins then meet this.
func drop(into meets: Meets) {
    Record.meet(meets)
    mark()
    endConnection()
}
func report(_ path: NWPath) { NWPathMonitor.report(path) }

struct Random: RandomNumberGenerator { // SplitMix64
    var state: UInt64
    mutating func next() -> UInt64 {
        state &+= 0x9e3779b97f4a7c15
        var z = state
        z = (z ^ (z >> 30)) &* 0xbf58476d1ce4e5b9
        z = (z ^ (z >> 27)) &* 0x94d049bb133111eb
        return z ^ (z >> 31)
    }
}
func random(_ seed: Int) {
    var r = Random(state: UInt64(seed))
    func upTo(_ s: Double) -> Double { Double(Int.random(in: 0..<Int(s * 1000), using: &r)) / 1000 }
    drop(into: .hangs)
    for _ in 0..<6 {
        wait(Bool.random(using: &r) ? upTo(0.5) : 1.5 + upTo(1.5)) // often about when a change settles
        Record.meet([.hangs, .hangs, .fails, .ok(after: upTo(3)), .okAnyway(after: upTo(3)), .stuck(for: upTo(3))].randomElement(using: &r)!)
        report([.wifi, .otherWifi, .cellular, .none].randomElement(using: &r)!)
        if Int.random(in: 0..<3, using: &r) == 0 { endConnection() }
    }
    report(.none)
    wait(upTo(3))
    Record.meet(.ok(after: 0.1))
    mark()
    report(.cellular)
    wait(7)
    let tries = times("rejoin a") + times("kick")
    // At the settled moment, plus one that the waits between tries may have begun before it.
    expect(tries.contains { $0 > 1.9 && $0 < 2.7 } || times("through").first ?? 9 < 2, "nothing came of the last change: \(tries)")
    expect(tries.count <= 2, "\(tries.count) reconnects after one change: \(tries)")
    expect(Record.clients == 1, "\(Record.clients) clients")
}

let cases: [(String, () -> Void)] = [
    ("network-change", {
        drop(into: .hangs); wait(1)
        Record.meet(.ok(after: 0.1)); mark(); report(.cellular); wait(7)
        expectRejoins([2]); expectUpOnce()
        expect(count("detach") == 1, "told to stop \(count("detach")) times")
    }),
    ("flapping", {
        drop(into: .hangs); wait(1)
        for path in [NWPath.cellular, .otherWifi, .none, .wifi, .none] { report(path); wait(0.7) }
        expectRejoins([0])
        Record.meet(.ok(after: 0.1)); mark(); report(.cellular); wait(7)
        expectRejoins([2]); expectUpOnce()
    }),
    // Each is left long enough to settle, and none works but the last. A retry with no wait
    // of its own must not run as well as the one for the change.
    ("dead-networks-in-a-row", {
        drop(into: .hangs); wait(1); mark()
        for path in [NWPath.cellular, .otherWifi, .wifi] { report(path); wait(2.6) }
        expectRejoins([2, 4.6, 7.2])
        Record.meet(.ok(after: 0.1)); mark(); report(.cellular); wait(7)
        expectRejoins([2]); expectUpOnce()
    }),
    // The first change's reconnect comes due while a rejoin holds the queue, then another
    // network comes. That's one more try, not one for each.
    ("newer-change-while-blocked", {
        drop(into: .fails); wait(4.2)
        Record.meet(.hangs); report(.otherWifi); wait(2.6)
        expectRejoins([0, 5])
        Record.meet(.ok(after: 0.1)); mark(); report(.cellular); wait(7)
        expectRejoins([2]); expectUpOnce()
    }),
    // It's on the new network already, only slow.
    ("began-after-the-change", {
        drop(into: .fails); wait(4.5)
        Record.meet(.ok(after: 3)); mark(); report(.cellular); wait(6)
        expectRejoins([0.5])
        expect(count("detach") == 0 && count("up") == 1, "it was cut off")
    }),
    ("no-change", {
        drop(into: .hangs); wait(1)
        for _ in 0..<3 { report(.wifi); wait(1.2) }
        report(.none); wait(4) // nothing to rejoin on
        expectRejoins([0]); expect(count("detach") == 0, "it was cut off")
        Record.meet(.ok(after: 0.1)); mark(); report(.wifi); wait(5)
        expectRejoins([2]); expectUpOnce()
    }),
    // Its connection is on the old network, and the command to stop would end it at once.
    ("through-just-as-it-is-cut", {
        drop(into: .okAnyway(after: 3.2)); wait(1)
        mark(); report(.cellular); wait(1.5)
        Record.meet(.ok(after: 0.1)); wait(5)
        expectRejoins([2.2]); expectUpOnce()
    }),
    // One that can't be interrupted is waited for, not left running beside the next.
    ("lookup-that-cannot-be-stopped", {
        drop(into: .stuck(for: 5)); wait(1)
        Record.meet(.ok(after: 0.1)); mark(); report(.cellular); wait(8)
        expectRejoins([4]); expectUpOnce()
    }),
    // Cutting off the newer key's try loses neither key.
    ("candidate-key", {
        Record.meet { $0 == "a" ? .refused : .hangs }; mark(); endConnection(); wait(1)
        expect(Keychain["session"] == session, "the saved session changed")
        Record.meet { $0 == "a" ? .refused : .ok(after: 0.1) }; mark(); report(.cellular); wait(6)
        expectRejoins([2]); expect(count("rejoin b") == 1, "the newer key wasn't tried once"); expectUpOnce()
        expect(Keychain["session"] == session, "the saved session changed")
    }),
    ("session-over", {
        drop(into: .hangs); wait(1)
        Record.meet(.refused); mark(); report(.cellular); wait(5)
        expectRejoins([2])
        expect(count("ended") == 1 && Keychain["session"] == nil && Record.clients == 0, "it didn't end")
    }),
    ("disconnect", {
        drop(into: .hangs); wait(1)
        report(.cellular); wait(1); mark()
        provider.stopTunnel(with: .userInitiated) {}
        expect(now() - zero < 0.2, "it took \(now() - zero) s")
        wait(0.3); expect(Record.clients == 0, "the client is still there")
        wait(3)
        expect(count("cancel") == 1 && count("detach") == 0 && count("rejoin") == 0, "not just a logout")
        expect(Keychain["session"] == nil, "the session is still saved")
    }),
    ("stopped-by-ios-after-a-cut", {
        drop(into: .hangs); wait(1)
        report(.cellular); wait(2.5); report(.wifi); wait(0.5); mark()
        provider.stopTunnel(with: .sleep) {}
        wait(0.3); expect(Record.clients == 0, "the client is still there")
        wait(3)
        expect(count("detach") == 1 && count("rejoin") == 0, "not just one stop")
        expect(Keychain["session"] == session, "the session wasn't kept")
    }),
    ("waits-on-a-network-that-fails", {
        drop(into: .fails); wait(22)
        expectRejoins([0, 5, 10, 15, 20])
    }),
    ("waits-offline", {
        report(.none); wait(0.5)
        drop(into: .fails); wait(22)
        expectRejoins([0, 5, 15])
    }),
    // Each of those is a new tunnel on the server.
    ("waits-while-connections-drop", {
        drop(into: .ok(after: 0))
        wait(0.3); endConnection()
        wait(6); endConnection() // a second or less after it's up again
        wait(12)
        expectRejoins([0, 5.3, 16.3])
    }),
] + (1...12).map { seed in ("random-\(seed)", { random(seed) }) }

guard CommandLine.arguments.count == 2 else { fatalError("usage: test list | <case>") }
if CommandLine.arguments[1] == "list" { print(cases.map(\.0).joined(separator: "\n")); exit(0) }
let run = cases.first { $0.0 == CommandLine.arguments[1] }!.1

Thread {
    wait(60) // no case takes half that
    print("FAIL still running after 60 s")
    printEvents()
    exit(3)
}.start()
Keychain["session"] = session
let started = DispatchSemaphore(value: 0)
var startError: Error?
provider.startTunnel(options: nil) { startError = $0; started.signal() }
guard started.wait(timeout: .now() + 10) == .success, startError == nil else { print("FAIL it didn't start"); exit(2) }
wait(0.5)
run()
let most = Record.most
expect(most.rejoins <= 1 && most.clients <= 1, "\(most.rejoins) rejoins and \(most.clients) clients at once")
expect(!Record.events.contains { $0.what == "login" }, "it logged in")
if failed { printEvents() }
exit(failed ? 1 : 0)
