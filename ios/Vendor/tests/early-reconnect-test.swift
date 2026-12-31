// Runs the tunnel's real PacketTunnelProvider against a stand-in network and OpenConnect
// (early-reconnect-shims.swift): when it reconnects after a network change, and that an
// early try costs nothing when the network isn't ready or changes again. One case per
// process, in real time. See scripts/test-early-reconnect.sh.
import Foundation
import NetworkExtension

setvbuf(stdout, nil, _IOLBF, 0)
var failed = false
func expect(_ ok: Bool, _ what: @autoclosure () -> String) {
    if !ok { failed = true; print("FAIL \(what())") }
}
func wait(_ seconds: Double) { Thread.sleep(forTimeInterval: seconds) }

let provider = PacketTunnelProvider()
var zero = 0.0 // times are from the last change()
func times(_ what: String) -> [Double] { Record.events.filter { $0.at >= zero && $0.what == what }.map { $0.at - zero } }
/// These happened at these times, give or take what a busy Mac adds.
func expect(_ what: String, _ at: [Double], line: Int = #line) {
    let got = times(what)
    expect(got.count == at.count && zip(got, at).allSatisfy { $0 > $1 - 0.1 && $0 < $1 + 0.7 },
           "line \(line): \(what) at \(got.map { String(format: "%.2f", $0) }), expected \(at)")
}
let works = Net.works(tcp: 0.05, tls: 0.05, answer: 0.05)
func change(_ path: NWPath, _ net: Net = works) {
    Record.net = net
    zero = now()
    NWPathMonitor.report(path)
}
/// No network, and then this one.
func back(_ net: Net = works) { NWPathMonitor.report(.none); wait(0.05); change(.cellular, net) }

let cases: [(String, () -> Void)] = [
    ("after-no-network", { back(); wait(4); expect("CONNECT", [0.6]); expect("kick", [0.5]) }),
    // Too far away, or found out too late: as before.
    ("slow-server", { back(.works(tcp: 0.1, tls: 0.1, answer: 0.1)); wait(4); expect("probe", [0.5]); expect("kick", [2]) }),
    ("slow-lookup", { back(.slowLookup(0.9)); wait(4); expect("probe", [0.5]); expect("kick", [2]) }),
    ("changes-just-before", { change(.otherWifi); wait(4); back(); wait(4); expect("probe", []); expect("kick", [2]) }),
    // The old connection may still work, and more changes may follow.
    ("direct-change", { change(.cellular); wait(4); expect("CONNECT", [2.1]); expect("kick", [2]); expect("probe", []) }),
    ("same-network-again", { back(); wait(1); NWPathMonitor.report(.cellular); wait(4); expect("CONNECT", [0.6]) }),
    // The network doesn't work yet, so the old connection is left alone until the usual try.
    ("refused-at-first", { back(.refuses); wait(1); Record.net = works; wait(4); expect("CONNECT", [2.1]); expect("kick", [2]) }),
    ("silent-at-first", { back(.swallows); wait(1); Record.net = works; wait(4); expect("CONNECT", [2.1]); expect("kick", [2]) }),
    // The usual try comes when it always did.
    ("early-one-hangs", { back(.losesNext); wait(1); Record.net = works; wait(4); expect("CONNECT", [2.1]); expect("kick", [0.5, 2]) }),
    // A network that swallows the handshake: the usual try comes when it always did.
    ("handshake-stalls", {
        back(.stallsInTLS(60)); wait(1); Record.net = works; wait(4)
        expect("CONNECT", [2.1]); expect("handshake", [0.5, 2])
        wait(7); back(); wait(4) // no more early tries
        expect("CONNECT", [2.1]); expect("handshake", [2])
    }),
    // Its CONNECT failed after the 2 s, so the usual try is overdue.
    ("connect-fails-late", { back(.dropsConnect(after: 2)); wait(1); Record.net = works; wait(4); expect("CONNECT", [0.5, 2.6]); expect("cut", []) }),
    ("change-while-connecting", {
        back(.losesNext); wait(1); change(.wifi); wait(4)
        expect("CONNECT", [2.1]); expect("handshake", [2])
    }),
    // Its CONNECT must wait for the reconnect that replaces it, and then never leave.
    ("change-during-handshake", {
        back(.works(tcp: 0.05, tls: 0.6, answer: 0.1)); wait(0.8); change(.wifi); wait(4)
        expect("CONNECT", [2.1])
    }),
    ("stop-while-held", {
        back(.works(tcp: 0.05, tls: 0.6, answer: 0.1)); wait(0.8); change(.wifi); wait(1)
        let done = DispatchSemaphore(value: 0)
        provider.stopTunnel(with: .userInitiated) { done.signal() }
        expect(done.wait(timeout: .now() + 1) == .success, "the stop didn't return")
        wait(1)
        expect("CONNECT", []); expect("down", [1])
    }),
    // No answer to its CONNECT: the 2 s don't cut it.
    ("unanswered", { back(.neverAnswers); wait(5); expect("CONNECT", [0.5]); expect("cut", []); expect("kick", [0.5]) }),
    // One wasted key, and never another until the VPN is started again.
    ("change-after-connect", {
        back(); wait(1); change(.wifi); wait(3); expect("CONNECT", [2.1])
        wait(8); back(); wait(3); expect("CONNECT", [2.1])
    }),
]

guard CommandLine.arguments.count == 2 else { fatalError("usage: test list | <case>") }
if CommandLine.arguments[1] == "list" { print(cases.map(\.0).joined(separator: "\n")); exit(0) }
let run = cases.first { $0.0 == CommandLine.arguments[1] }!.1

Thread { wait(40); print("FAIL still running after 40 s"); exit(3) }.start()
Keychain["session"] = Data(#"{"cookie":"a","server":"192.0.2.10","url":"https://192.0.2.10:8443/","user":"demo"}"#.utf8)
let started = DispatchSemaphore(value: 0)
var startError: Error?
provider.startTunnel(options: nil) { startError = $0; started.signal() }
guard started.wait(timeout: .now() + 10) == .success, startError == nil else { print("FAIL it didn't start"); exit(2) }
wait(0.5)
run()
expect(!Record.events.contains { $0.what == "login" }, "it logged in")
if failed { for e in Record.events { print(String(format: "  %+.2f %@", e.at - zero, e.what)) } }
exit(failed ? 1 : 0)
