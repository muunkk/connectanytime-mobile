import Foundation

/// Own the bridge data before it is freed. Keep route lists intact until we
/// know we need to install them, even if another apply is still in flight.
struct TunnelConfig: Sendable {
    let key: String
    let remoteAddress: String
    let address, netmask, address6: String?
    let includes, excludes: String?
    let dns: [String]
    let domain, splitDNS: String?
    let mtu: Int32

    init(_ cfg: ocb_config, server: String) {
        func str(_ p: UnsafeMutablePointer<CChar>?) -> String? { p.map { String(cString: $0) } }
        key = String(cString: cfg.key)
        remoteAddress = str(cfg.gateway) ?? server
        address = str(cfg.addr)
        netmask = str(cfg.netmask)
        address6 = str(cfg.addr6)
        includes = str(cfg.split_includes)
        excludes = str(cfg.split_excludes)
        dns = [cfg.dns.0, cfg.dns.1, cfg.dns.2].compactMap(str)
        domain = str(cfg.domain)
        splitDNS = str(cfg.split_dns)
        mtu = cfg.mtu
    }

    static func searchDomains(_ domain: String) -> [String] {
        var text = domain
        return text.withUTF8 { bytes in
            // Non-ASCII can extend a space into a larger Character.
            if bytes.contains(where: { $0 >= 0x80 }) {
                return domain.split(separator: " ").map(String.init)
            }
            var result: [String] = []
            var start = 0
            while let end = bytes[start...].firstIndex(of: UInt8(ascii: " ")) {
                if start < end { result.append(String(decoding: bytes[start..<end], as: UTF8.self)) }
                start = end + 1
            }
            if start < bytes.count { result.append(String(decoding: bytes[start...], as: UTF8.self)) }
            return result
        }
    }

    /// Match split(separator: "\n") without walking every Character. LF is
    /// always a standalone character except in CRLF, which stays in the field.
    static func lines(_ text: String?) -> [String] {
        guard var text else { return [] }
        return text.withUTF8 { bytes in
            var lines: [String] = []
            var start = 0
            var cursor = 0
            while let end = bytes[cursor...].firstIndex(of: UInt8(ascii: "\n")) {
                cursor = end + 1
                if end > start, bytes[end - 1] == UInt8(ascii: "\r") { continue }
                if start < end { lines.append(String(decoding: bytes[start..<end], as: UTF8.self)) }
                start = cursor
            }
            if start < bytes.count { lines.append(String(decoding: bytes[start...], as: UTF8.self)) }
            return lines
        }
    }
}

/// Used only on the provider queue. Compare against the confirmed key when an
/// apply can start, since an in-flight apply can change it in either direction.
struct ReconnectSettings {
    enum Action {
        case wait
        case apply(TunnelConfig, epoch: Int)
        case finish(epoch: Int)
        case failed(Error, epoch: Int)
    }

    var installedKey: String?
    private var wanted: (config: TunnelConfig, epoch: Int)?

    mutating func received(_ config: TunnelConfig?, epoch: Int) -> Action {
        if let pending = wanted {
            // An unavailable config keeps the latest request but advances its epoch.
            wanted = (config ?? pending.config, epoch)
            return .wait
        }
        guard let config, config.key != installedKey else { return .finish(epoch: epoch) }
        wanted = (config, epoch)
        return .apply(config, epoch: epoch)
    }

    mutating func completed(key: String, epoch: Int, error: Error?, connected: Bool) -> Action {
        guard let latest = wanted else { return .wait } // session already torn down
        if error == nil { installedKey = key }
        wanted = nil
        guard connected else { return .wait } // the rejoin supplies its own settings
        if latest.epoch != epoch || latest.config.key != key {
            return received(latest.config, epoch: latest.epoch)
        }
        if let error { return .failed(error, epoch: epoch) }
        return .finish(epoch: epoch)
    }
}
