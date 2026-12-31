// Stand-ins that let the tunnel's own Swift sources compile and run in a Mac process, for
// early-reconnect-test.swift. A declaration here shadows the framework's of the same name, so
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

/// The provider's own connection, to see how far the server is.
final class NWConnection {
    enum State { case ready, failed }
    struct EstablishmentReport { struct Handshake { let handshakeDuration: TimeInterval }; let handshakes: [Handshake] }
    var stateUpdateHandler: ((State) -> Void)?
    private var took = 0.01, cancelled = false // on the provider's queue
    init(host: Network.NWEndpoint.Host, port: Network.NWEndpoint.Port, using: NWParameters) {
        expect("\(host):\(port)" == "192.0.2.10:8443", "it connected to \(host):\(port)")
    }
    func start(queue: DispatchQueue) {
        Record.add("probe")
        var lookup = 0.0
        switch Record.net {
        case .refuses, .swallows: return
        case .works(let tcp, _, _): took = tcp
        case .slowLookup(let s): lookup = s
        default: break
        }
        queue.asyncAfter(deadline: .now() + lookup + took) { if !self.cancelled { self.stateUpdateHandler?(.ready) } }
    }
    func requestEstablishmentReport(queue: DispatchQueue, completion: @escaping (EstablishmentReport?) -> Void) {
        queue.async { completion(.init(handshakes: [.init(handshakeDuration: self.took)])) }
    }
    func cancel() { cancelled = true }
}

// MARK: OpenConnect

/// How far a connection attempt gets on the network the phone is on.
enum Net {
    case works(tcp: Double, tls: Double, answer: Double)
    case refuses                 // the connection fails at once
    case swallows                // it hangs, as on a network that isn't ready yet
    case losesNext               // the provider's own connection works, but OpenConnect's hangs
    case slowLookup(Double)      // only for the provider's own
    case stallsInTLS(Double)     // ... in the TLS handshake, for that long, and then fails
    case dropsConnect(after: Double)
    case neverAnswers            // it gets as far as the CONNECT
}
/// What happened, in order.
enum Record {
    struct Event { let at: Double, what: String }
    private static let lock = NSLock()
    nonisolated(unsafe) private static var _events: [Event] = [], _net = Net.works(tcp: 0.02, tls: 0.02, answer: 0.02)
    static func add(_ what: String) { lock.withLock { _events.append(Event(at: now(), what: what)) } }
    static var events: [Event] { lock.withLock { _events } }
    static var net: Net { get { lock.withLock { _net } } set { lock.withLock { _net = newValue } } }
}
/// A connected session, as OpenConnect with our patches treats it: a request to reconnect or
/// stop ends whatever it's waiting for, and a CONNECT with a new key is announced to the save
/// handler first, then dropped if there was such a request meanwhile.
final class Client {
    let log: (String) -> Void
    var save: () -> Void = {}
    private var stop = false, kicked = false
    private let changed = NSCondition()
    init(log: @escaping (String) -> Void) { self.log = log }
    func tell(stop: Bool) { changed.withLock { if stop { self.stop = true } else { kicked = true }; changed.broadcast() } }
    /// Waits; false if it's told something first.
    private func wait(_ seconds: Double) -> Bool {
        let end = Date() + seconds
        return changed.withLock {
            while !stop, !kicked { if !changed.wait(until: end) { return true } }
            return false
        }
    }
    func run() {
        while true {
            _ = wait(1000) // up
            while !connect() { if changed.withLock({ stop }) { return } }
        }
    }
    private func connect() -> Bool {
        changed.withLock { kicked = false }
        let net = Record.net
        log("Reconnecting to the server (attempt 1)")
        Record.add("try")
        func fail() -> Bool { log("sleep 10s, remaining timeout 1800s"); _ = wait(10); return false }
        switch net {
        case .refuses: return fail()
        case .swallows, .losesNext: guard wait(60) else { return false }; return fail()
        case .works(let tcp, _, _): guard wait(tcp) else { return false }
        default: break
        }
        log("SSL negotiation with 192.0.2.10")
        Record.add("handshake")
        if case .stallsInTLS(let s) = net { guard wait(s) else { return false }; return fail() }
        if case .works(_, let tls, _) = net { guard wait(tls) else { return false } }
        save()
        guard wait(0) else { return false }
        Record.add("CONNECT")
        if case .dropsConnect(let s) = net { guard wait(s) else { Record.add("cut"); return false }; return fail() }
        var answer = 60.0
        if case .works(_, _, let s) = net { answer = s }
        guard wait(answer) else { Record.add("cut"); return false } // the server may have the key
        log("Got CONNECT response: HTTP/1.1 200 OK")
        save()
        Record.add("up")
        return true
    }
}
private func client(_ s: OpaquePointer) -> Client { Unmanaged<Client>.fromOpaque(UnsafeRawPointer(s)).takeUnretainedValue() }
func ocb_new(_ server: String, _ user: String, _ password: String, _ second: String, _ log: ocb_log_fn?,
             _ event: ocb_event_fn?, _ ctx: UnsafeMutableRawPointer?) -> OpaquePointer? {
    OpaquePointer(Unmanaged.passRetained(Client { log?(ctx, 1, $0) }).toOpaque())
}
func ocb_free(_ s: OpaquePointer) { Unmanaged<Client>.fromOpaque(UnsafeRawPointer(s)).release() }
func ocb_set_save_handler(_ s: OpaquePointer, _ save: @escaping ocb_save_fn) {
    let c = client(s)
    c.save = { [unowned c] in save(Unmanaged.passUnretained(provider).toOpaque(), OpaquePointer(Unmanaged.passUnretained(c).toOpaque())) }
}
func ocb_connect(_ s: OpaquePointer, _ err: UnsafeMutablePointer<CChar>, _ count: Int) -> Int32 { Record.add("login"); return -1 }
func ocb_resume(_ s: OpaquePointer, _ url: String, _ cookie: String, _ name: String?, _ ip: String?,
                _ err: UnsafeMutablePointer<CChar>, _ count: Int) -> Int32 { Record.add("rejoin"); return 0 }
func ocb_run(_ s: OpaquePointer, _ fd: Int32, _ timeout: Int32) -> Int32 { client(s).run(); Record.add("down"); return -EINTR }
func ocb_reconnect(_ s: OpaquePointer) { Record.add("kick"); client(s).tell(stop: false) }
func ocb_cancel(_ s: OpaquePointer) { client(s).tell(stop: true) }
func ocb_detach(_ s: OpaquePointer) { client(s).tell(stop: true) }
func ocb_cancel_unless_answered(_ s: OpaquePointer) -> Bool { false }
func ocb_session_saved(_ s: OpaquePointer, _ out: inout ocb_saved) -> Int32 {
    (out.url, out.cookie, out.dnsname, out.ip) = (strdup("https://192.0.2.10:8443/"), strdup("a"), strdup("192.0.2.10"), strdup("192.0.2.10"))
    return 0
}
func ocb_saved_free(_ saved: inout ocb_saved) { [saved.url, saved.cookie, saved.dnsname, saved.ip].forEach { free($0) } }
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
