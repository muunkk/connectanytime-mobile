import XCTest

final class TunnelConfigTests: XCTestCase {
    func testReconnectOwnsBridgeFieldsBeforeReturningToOpenConnect() {
        var cfg = ocb_config()
        cfg.key = strdup("config A")
        cfg.gateway = strdup("192.0.2.1")
        cfg.addr = strdup("10.0.0.1")
        cfg.netmask = strdup("255.255.255.0")
        cfg.addr6 = strdup("fd00::1/64")
        cfg.split_includes = strdup("10.0.0.0/8\n172.16.0.0/12\n")
        cfg.split_excludes = strdup("10.1.0.0/16\n")
        cfg.dns = (strdup("10.0.0.2"), strdup("10.0.0.3"), strdup("fd00::2"))
        cfg.domain = strdup("one.invalid two.invalid")
        cfg.split_dns = strdup("vpn.invalid\n")
        cfg.mtu = 1380

        let snapshot = TunnelConfig(cfg, server: "fallback.invalid")
        for field in [cfg.key, cfg.gateway, cfg.addr, cfg.netmask, cfg.addr6, cfg.split_includes,
                      cfg.split_excludes, cfg.dns.0, cfg.dns.1, cfg.dns.2, cfg.domain, cfg.split_dns] {
            field?.pointee = 0
            free(field)
        }

        XCTAssertEqual(snapshot.key, "config A")
        XCTAssertEqual(snapshot.remoteAddress, "192.0.2.1")
        XCTAssertEqual(snapshot.address, "10.0.0.1")
        XCTAssertEqual(snapshot.netmask, "255.255.255.0")
        XCTAssertEqual(snapshot.address6, "fd00::1/64")
        XCTAssertEqual(snapshot.includes, "10.0.0.0/8\n172.16.0.0/12\n")
        XCTAssertEqual(snapshot.excludes, "10.1.0.0/16\n")
        XCTAssertEqual(snapshot.dns, ["10.0.0.2", "10.0.0.3", "fd00::2"])
        XCTAssertEqual(snapshot.domain, "one.invalid two.invalid")
        XCTAssertEqual(snapshot.splitDNS, "vpn.invalid\n")
        XCTAssertEqual(snapshot.mtu, 1380)
    }
}
