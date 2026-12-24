#!/bin/bash
# Run from the repo root on macOS. Compile the provider's actual decision paths
# with a fake Keychain, VPN client and notification center. No sockets or VPN.
set -eu
provider=ios/Tunnel/PacketTunnelProvider.swift
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
{
cat <<'SWIFT'
import Foundation
enum ConnectIntent { static var disconnected = false }
enum KeychainItem { static func isLocked(_ key: String) -> Bool { false } }
enum SavedSessionItem { static let account = "" }
enum SessionClock { static func clear() {} ; static func loggedIn() {} }
enum SharedKeychain { static func read() -> String? { "fake" } }
struct SavedSession {}
let OCB_SESSION_ENDED = -2, OCB_UNREACHABLE = -3
struct Warning { let title = "", body = ""; var content: Warning { self } }
enum HotspotProxy { static let settings = 0; static func notification(for: Int) -> Warning? { nil } }
struct UNUserNotificationCenter {
    static func current() -> Self { Self() }
    func add(_ warning: Warning, completion: (Error?) -> Void) { completion(nil) }
}
struct Store { func clear() {} }
final class Provider {
    let stopping = false, server = "", user = "", sessionStore = Store()
    var attempts = 0
    var cancelInRestore = false, retry = false, cancelInBackoff = false
    func saveSession(_ pointer: OpaquePointer, completion: () -> Void = {}) {}
    func failure(_ reason: String) -> Error { NSError(domain: "test", code: 1, userInfo: [NSLocalizedDescriptionKey: reason]) }
    func resume(_ saved: SavedSession, err: inout [CChar]) -> (OpaquePointer?, Int) {
        if cancelInRestore { ConnectIntent.disconnected = true }
        return (nil, OCB_SESSION_ENDED)
    }
    func log(_ text: String) {}
    func sleepUnlessStopping(_ seconds: Double) -> Bool {
        if cancelInBackoff { ConnectIntent.disconnected = true }
        return true
    }
    func finishSession() {}
    func newSession(server: String, user: String, password: String) -> OpaquePointer? { OpaquePointer(bitPattern: 1) }
    func connectWithDeadline(_ client: OpaquePointer, err: inout [CChar]) -> (Int, Bool) {
        attempts += 1
        return (retry && attempts == 1 ? OCB_UNREACHABLE : 0, false)
    }
SWIFT
for fn in startSession restore login loginRefusal; do
    sed -n "/^    private .*func $fn(/,/^    }$/p" "$provider"
done
cat <<'SWIFT'
    func check(_ name: String, _ expected: Int, manual: Bool = true, cancelled: Bool = false, restore: Bool = false, retry: Bool = false, backoff: Bool = false) -> Bool {
        ConnectIntent.disconnected = cancelled
        self.cancelInRestore = restore
        self.retry = retry
        self.cancelInBackoff = backoff
        var outcome = "connected"
        do { _ = try startSession(restore ? SavedSession() : nil, manual: manual) }
        catch { outcome = error.localizedDescription }
        let ok = attempts == expected && (!manual || outcome == (cancelled || restore || backoff ? "Cancelled." : "connected"))
        print(ok ? "PASS" : "FAIL", name, "login calls", attempts, "expected", expected, outcome)
        return ok
    }
}
let checks = [
    Provider().check("queued then cancelled", 0, cancelled: true),
    Provider().check("cancel during restore", 0, restore: true),
    Provider().check("cancel during retry wait", 1, retry: true, backoff: true),
    Provider().check("manual start", 1),
    Provider().check("retry without cancel", 2, retry: true),
    Provider().check("automatic start", 0, manual: false)
]
exit(checks.contains(false) ? 1 : 0)
SWIFT
} > "$work/main.swift"
swift "$work/main.swift"
