// Stand-ins that let the tunnel's own Swift sources compile and run in a Mac process, for
// stale-rejoin-test.swift. A declaration here shadows the framework's of the same name, so
// the sources under test are unmodified. No VPN, network, DNS or Keychain is touched.
import Foundation
import Network
import NetworkExtension
import Security

func now() -> Double { Double(clock_gettime_nsec_np(CLOCK_UPTIME_RAW)) / 1e9 }

// MARK: The network

struct NWPath {
    struct Interface { let name: String, type: NWInterface.InterfaceType }
    let status: Network.NWPath.Status, availableInterfaces: [Interface], gateways: [String]
    static let wifi = NWPath(status: .satisfied, availableInterfaces: [.init(name: "en0", type: .wifi)], gateways: ["192.0.2.1"])
    static let otherWifi = NWPath(status: .satisfied, availableInterfaces: [.init(name: "en0", type: .wifi)], gateways: ["198.51.100.1"])
    static let cellular = NWPath(status: .satisfied, availableInterfaces: [.init(name: "pdp_ip0", type: .cellular)], gateways: ["203.0.113.1"])
    static let none = NWPath(status: .unsatisfied, availableInterfaces: [], gateways: [])
}
final class NWPathMonitor {
    nonisolated(unsafe) private static var current: NWPathMonitor?
    nonisolated(unsafe) private static var path = NWPath.wifi
    private static let lock = NSLock()
    var pathUpdateHandler: ((NWPath) -> Void)?
    private var queue: DispatchQueue?
    init(prohibitedInterfaceTypes: [NWInterface.InterfaceType] = []) {}
    func start(queue: DispatchQueue) {
        self.queue = queue
        Self.lock.withLock { Self.current = self; deliver(Self.path) }
    }
    func cancel() { Self.lock.withLock { if Self.current === self { Self.current = nil } } }
    private func deliver(_ path: NWPath) { queue?.async { self.pathUpdateHandler?(path) } }
    /// iOS reports a path.
    static func report(_ path: NWPath) { lock.withLock { self.path = path; current?.deliver(path) } }
}

// MARK: OpenConnect

/// What a rejoin meets.
enum Meets {
    case ok(after: Double)      // it gets through, unless it's told to stop first
    case okAnyway(after: Double) // ... even if it's told to
    case refused                // the server no longer has that key
    case fails                  // e.g. a connection refused
    case hangs                  // until it's told to stop
    case stuck(for: Double)     // a lookup that nothing interrupts
}
final class Client {
    var stop: Character? // "x" logs out, "d" doesn't
    var kicked = false
    let changed = NSCondition()
    func tell(_ c: Character) { changed.withLock { if stop == nil { stop = c }; changed.broadcast() } }
    /// Waits, and returns early, false, if told to stop.
    func wait(_ seconds: Double) -> Bool {
        let end = Date() + seconds
        return changed.withLock {
            while stop == nil { if !changed.wait(until: end) { return true } }
            return false
        }
    }
}
/// What happened, in order.
enum Record {
    struct Event { let at: Double, what: String }
    private static let lock = NSLock()
    nonisolated(unsafe) private static var _events: [Event] = []
    nonisolated(unsafe) private static var next: (String) -> Meets = { _ in .ok(after: 0) }
    nonisolated(unsafe) private static var _resuming = 0, _mostResuming = 0, _clients = 0, _mostClients = 0
    static func add(_ what: String) { lock.withLock { _events.append(Event(at: now(), what: what)) } }
    static var events: [Event] { lock.withLock { _events } }
    static var most: (rejoins: Int, clients: Int) { lock.withLock { (_mostResuming, _mostClients) } }
    static var clients: Int { lock.withLock { _clients } }
    /// What rejoins meet from now on, by the cookie they present.
    static func meet(_ next: @escaping (String) -> Meets) { lock.withLock { self.next = next } }
    static func meet(_ all: Meets) { meet { _ in all } }
    fileprivate static func meets(_ cookie: String) -> Meets { lock.withLock { next }(cookie) }
    fileprivate static func resuming(_ n: Int) { lock.withLock { _resuming += n; _mostResuming = max(_mostResuming, _resuming) } }
    fileprivate static func clients(_ n: Int) { lock.withLock { _clients += n; _mostClients = max(_mostClients, _clients) } }
}
nonisolated(unsafe) private var running: Client?
private let runningLock = NSLock()
/// The connection ends by itself, as when the server closes it.
func endConnection() { runningLock.withLock { running }?.tell("e") }

private func client(_ s: OpaquePointer) -> Client { Unmanaged<Client>.fromOpaque(UnsafeRawPointer(s)).takeUnretainedValue() }
func ocb_new(_ server: String, _ user: String, _ password: String, _ second: String, _ log: ocb_log_fn?,
             _ event: ocb_event_fn?, _ ctx: UnsafeMutableRawPointer?) -> OpaquePointer? {
    Record.clients(1)
    return OpaquePointer(Unmanaged.passRetained(Client()).toOpaque())
}
func ocb_free(_ s: OpaquePointer) {
    Record.clients(-1)
    Unmanaged<Client>.fromOpaque(UnsafeRawPointer(s)).release()
}
func ocb_set_save_handler(_ s: OpaquePointer, _ save: ocb_save_fn?) {}
func ocb_connect(_ s: OpaquePointer, _ err: UnsafeMutablePointer<CChar>, _ count: Int) -> Int32 { Record.add("login"); return -1 }
func ocb_resume(_ s: OpaquePointer, _ url: String, _ cookie: String, _ name: String?, _ ip: String?,
                _ err: UnsafeMutablePointer<CChar>, _ count: Int) -> Int32 {
    Record.add("rejoin \(cookie)")
    Record.resuming(1)
    defer { Record.resuming(-1) }
    let c = client(s)
    var result: Int32 = -1
    switch Record.meets(cookie) {
    case .ok(let after): if c.wait(after) { result = 0 }
    case .okAnyway(let after): Thread.sleep(forTimeInterval: after); result = 0
    case .refused: result = OCB_SESSION_ENDED
    case .fails: break
    case .hangs: _ = c.wait(100)
    case .stuck(let seconds): Thread.sleep(forTimeInterval: seconds)
    }
    if result != 0 { strlcpy(err, "Couldn't reach the VPN server.", count) }
    Record.add(result == 0 ? "through" : result == OCB_SESSION_ENDED ? "refused" : "failed")
    return result
}
func ocb_run(_ s: OpaquePointer, _ fd: Int32, _ timeout: Int32) -> Int32 {
    let c = client(s)
    runningLock.withLock { running = c }
    Record.add("up")
    _ = c.wait(1000)
    runningLock.withLock { running = nil }
    Record.add("down")
    return -EINTR
}
func ocb_reconnect(_ s: OpaquePointer) { Record.add("kick") }
func ocb_cancel(_ s: OpaquePointer) { Record.add("cancel"); client(s).tell("x") }
func ocb_detach(_ s: OpaquePointer) { Record.add("detach"); client(s).tell("d") }
func ocb_cancel_unless_answered(_ s: OpaquePointer) -> Bool { false }
func ocb_session_saved(_ s: OpaquePointer, _ out: inout ocb_saved) -> Int32 { -1 } // what's saved stays as it is
func ocb_saved_free(_ saved: inout ocb_saved) {}
func ocb_get_config(_ s: OpaquePointer, _ out: inout ocb_config) -> Int32 { out.key = strdup("same"); return 0 }
func ocb_config_free(_ c: inout ocb_config) { free(c.key); c.key = nil }
func ocb_find_utun_fd() -> Int32 { 5 }

// MARK: iOS

class NEPacketTunnelProvider: NSObject {
    var protocolConfiguration: NEVPNProtocol = {
        let p = NETunnelProviderProtocol()
        (p.username, p.serverAddress) = ("demo", "192.0.2.10")
        return p
    }()
    var reasserting = false
    func startTunnel(options: [String: NSObject]?, completionHandler: @escaping (Error?) -> Void) {}
    func stopTunnel(with reason: NEProviderStopReason, completionHandler: @escaping () -> Void) {}
    func sleep(completionHandler: @escaping () -> Void) {}
    func wake() {}
    func setTunnelNetworkSettings(_ s: NETunnelNetworkSettings?, completionHandler: ((Error?) -> Void)?) { completionHandler?(nil) }
    func cancelTunnelWithError(_ error: Error?) { Record.add("ended") }
}
struct ControlCenter { static let shared = ControlCenter(); func reloadControls(ofKind: String) {} }
struct UNUserNotificationCenter {
    static func current() -> Self { .init() }
    func removeDeliveredNotifications(withIdentifiers: [String]) {}
    func add(_ request: Any, _ done: @escaping (Error?) -> Void) { done(nil) }
}
enum Keychain {
    private static let lock = NSLock()
    nonisolated(unsafe) private static var items: [String: Data] = [:]
    static subscript(_ account: String) -> Data? {
        get { lock.withLock { items[account] } }
        set { lock.withLock { items[account] = newValue } }
    }
    fileprivate static func account(_ q: CFDictionary) -> String { (q as NSDictionary)[kSecAttrAccount as String] as! String }
    fileprivate static func data(_ q: CFDictionary) -> Data { (q as NSDictionary)[kSecValueData as String] as! Data }
}
func SecItemCopyMatching(_ q: CFDictionary, _ out: UnsafeMutablePointer<AnyObject?>?) -> OSStatus {
    guard let d = Keychain[Keychain.account(q)] else { return errSecItemNotFound }
    out?.pointee = d as NSData
    return errSecSuccess
}
func SecItemUpdate(_ q: CFDictionary, _ a: CFDictionary) -> OSStatus {
    guard Keychain[Keychain.account(q)] != nil else { return errSecItemNotFound }
    Keychain[Keychain.account(q)] = Keychain.data(a)
    return errSecSuccess
}
func SecItemAdd(_ q: CFDictionary, _ out: UnsafeMutablePointer<AnyObject?>?) -> OSStatus {
    Keychain[Keychain.account(q)] = Keychain.data(q)
    return errSecSuccess
}
@discardableResult func SecItemDelete(_ q: CFDictionary) -> OSStatus {
    Keychain[Keychain.account(q)] = nil
    return errSecSuccess
}
