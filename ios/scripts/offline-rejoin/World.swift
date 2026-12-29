// Stand-ins for what PacketTunnelProvider.swift uses. This module's own names win over the
// imported ones, so the provider is compiled unchanged and runs in virtual time.
import Foundation
import NetworkExtension

/// The phone, the server and the clock.
final class World {
    enum Network { case none, internet, needsStarting, noInternet, joining }
    enum Server { case up, silent, refuses }
    /// A try at rejoining. `network`: there was a sign of one, so only these could have
    /// worked. A link that needs starting has no address; its only sign is the path update.
    struct Try: Equatable { let at: Int, network: Bool, result: Int32 }
    nonisolated(unsafe) static var current = World()

    /// The interface list always has an address, so the provider never treats the phone as
    /// offline and retries on its full schedule: the reference.
    var hideOffline = false
    var offlineTry = 0.0
    var network = Network.internet
    var server = Server.up
    var keychain: [String: String] = [:]
    private(set) var now = 0.0
    private(set) var asleep = 0.0 // the continuous clock runs on in sleep
    var tries: [Try] = []
    var logins = 0
    var states: [String] = []
    var log: [String] = []
    var logSaves = 0
    private var lastLine = -2.0
    var clients = 0
    var timers = 0
    var monitor: NWPathMonitor?
    var reported = Network.internet
    var event: ((Int32) -> Void)?
    var tunnelQueue: DispatchQueue?

    private struct Item { let at: Double, order: Int, queue: DispatchQueue?, run: () -> Void }
    private var items: [Item] = []
    private var order = 0
    private let lock = NSLock()
    private let driver = pthread_self()
    let fromRun = DispatchSemaphore(value: 0)

    func add(_ delay: Double, _ queue: DispatchQueue?, _ run: @escaping () -> Void) {
        lock.withLock {
            items.append(Item(at: now + delay, order: order, queue: queue, run: run))
            order += 1
        }
        if pthread_equal(driver, pthread_self()) == 0 { fromRun.signal() }
    }
    private func next(_ until: Double, busy: DispatchQueue?) -> Item? {
        lock.withLock {
            let due = items.indices.filter { items[$0].at <= until && (busy == nil || items[$0].queue !== busy) }
            guard let i = due.min(by: { (items[$0].at, items[$0].order) < (items[$1].at, items[$1].order) }) else { return nil }
            return items.remove(at: i)
        }
    }
    /// Runs what's due in the next `seconds`; not `busy`'s work, while a call blocks it.
    func advance(_ seconds: Double, busy: DispatchQueue? = nil) {
        let end = now + seconds
        while let item = next(end, busy: busy) {
            now = max(now, item.at)
            item.run()
        }
        now = end
    }
    func sleep(_ seconds: Double) { asleep += seconds }
    func note(_ state: String) {
        let line = "\(Int(now * 1000)) \(state)"
        if states.last?.hasSuffix(" " + state) != true { states.append(line) }
    }
    func logged(_ line: String) {
        log.append(line)
        if now - lastLine > 1 { logSaves += 1; lastLine = now } // as ActivityLog: a second after the first
    }

    // MARK: OpenConnect's run

    private var ending: DispatchSemaphore?
    private var endResult: Int32 = 0
    private var runID = 0
    var running: Bool { ending != nil }
    /// On its own thread, like the real one.
    func run() -> Int32 {
        let wait = DispatchSemaphore(value: 0)
        lock.withLock { ending = wait; runID += 1 }
        fromRun.signal()
        wait.wait()
        return endResult
    }
    func endRun(_ result: Int32) {
        guard let wait = lock.withLock({ defer { ending = nil }; return ending }) else { return }
        endResult = result
        wait.signal()
        fromRun.wait()
    }
    func endRun(in seconds: Double) {
        let id = runID
        add(seconds, nil) { if self.runID == id { self.endRun(-ETIMEDOUT) } }
    }

    // MARK: The network

    /// It changes now; the path update comes `after` seconds later, or never.
    func change(_ to: Network, after: Double?) {
        network = to
        if let after { add(after, nil) { self.monitor?.update(to) } }
        if to != .internet, running { endRun(in: 1800) } // OpenConnect's own limit
    }
}

// MARK: Dispatch, threads and clocks

struct DispatchTime: Comparable {
    let at: Double
    static func now() -> DispatchTime { DispatchTime(at: World.current.now) }
    static func + (a: DispatchTime, b: Double) -> DispatchTime { DispatchTime(at: a.at + b) }
    static func < (a: DispatchTime, b: DispatchTime) -> Bool { a.at < b.at }
}
final class DispatchWorkItem {
    private let block: () -> Void
    private var cancelled = false
    init(block: @escaping () -> Void) { self.block = block }
    func cancel() { cancelled = true }
    func perform() { if !cancelled { block() } }
}
final class DispatchQueue {
    private static let everywhere = DispatchQueue(label: "global")
    static func global() -> DispatchQueue { everywhere }
    init(label: String) { if label == "connectanytime.tunnel" { World.current.tunnelQueue = self } }
    func async(_ block: @escaping () -> Void) { World.current.add(0, self, block) }
    func asyncAfter(deadline: DispatchTime, execute block: @escaping () -> Void) {
        World.current.add(deadline.at - World.current.now, self, block)
    }
    func asyncAfter(deadline: DispatchTime, execute work: DispatchWorkItem) { asyncAfter(deadline: deadline, execute: work.perform) }
}
final class DispatchSourceTimer {
    private let queue: DispatchQueue
    private var first = 0.0, every = 0.0, cancelled = false
    private var handler: () -> Void = {}
    init(_ queue: DispatchQueue) { self.queue = queue }
    func schedule(deadline: DispatchTime, repeating: Double) { first = deadline.at; every = repeating }
    func setEventHandler(_ handler: @escaping () -> Void) { self.handler = handler }
    func resume() { World.current.add(first - World.current.now, queue, fire) }
    func cancel() { cancelled = true }
    private func fire() {
        guard !cancelled else { return }
        World.current.timers += 1
        World.current.add(every, queue, fire)
        handler()
    }
}
enum DispatchSource { static func makeTimerSource(queue: DispatchQueue) -> DispatchSourceTimer { DispatchSourceTimer(queue) } }

final class Thread {
    private let block: () -> Void
    init(_ block: @escaping () -> Void) { self.block = block }
    func start() {
        Foundation.Thread(block: block).start()
        World.current.fromRun.wait() // until it's in ocb_run
    }
    static func sleep(forTimeInterval seconds: Double) { World.current.advance(seconds) }
}
struct SuspendingClock {
    struct Instant: Comparable {
        let at: Double
        static var now: Instant { Instant(at: World.current.now) }
        static func + (a: Instant, b: Duration) -> Instant { Instant(at: a.at + b / .seconds(1)) }
        static func - (a: Instant, b: Instant) -> Duration { .milliseconds(Int(((a.at - b.at) * 1000).rounded())) }
        static func < (a: Instant, b: Instant) -> Bool { a.at < b.at }
    }
    static var now: Instant { .now }
}
struct ContinuousClock {
    struct Instant: Comparable {
        let at: Double
        static var now: Instant { Instant(at: World.current.now + World.current.asleep) }
        static func + (a: Instant, b: Duration) -> Instant { Instant(at: a.at + b / .seconds(1)) }
        static func - (a: Instant, b: Instant) -> Duration { .milliseconds(Int(((a.at - b.at) * 1000).rounded())) }
        static func < (a: Instant, b: Instant) -> Bool { a.at < b.at }
    }
    static var now: Instant { .now }
    func sleep(until: Instant, tolerance: Duration) async throws {}
}

// MARK: The network

struct NWInterface {
    enum InterfaceType { case other, wifi, cellular, wiredEthernet, loopback }
    let name: String, type: InterfaceType
}
struct NWPath {
    enum Status { case satisfied, unsatisfied, requiresConnection }
    let status: Status, availableInterfaces: [NWInterface], gateways: [String]
}
final class NWPathMonitor {
    var pathUpdateHandler: ((NWPath) -> Void)?
    private var queue: DispatchQueue?
    init(prohibitedInterfaceTypes: [NWInterface.InterfaceType]) {}
    func start(queue: DispatchQueue) {
        self.queue = queue
        World.current.monitor = self
        update(World.current.network)
    }
    func cancel() { queue = nil }
    func update(_ network: World.Network) {
        let path = switch network {
        case .internet: NWPath(status: .satisfied, availableInterfaces: [NWInterface(name: "en0", type: .wifi)], gateways: ["192.0.2.1"])
        case .needsStarting: NWPath(status: .requiresConnection, availableInterfaces: [], gateways: [])
        case .none, .noInternet, .joining: NWPath(status: .unsatisfied, availableInterfaces: [], gateways: [])
        }
        queue?.async { [weak self] in
            World.current.reported = network
            self?.pathUpdateHandler?(path)
        }
    }
}
/// The kernel's interfaces. The phone always has loopback, AirDrop's and the VPN's own.
func getifaddrs(_ out: UnsafeMutablePointer<UnsafeMutablePointer<ifaddrs>?>) -> Int32 {
    var all = [("lo0", "127.0.0.1"), ("awdl0", "fe80::1"), ("utun4", "192.0.2.9"), ("utun4", "fd00::9"), ("pdp_ip0", "")]
    switch World.current.network {
    case .internet, .noInternet: all.append(("en0", "198.51.100.7"))
    case .joining: all.append(("en0", "fe80::2"))
    case .none, .needsStarting: break
    }
    if World.current.hideOffline { all.append(("pdp_ip0", "2001:db8::1")) }
    out.pointee = nil
    for (name, address) in all {
        let item = UnsafeMutablePointer<ifaddrs>.allocate(capacity: 1)
        item.initialize(to: ifaddrs())
        item.pointee.ifa_next = out.pointee
        item.pointee.ifa_name = strdup(name)
        item.pointee.ifa_flags = UInt32(name == "lo0" ? IFF_LOOPBACK | IFF_UP : IFF_UP)
        let raw = UnsafeMutableRawPointer.allocate(byteCount: 128, alignment: 8)
        memset(raw, 0, 128)
        if address.contains(":") {
            let a = raw.bindMemory(to: sockaddr_in6.self, capacity: 1)
            a.pointee.sin6_family = sa_family_t(AF_INET6)
            inet_pton(AF_INET6, address, &a.pointee.sin6_addr)
        } else {
            raw.bindMemory(to: sockaddr.self, capacity: 1).pointee.sa_family = sa_family_t(address.isEmpty ? AF_LINK : AF_INET)
        }
        item.pointee.ifa_addr = raw.assumingMemoryBound(to: sockaddr.self)
        out.pointee = item
    }
    return 0
}
func freeifaddrs(_ list: UnsafeMutablePointer<ifaddrs>?) {
    guard let list else { return }
    freeifaddrs(list.pointee.ifa_next)
    free(list.pointee.ifa_name)
    UnsafeMutableRawPointer(list.pointee.ifa_addr!).deallocate()
    list.deallocate()
}

// MARK: iOS

class NEPacketTunnelProvider {
    var protocolConfiguration: NEVPNProtocol = {
        let p = NETunnelProviderProtocol()
        (p.username, p.serverAddress) = ("demo", "example.invalid")
        return p
    }()
    var reasserting = false { didSet { World.current.note(reasserting ? "Reconnecting" : "Connected") } }
    func setTunnelNetworkSettings(_ settings: NETunnelNetworkSettings?, completionHandler: ((Error?) -> Void)?) { completionHandler?(nil) }
    func cancelTunnelWithError(_ error: Error?) { World.current.note("Ended: \(error?.localizedDescription ?? "")") }
    func startTunnel(options: [String: NSObject]?, completionHandler: @escaping (Error?) -> Void) {}
    func stopTunnel(with reason: NEProviderStopReason, completionHandler: @escaping () -> Void) {}
    func sleep(completionHandler: @escaping () -> Void) {}
    func wake() {}
}
enum AppConfig {
    static let buildDescription = "test", defaultServer = "example.invalid", duoSecondPassword = "", manualStartKey = "manual"
}
enum KeychainItem {
    static func read(_ account: String) -> String? { World.current.keychain[account] }
    @discardableResult static func save(_ value: String, as account: String) -> Bool { World.current.keychain[account] = value; return true }
    static func delete(_ account: String) { World.current.keychain[account] = nil }
    static func isLocked(_ account: String) -> Bool { false }
}
enum SharedKeychain { static func read() -> String? { "stub" } }
enum SavedSessionItem { static let account = "session" }
enum SessionClock { static func clear() {}; static func loggedIn() {} }
enum VPNQuickControl { static func reloadControl() {} }
enum ActivityLog {
    static func add(_ line: String) { World.current.logged(line) }
    static func flush() {}
}
enum RefusedStarts {
    @discardableResult static func note(_ refusal: String, log: (String) -> Void) -> Bool { log(refusal); return true }
    static func end(log: (String) -> Void) {}
    static func clearNotification() {}
}

// MARK: The bridge

func ocb_new(_ server: String, _ user: String, _ password: String, _ second: String, _ log: ocb_log_fn?,
             _ event: ocb_event_fn?, _ ctx: UnsafeMutableRawPointer?) -> OpaquePointer? {
    World.current.clients += 1
    World.current.event = { event?(ctx, $0, nil) }
    return OpaquePointer(bitPattern: World.current.clients)
}
func ocb_free(_ s: OpaquePointer) {}
func ocb_set_save_handler(_ s: OpaquePointer, _ save: ocb_save_fn?) {}
func ocb_connect(_ s: OpaquePointer, _ err: UnsafeMutablePointer<CChar>, _ count: Int) -> Int32 { World.current.logins += 1; return -1 }
func ocb_resume(_ s: OpaquePointer, _ url: String, _ cookie: String, _ name: String?, _ ip: String?,
                _ err: UnsafeMutablePointer<CChar>, _ count: Int) -> Int32 {
    let w = World.current, at = Int(w.now * 1000), network = w.network
    let sign = network != .none && (network != .needsStarting || w.reported == .needsStarting)
    var result: Int32 = 0
    if network != .internet {
        w.advance(w.offlineTry, busy: w.tunnelQueue)
        result = -1
    } else if w.server == .refuses {
        result = OCB_SESSION_ENDED
    } else if w.server == .silent {
        w.advance(30, busy: w.tunnelQueue) // the provider aborts it here
        result = -1
    }
    w.tries.append(.init(at: at, network: sign, result: result))
    return result
}
func ocb_session_saved(_ s: OpaquePointer, _ out: inout ocb_saved) -> Int32 {
    (out.url, out.cookie) = (strdup("https://example.invalid/"), strdup("stub"))
    return 0
}
func ocb_saved_free(_ saved: inout ocb_saved) { free(saved.url); free(saved.cookie) }
func ocb_get_config(_ s: OpaquePointer, _ out: inout ocb_config) -> Int32 { out.key = strdup("same"); return 0 }
func ocb_config_free(_ c: inout ocb_config) { free(c.key) }
func ocb_run(_ s: OpaquePointer, _ fd: Int32, _ timeout: Int32) -> Int32 { World.current.run() }
func ocb_reconnect(_ s: OpaquePointer) {
    let w = World.current
    if w.network == .internet, w.server == .up { w.event?(Int32(OCB_RECONNECTED)) } else { w.endRun(in: 1800) }
}
func ocb_cancel(_ s: OpaquePointer) { World.current.add(0, nil) { World.current.endRun(-EINTR) } }
func ocb_detach(_ s: OpaquePointer) { ocb_cancel(s) }
func ocb_cancel_unless_answered(_ s: OpaquePointer) -> Bool { false }
func ocb_find_utun_fd() -> Int32 { 5 }
