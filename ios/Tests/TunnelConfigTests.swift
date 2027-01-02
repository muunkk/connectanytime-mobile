import XCTest

final class TunnelConfigTests: XCTestCase {
    func testSearchDomainsMatchSpaceSplitByteForByte() {
        let inputs = [
            "", "   ", "solo.invalid", "  b.invalid a.invalid  b.invalid ",
            "a\tb c\r\nd e\0f", "a\u{a0}b c\u{3000}d", "例.测试 é e\u{301}",
            "a \u{301}b c", "a\u{600} b", "a \u{200D}b",
            (0..<4096).map { "d\($0).invalid" }.joined(separator: " ")
        ]
        for input in inputs {
            let expected = input.split(separator: " ").map { Array($0.utf8) }
            XCTAssertEqual(TunnelConfig.searchDomains(input).map { Array($0.utf8) }, expected)
        }
    }

    func testRouteAndDNSLinesMatchCharacterSplitByteForByte() {
        let inputs: [String?] = [
            nil, "", "\n\n", "\r\n", "a\r\nb\r\n\nc\r", "\n10.0.0.0/8\n\nbad\n10.0.0.0/8\n",
            "例.测试\n\0a\nb\0c\né\ne\u{301}\n\u{301}👩‍💻\u{2028}\nlast",
            (0..<4096).map { "corp-\($0).example.test" }.joined(separator: "\n")
        ]
        for input in inputs {
            let expected = (input ?? "").split(separator: "\n").map { Array($0.utf8) }
            XCTAssertEqual(TunnelConfig.lines(input).map { Array($0.utf8) }, expected)
        }
    }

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

final class ReconnectSettingsTests: XCTestCase {
    private func config(_ key: String) -> TunnelConfig {
        var cfg = ocb_config()
        cfg.key = strdup(key)
        defer { free(cfg.key) }
        return TunnelConfig(cfg, server: "vpn.invalid")
    }

    func testReturnToInstalledConfigWaitsForPendingApply() {
        var settings = ReconnectSettings()
        settings.installedKey = "A"
        guard case .finish(1) = settings.received(config("A"), epoch: 1),
              case .apply(_, 2) = settings.received(config("B"), epoch: 2),
              case .wait = settings.received(config("A"), epoch: 3),
              case .apply(let next, 3) = settings.completed(key: "B", epoch: 2, error: nil, connected: true)
        else { return XCTFail("A must be reapplied after B succeeds") }
        XCTAssertEqual(next.key, "A")
        XCTAssertEqual(settings.installedKey, "B")
        guard case .finish(3) = settings.completed(key: "A", epoch: 3, error: nil, connected: true)
        else { return XCTFail("Only the latest reconnect should finish") }
        XCTAssertEqual(settings.installedKey, "A")
    }

    func testFailedSupersededApplyLeavesOriginalConfigInstalled() {
        var settings = ReconnectSettings()
        settings.installedKey = "A"
        let error = NSError(domain: "test", code: 1)
        guard case .apply = settings.received(config("B"), epoch: 1),
              case .wait = settings.received(config("A"), epoch: 2),
              case .finish(2) = settings.completed(key: "B", epoch: 1, error: error, connected: true)
        else { return XCTFail("Failed B should neither detach nor reapply A") }
        XCTAssertEqual(settings.installedKey, "A")
    }

    func testMissingConfigPreservesLatestRequestAndAdvancesEpoch() {
        var settings = ReconnectSettings()
        guard case .finish(1) = settings.received(nil, epoch: 1),
              case .apply = settings.received(config("A"), epoch: 2),
              case .wait = settings.received(config("B"), epoch: 3),
              case .wait = settings.received(nil, epoch: 4),
              case .apply(let next, 4) = settings.completed(key: "A", epoch: 2, error: nil, connected: true)
        else { return XCTFail("Expected the newest available config") }
        XCTAssertEqual(next.key, "B")
    }

    func testLateSuccessAfterTeardownCannotRestoreInstalledKey() {
        var settings = ReconnectSettings()
        guard case .apply = settings.received(config("A"), epoch: 1) else { return XCTFail() }
        settings = ReconnectSettings()
        guard case .wait = settings.completed(key: "A", epoch: 1, error: nil, connected: false)
        else { return XCTFail("Unexpected action after teardown") }
        XCTAssertNil(settings.installedKey)
    }

    func testCompletionBetweenConnectionsWaitsForRejoin() {
        var settings = ReconnectSettings()
        guard case .apply = settings.received(config("A"), epoch: 1),
              case .wait = settings.received(config("B"), epoch: 2),
              case .wait = settings.completed(key: "A", epoch: 1, error: nil, connected: false),
              case .finish(3) = settings.received(config("A"), epoch: 3)
        else { return XCTFail("Rejoin should use the last confirmed key") }
    }
}
