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
}
