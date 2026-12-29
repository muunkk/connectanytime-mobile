import Foundation

/// Whether a scheduled rejoin should run. With no network at all it can only fail, so it's
/// skipped and the next one scheduled as if it had: a network that comes back without a path
/// update is still tried at the same time. Skipping saves building a TLS client and logging
/// its failure about once a minute, all day.
struct OfflineWait {
    enum Step: Equatable { case attempt, skip(first: Bool) }
    /// Try anyway this often, in case a network is up that the checks can't see.
    static let attemptEvery: Duration = .seconds(30 * 60)
    private var lastAttempt: ContinuousClock.Instant?

    /// `offline`: every check agrees that there's no network. Anything less is an attempt.
    mutating func next(offline: Bool, at now: ContinuousClock.Instant = .now) -> Step {
        guard offline else {
            lastAttempt = nil
            return .attempt
        }
        guard let last = lastAttempt else {
            lastAttempt = now // the connection that just ended was still trying
            return .skip(first: true)
        }
        guard now - last >= Self.attemptEvery else { return .skip(first: false) }
        lastAttempt = now
        return .attempt
    }
}

enum PhysicalNetwork {
    /// Whether any interface but loopback and VPNs has an address, read from the kernel now
    /// rather than from the last path update. When unsure, true.
    static var exists: Bool {
        var list: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&list) == 0 else { return true }
        defer { freeifaddrs(list) }
        return sequence(first: list, next: { $0?.pointee.ifa_next }).contains { item in
            guard let item, let address = item.pointee.ifa_addr else { return false }
            let name = String(cString: item.pointee.ifa_name)
            guard item.pointee.ifa_flags & UInt32(IFF_LOOPBACK) == 0, !name.hasPrefix("utun") else { return false }
            switch Int32(address.pointee.sa_family) {
            case AF_INET: return true
            case AF_INET6:
                // AirDrop's interfaces always have a link-local address. On Wi-Fi, Ethernet
                // and cellular it means a network that's still being set up.
                let linkLocal = address.withMemoryRebound(to: sockaddr_in6.self, capacity: 1) {
                    $0.pointee.sin6_addr.__u6_addr.__u6_addr8.0 == 0xfe && $0.pointee.sin6_addr.__u6_addr.__u6_addr8.1 & 0xc0 == 0x80
                }
                return !linkLocal || name.hasPrefix("en") || name.hasPrefix("pdp_ip")
            default: return false
            }
        }
    }
}
