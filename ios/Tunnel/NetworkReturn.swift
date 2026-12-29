import Foundation
import Network

/// Notices the network coming back during one wait between tries at rejoining the saved
/// session (see PacketTunnelProvider.restore). `ready` once the path has been down since
/// this began, is up now, and the server's name resolves on it: a path can read as up
/// before it's any use. A path that was up all along never counts, however often iOS
/// reports it, since the last try failed on it.
final class NetworkReturn: @unchecked Sendable {
    /// Not our own tunnel, nor loopback, as in watchNetwork.
    private static let ignored: [NWInterface.InterfaceType] = [.other, .loopback]
    private let monitor = NWPathMonitor(prohibitedInterfaceTypes: ignored)
    /// The tunnel's own queue is blocked by the wait. The next three are only touched here.
    private let queue = DispatchQueue(label: "connectanytime.network-return")
    private var wasDown = false
    private var lookup: NWConnection?
    private var cancelled = false
    private let lock = NSLock()
    private var _ready = false

    /// `wake` is called each time it becomes ready, on another thread.
    init(host: String, wake: @escaping () -> Void) {
        monitor.pathUpdateHandler = { [weak self] path in
            self?.update(up: path.status == .satisfied, host: host, wake: wake)
        }
        monitor.start(queue: queue)
    }

    var ready: Bool { lock.withLock { _ready } }

    func cancel() {
        monitor.cancel()
        queue.async { [self] in
            cancelled = true
            endLookup()
        }
    }

    private func update(up: Bool, host: String, wake: @escaping () -> Void) {
        guard !cancelled else { return }
        guard up else {
            wasDown = true
            return endLookup()
        }
        guard wasDown, lookup == nil else { return }
        // A UDP connection is ready once the name resolves and sends the server nothing.
        // Unlike getaddrinfo it can be cancelled, so a lookup that gets no answer is over
        // by the next scheduled try.
        let parameters = NWParameters.udp
        parameters.prohibitedInterfaceTypes = Self.ignored
        let connection = NWConnection(host: NWEndpoint.Host(host), port: 443, using: parameters)
        connection.stateUpdateHandler = { [weak self, weak connection] state in
            guard let self, let connection, self.lookup === connection else { return }
            switch state {
            case .ready:
                self.lock.withLock { self._ready = true }
                wake()
            case .failed: self.endLookup() // the next path update can start another
            default: self.lock.withLock { self._ready = false }
            }
        }
        lookup = connection
        connection.start(queue: queue)
    }

    private func endLookup() {
        lock.withLock { _ready = false }
        lookup?.cancel()
        lookup = nil
    }
}
