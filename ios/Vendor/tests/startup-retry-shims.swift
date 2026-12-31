// Stand-ins that let the tunnel's own Swift sources compile and run in a Mac process, for
// startup-retry-test.swift. A declaration here shadows the framework's of the same name,
// so the sources under test are unmodified. No VPN, network, DNS or Keychain is touched.
import Foundation
import Network
import NetworkExtension
import Security

// MARK: The clock, which a test can move as if the phone had slept.

struct ContinuousClock {
    typealias Instant = Swift.ContinuousClock.Instant
    nonisolated(unsafe) private static var slept: Duration = .zero
    nonisolated(unsafe) static var canSleep = false
    private static let lock = NSLock()
    static var now: Instant { lock.withLock { Swift.ContinuousClock.now + slept } }
    static func deviceSleeps(_ d: Duration) { lock.withLock { slept += d } }
    func sleep(until: Instant, tolerance: Duration?) async throws {
        guard Self.canSleep else { return try await Swift.ContinuousClock().sleep(until: until, tolerance: tolerance) }
        while Self.now < until { try await Task.sleep(for: .milliseconds(2)) }
    }
}

// MARK: The network

struct FakePath {
    let status: Network.NWPath.Status
    var availableInterfaces: [NWInterface] { [] }
    var gateways: [Network.NWEndpoint] { [] }
}

/// What the phone's network does. Everything is under `lock`.
enum Net {
    static let lock = NSLock()
    nonisolated(unsafe) static var status: Network.NWPath.Status = .unsatisfied // what iOS reports
    nonisolated(unsafe) static var works = false     // whether the VPN server can be reached
    nonisolated(unsafe) static var dns = true        // whether names resolve while `status` is satisfied
    nonisolated(unsafe) static var silent = false    // no path update is ever delivered
    nonisolated(unsafe) static var monitors: [NWPathMonitor] = []
    nonisolated(unsafe) static var lookups: [NWConnection] = []
    nonisolated(unsafe) static var allMonitors: [NWPathMonitor] = [] // cancelled ones too
    nonisolated(unsafe) static var prohibited: Set<NWInterface.InterfaceType> = [.other, .loopback]

    static func report(_ s: Network.NWPath.Status) {
        let (m, l) = lock.withLock { status = s; return (monitors, lookups) }
        m.forEach { $0.deliver(s) }
        l.forEach { $0.check() }
    }
    static func names(_ resolve: Bool) {
        lock.withLock { dns = resolve; return lookups }.forEach { $0.check() }
    }
    /// An update that was already on its way when its monitor was cancelled.
    static func reportLate(_ s: Network.NWPath.Status) { lock.withLock { allMonitors }.forEach { $0.deliver(s) } }
}

final class NWPathMonitor: @unchecked Sendable {
    var pathUpdateHandler: ((FakePath) -> Void)?
    private var queue: DispatchQueue?
    init(prohibitedInterfaceTypes: [NWInterface.InterfaceType] = []) {
        Net.lock.withLock { Net.prohibited.formIntersection(prohibitedInterfaceTypes) }
    }
    func start(queue: DispatchQueue) {
        self.queue = queue
        let s = Net.lock.withLock { Net.monitors.append(self); Net.allMonitors.append(self); return Net.status }
        deliver(s) // like the real one: first of all, where things stand
    }
    func deliver(_ s: Network.NWPath.Status) {
        guard !Net.lock.withLock({ Net.silent }) else { return }
        queue?.async { self.pathUpdateHandler?(FakePath(status: s)) }
    }
    func cancel() { Net.lock.withLock { Net.monitors.removeAll { $0 === self } } }
}

/// Ready once the name resolves, as a UDP connection is.
final class NWConnection: @unchecked Sendable {
    enum State { case setup, waiting(NWError), preparing, ready, failed(NWError), cancelled }
    var stateUpdateHandler: ((State) -> Void)?
    private var queue: DispatchQueue?
    init(host: Network.NWEndpoint.Host, port: Network.NWEndpoint.Port, using: NWParameters) {
        precondition(using.defaultProtocolStack.transportProtocol is NWProtocolUDP.Options, "mustn't contact the server")
        Net.lock.withLock { Net.prohibited.formIntersection(using.prohibitedInterfaceTypes ?? []) }
    }
    func start(queue: DispatchQueue) {
        self.queue = queue
        Net.lock.withLock { Net.lookups.append(self) }
        check()
    }
    func check() {
        guard Net.lock.withLock({ Net.status == .satisfied && Net.dns }) else { return }
        queue?.async { self.stateUpdateHandler?(.ready) }
    }
    func cancel() { Net.lock.withLock { Net.lookups.removeAll { $0 === self } } }
}

// MARK: The bridge (ocbridge.h)

/// What one ocb_resume does. `answered`: some other answer than a refusal, such as 503.
enum Reply { case normal, unreachable, refused, answered, hangs, hangsInDNS(Double), succeeds(after: Double), does((Client) -> Int32) }

final class Client: @unchecked Sendable {
    let made: Int
    private let c = NSCondition()
    private var stop: String?
    var sentPassword = false // under Bridge.lock
    init(_ n: Int) { made = n }
    func command(_ s: String) { c.withLock { if stop == nil { stop = s }; c.broadcast() } }
    var stopped: String? { c.withLock { stop } }
    /// Up to `seconds`; true if it was stopped.
    @discardableResult func wait(_ seconds: Double) -> Bool {
        let until = Date() + seconds
        return c.withLock { while stop == nil, c.wait(until: until) {}; return stop != nil }
    }
}

enum Bridge {
    static let lock = NSLock()
    struct Attempt { let at: Double; let cookie: String; var end = 0.0; var result: Int32 = 1; var stop: String? }
    nonisolated(unsafe) static var t0 = Swift.ContinuousClock.now
    nonisolated(unsafe) static var attempts: [Attempt] = []
    nonisolated(unsafe) static var logins: [Double] = []
    nonisolated(unsafe) static var alive: Set<OpaquePointer> = []
    nonisolated(unsafe) static var misused = 0 // a freed client used again
    nonisolated(unsafe) static var onResume: (Int) -> Reply = { _ in .normal }
    nonisolated(unsafe) static var loginResult: Int32 = OCB_UNREACHABLE
    nonisolated(unsafe) static var onLogin: ((Client) -> Int32)? // instead of loginResult
    nonisolated(unsafe) static var made = 0

    static var time: Double { let d = Swift.ContinuousClock.now - t0; return Double(d.components.seconds) + Double(d.components.attoseconds) / 1e18 }
    static func client(_ p: OpaquePointer?) -> Client? {
        guard let p else { return nil }
        guard lock.withLock({ alive.contains(p) }) else { lock.withLock { misused += 1 }; return nil }
        return Unmanaged<Client>.fromOpaque(UnsafeRawPointer(p)).takeUnretainedValue()
    }
}

private func say(_ err: UnsafeMutablePointer<CChar>?, _ n: Int, _ s: String) { if let err { strlcpy(err, s, n) } }

@_cdecl("ocb_new") func fakeNew(_ a: UnsafePointer<CChar>?, _ b: UnsafePointer<CChar>?, _ c: UnsafePointer<CChar>?,
                                _ d: UnsafePointer<CChar>?, _ log: OpaquePointer?, _ event: OpaquePointer?,
                                _ ctx: UnsafeMutableRawPointer?) -> OpaquePointer? {
    Bridge.lock.withLock {
        Bridge.made += 1
        let p = OpaquePointer(Unmanaged.passRetained(Client(Bridge.made)).toOpaque())
        Bridge.alive.insert(p)
        return p
    }
}
@_cdecl("ocb_free") func fakeFree(_ s: OpaquePointer?) {
    guard let s, Bridge.client(s) != nil else { return }
    Bridge.lock.withLock { _ = Bridge.alive.remove(s) }
    // Never deallocated, so a stale pointer is caught rather than reused.
}
@_cdecl("ocb_resume") func fakeResume(_ s: OpaquePointer?, _ url: UnsafePointer<CChar>?, _ cookie: UnsafePointer<CChar>?,
                                      _ name: UnsafePointer<CChar>?, _ ip: UnsafePointer<CChar>?,
                                      _ err: UnsafeMutablePointer<CChar>?, _ n: Int) -> Int32 {
    guard let c = Bridge.client(s) else { return -1 }
    let i = Bridge.lock.withLock {
        Bridge.attempts.append(.init(at: Bridge.time, cookie: String(cString: cookie!)))
        return Bridge.attempts.count - 1
    }
    let works = { Net.lock.withLock { Net.works } }
    var result = OCB_UNREACHABLE
    switch Bridge.onResume(i) {
    case .normal: if works() { result = c.wait(0.02) ? -1 : works() ? 0 : OCB_UNREACHABLE }
    case .unreachable: break
    case .refused: result = OCB_SESSION_ENDED
    case .answered: result = -1
    case .hangs: c.wait(600); result = -1 // it was stopped
    case .hangsInDNS(let t): Thread.sleep(forTimeInterval: t) // deaf to a stop, like getaddrinfo
    case .succeeds(let t): result = c.wait(t) ? -1 : 0
    case .does(let f): result = f(c)
    }
    Bridge.lock.withLock {
        Bridge.attempts[i].end = Bridge.time
        Bridge.attempts[i].result = result
        Bridge.attempts[i].stop = c.stopped
    }
    if result != 0 { say(err, n, result == OCB_SESSION_ENDED ? "The VPN session has ended." : "Couldn't reach the VPN server.") }
    return result
}
@_cdecl("ocb_connect") func fakeConnect(_ s: OpaquePointer?, _ err: UnsafeMutablePointer<CChar>?, _ n: Int) -> Int32 {
    say(err, n, "Couldn't reach the VPN server on this network.")
    let (result, onLogin) = Bridge.lock.withLock { Bridge.logins.append(Bridge.time); return (Bridge.loginResult, Bridge.onLogin) }
    guard let onLogin, let c = Bridge.client(s) else { return result }
    return onLogin(c)
}
@_cdecl("ocb_detach") func fakeDetach(_ s: OpaquePointer?) { Bridge.client(s)?.command("detach") }
@_cdecl("ocb_cancel") func fakeCancel(_ s: OpaquePointer?) { Bridge.client(s)?.command("cancel") }
@_cdecl("ocb_cancel_unless_answered") func fakeCancelUnless(_ s: OpaquePointer?) -> Bool {
    guard let c = Bridge.client(s), !Bridge.lock.withLock({ c.sentPassword }) else { return false }
    c.command("cancel")
    return true
}
@_cdecl("ocb_reconnect") func fakeReconnect(_ s: OpaquePointer?) {}
@_cdecl("ocb_set_save_handler") func fakeSaveHandler(_ s: OpaquePointer?, _ f: OpaquePointer?) {}
@_cdecl("ocb_session_saved") func fakeSaved(_ s: OpaquePointer?, _ out: UnsafeMutableRawPointer?) -> Int32 { -1 }
@_cdecl("ocb_saved_free") func fakeSavedFree(_ p: UnsafeMutableRawPointer?) {}
@_cdecl("ocb_get_config") func fakeConfig(_ s: OpaquePointer?, _ out: UnsafeMutableRawPointer?) -> Int32 {
    out?.assumingMemoryBound(to: ocb_config.self).pointee.key = strdup("k")
    return 0
}
@_cdecl("ocb_config_free") func fakeConfigFree(_ p: UnsafeMutableRawPointer?) {}
@_cdecl("ocb_run") func fakeRun(_ s: OpaquePointer?, _ fd: Int32, _ t: Int32) -> Int32 { Bridge.client(s)?.wait(600); return -EINTR }
@_cdecl("ocb_find_utun_fd") func fakeUtun() -> Int32 { 99 }

// MARK: The rest of iOS

class NEPacketTunnelProvider: NSObject {
    var protocolConfiguration: NEVPNProtocol = NETunnelProviderProtocol()
    var reasserting = false
    func startTunnel(options: [String: NSObject]?, completionHandler: @escaping (Error?) -> Void) {}
    func stopTunnel(with reason: NEProviderStopReason, completionHandler: @escaping () -> Void) {}
    func sleep(completionHandler: @escaping () -> Void) {}
    func wake() {}
    func setTunnelNetworkSettings(_ s: NETunnelNetworkSettings?, completionHandler: ((Error?) -> Void)?) { completionHandler?(nil) }
    func cancelTunnelWithError(_ error: Error?) {}
}
struct ControlCenter { static let shared = ControlCenter(); func reloadControls(ofKind: String) {} }
struct UNUserNotificationCenter {
    static func current() -> Self { .init() }
    func removeDeliveredNotifications(withIdentifiers: [String]) {}
    func add(_ r: Any, _ done: @escaping (Error?) -> Void) { done(nil) }
}

enum Keychain {
    static let lock = NSLock()
    nonisolated(unsafe) static var items: [String: Data] = [:]
    static func account(_ q: CFDictionary) -> String { (q as NSDictionary)[kSecAttrAccount as String] as! String }
}
func SecItemCopyMatching(_ q: CFDictionary, _ out: UnsafeMutablePointer<AnyObject?>?) -> OSStatus {
    guard let d = Keychain.lock.withLock({ Keychain.items[Keychain.account(q)] }) else { return errSecItemNotFound }
    out?.pointee = d as NSData
    return errSecSuccess
}
func SecItemUpdate(_ q: CFDictionary, _ a: CFDictionary) -> OSStatus {
    Keychain.lock.withLock {
        guard Keychain.items[Keychain.account(q)] != nil else { return errSecItemNotFound }
        Keychain.items[Keychain.account(q)] = ((a as NSDictionary)[kSecValueData as String] as! Data)
        return errSecSuccess
    }
}
func SecItemAdd(_ q: CFDictionary, _ out: UnsafeMutablePointer<AnyObject?>?) -> OSStatus {
    Keychain.lock.withLock { Keychain.items[Keychain.account(q)] = ((q as NSDictionary)[kSecValueData as String] as! Data) }
    return errSecSuccess
}
@discardableResult func SecItemDelete(_ q: CFDictionary) -> OSStatus {
    Keychain.lock.withLock { _ = Keychain.items.removeValue(forKey: Keychain.account(q)) }
    return errSecSuccess
}
