import Foundation

setvbuf(stdout, nil, _IOLBF, 0)
nonisolated(unsafe) var failures = 0
func expect(_ ok: Bool, _ what: @autoclosure () -> String) {
    if !ok { failures += 1; print("FAIL \(what())") }
}

/// Connects by rejoining the saved session, plays `script`, and stops the tunnel.
@discardableResult
func play(hideOffline: Bool = false, offlineTry: Double = 0, _ script: (World, PacketTunnelProvider) -> Void) -> World {
    let w = World()
    World.current = w
    w.hideOffline = hideOffline
    w.offlineTry = offlineTry
    w.keychain["session"] = #"{"cookie":"stub","server":"example.invalid","url":"https://example.invalid/","user":"demo"}"#
    let provider = PacketTunnelProvider()
    var started = false
    provider.startTunnel(options: nil) { started = $0 == nil }
    w.advance(10)
    precondition(started && w.running, "not connected: \(w.log)")
    (w.tries, w.states, w.log, w.logSaves, w.clients, w.timers) = ([], [], [], 0, 0, 0)
    script(w, provider)
    provider.stopTunnel(with: .userInitiated) {}
    w.advance(1)
    expect(!w.running, "the run outlived the tunnel")
    return w
}
/// The reference (every try runs), then the provider as it is.
func both(offlineTry: Double = 0, _ script: (World, PacketTunnelProvider) -> Void) -> (World, World) {
    (play(hideOffline: true, offlineTry: offlineTry, script), play(offlineTry: offlineTry, script))
}
func withNetwork(_ w: World) -> [World.Try] { w.tries.filter(\.network) }

let hour = 3600.0

// A day offline.
do {
    var counts: [(Int, Int, Int, Int)] = []
    let (before, after) = both { w, _ in
        w.change(.none, after: 0)
        w.advance(24 * hour)
        counts.append((w.tries.count, w.clients, w.logSaves, w.timers))
        expect(w.states.count == 1 && w.states[0].hasSuffix("Reconnecting"), "offline states \(w.states)")
    }
    for (name, i) in [("rejoins", 0), ("OpenConnect clients", 1), ("log saves", 2), ("watchdog ticks", 3)] {
        func n(_ c: (Int, Int, Int, Int)) -> Int { [c.0, c.1, c.2, c.3][i] }
        print("24 h offline, \(name): \(n(counts[0])) → \(n(counts[1]))")
    }
    expect(before.tries.count > 1400, "\(before.tries.count) tries offline in the reference")
    expect((40...48).contains(after.tries.count), "\(after.tries.count) tries offline")
    for line in ["Network lost", "No network; waiting for one to rejoin the session"] {
        expect(after.log.filter { $0 == line }.count == 1, "'\(line)' logged once")
    }
}

// The network comes back and no path update says so.
for back in stride(from: hour, through: hour + 60, by: 7) {
    func script(_ w: World, _: PacketTunnelProvider) {
        w.change(.none, after: 0); w.advance(back)
        w.change(.internet, after: nil)
        let at = Int(w.now * 1000)
        w.advance(62)
        expect(w.states.last?.hasSuffix("Connected") == true, "back after \(back) s: \(w.states)")
        expect((w.tries.first(where: \.network)?.at ?? .max) - at <= 60_000, "tried within a minute")
    }
    let (before, after) = both(script)
    expect(withNetwork(before) == withNetwork(after), "same schedule after \(back) s")
    play(offlineTry: 1.5, script) // a try takes time to fail, so skipping it moves the schedule
}

// Any sign of a network keeps every retry.
for network in [World.Network.needsStarting, .noInternet, .joining] {
    let (before, after) = both { w, _ in
        w.change(.none, after: 0); w.advance(3000)
        w.change(network, after: 0); w.advance(600)
    }
    expect(withNetwork(before) == withNetwork(after) && withNetwork(after).count >= 9, "\(network): \(withNetwork(after).count) tries")
}

// Disconnect while waiting.
play { w, provider in
    w.change(.none, after: 0); w.advance(3 * hour)
    w.tries = []
    provider.stopTunnel(with: .userInitiated) {}
    expect(w.keychain["session"] == nil, "logged out at once")
    w.change(.internet, after: 0); w.advance(120)
    expect(w.tries.isEmpty, "no tries after a stop")
}

// Hours of random changes, with path updates that are late or never come: everything but
// the tries that had no network is the same, to the millisecond.
struct Random: RandomNumberGenerator {
    var state: UInt64
    mutating func next() -> UInt64 { // SplitMix64
        state &+= 0x9e3779b97f4a7c15
        var z = state
        z = (z ^ (z >> 30)) &* 0xbf58476d1ce4e5b9
        z = (z ^ (z >> 27)) &* 0x94d049bb133111eb
        return z ^ (z >> 31)
    }
}
func events(_ w: World) -> [String] {
    w.log.filter { line in !["Couldn't rejoin", "Trying to rejoin", "No network;"].contains { line.hasPrefix($0) } }
}
let trace = ProcessInfo.processInfo.environment["OFFLINE_REJOIN_TRACE"].map { path in
    FileManager.default.createFile(atPath: path, contents: nil)
    return FileHandle(forWritingAtPath: path)!
}
var skipped = 0, compared = 0
let seeds = 300
for seed in 1...seeds {
    let (before, after) = both { w, provider in
        var r = Random(state: UInt64(seed))
        func upTo(_ s: Double) -> Double { Double(Int.random(in: 0..<Int(s * 1000), using: &r)) / 1000 }
        func late() -> Double? {
            switch Int.random(in: 0..<4, using: &r) {
            case 0: nil
            case 1: upTo(90)
            default: upTo(0.3)
            }
        }
        for _ in 0..<25 {
            switch Int.random(in: 0..<12, using: &r) {
            case 0...3: w.change(.none, after: late())
            case 4...6: w.change(.internet, after: late())
            case 7: w.change([.needsStarting, .noInternet, .joining].randomElement(using: &r)!, after: late())
            case 8: w.server = Int.random(in: 0..<3, using: &r) == 0 ? .silent : .up
            case 9: if w.running { w.endRun(in: upTo(2)) }
            case 10: provider.sleep {}; w.sleep(upTo(4 * hour)); provider.wake()
            default:
                if Int.random(in: 0..<8, using: &r) == 0 { w.server = .refuses }
                else if Int.random(in: 0..<12, using: &r) == 0 { w.keychain["session"] = nil }
            }
            w.advance(upTo(Int.random(in: 0..<3, using: &r) == 0 ? hour : 200))
        }
    }
    for w in [before, after] { trace?.write(Data("\(seed)\t\(w.hideOffline)\t\(w.logins)\t\(w.tries)\t\(w.states)\t\(events(w))\n".utf8)) }
    expect(withNetwork(before) == withNetwork(after), "seed \(seed): the same rejoins")
    expect(before.states == after.states, "seed \(seed): the same states\n\(before.states)\n\(after.states)")
    expect(events(before) == events(after), "seed \(seed): the same log")
    expect(after.tries.count <= before.tries.count, "seed \(seed): no more tries")
    expect(before.logins + after.logins == 0, "seed \(seed): no login")
    skipped += before.tries.count - after.tries.count
    compared += withNetwork(after).count
}
print("\(seeds) random sequences: \(compared) rejoins with a network identical, \(skipped) without one skipped")
expect(skipped > seeds * 10 && compared > seeds * 2, "the sequences cover both")

print(failures == 0 ? "OK" : "\(failures) FAILED")
exit(failures == 0 ? 0 : 1)
