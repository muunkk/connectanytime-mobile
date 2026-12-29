import NetworkExtension
import XCTest

/// Connect skips saving when `apply` says nothing differed, so a difference it misses
/// means connecting with old settings.
final class VPNConfigurationTests: XCTestCase {
    private let wanted = VPNConfiguration(server: "vpn.example", netID: "synthetic", onDemandRules: [NEOnDemandRuleConnect()])

    private func saved(_ configuration: VPNConfiguration? = nil) -> NETunnelProviderManager {
        let m = NETunnelProviderManager()
        XCTAssertTrue((configuration ?? wanted).apply(to: m), "never saved")
        return m
    }

    private func proto(_ m: NETunnelProviderManager) -> NETunnelProviderProtocol {
        m.protocolConfiguration as! NETunnelProviderProtocol
    }

    private func onWiFi(_ ssids: [String]) -> [NEOnDemandRule] {
        let connect = NEOnDemandRuleConnect()
        connect.interfaceTypeMatch = .wiFi
        connect.ssidMatch = ssids
        return [connect, NEOnDemandRuleIgnore()]
    }

    func testFirstSetupWritesEverything() {
        let m = saved()
        XCTAssertEqual(proto(m).providerBundleIdentifier, AppConfig.tunnelBundleID)
        XCTAssertEqual(proto(m).serverAddress, "vpn.example")
        XCTAssertEqual(proto(m).username, "synthetic")
        XCTAssertFalse(proto(m).disconnectOnSleep)
        XCTAssertEqual(m.localizedDescription, "NYU Shanghai VPN")
        XCTAssertTrue(m.isEnabled)
        XCTAssertFalse(m.isOnDemandEnabled)
        XCTAssertEqual(m.onDemandRules?.map(\.action), [.connect])
    }

    func testUnchanged() {
        for rules in [[NEOnDemandRuleConnect()], onWiFi(["One", "Two"]), []] {
            var wanted = wanted
            wanted.onDemandRules = rules
            let m = saved(wanted)
            // As loaded: other objects with the same contents.
            m.protocolConfiguration = proto(m).copy() as? NETunnelProviderProtocol
            m.onDemandRules = rules.map { $0.copy() as! NEOnDemandRule }
            XCTAssertFalse(wanted.apply(to: m))
        }
    }

    func testSpacesAroundWhatWasTypedAreNoChange() {
        var typed = wanted
        typed.server = " vpn.example "
        typed.netID = "synthetic "
        XCTAssertFalse(typed.apply(to: saved()))
    }

    func testEveryDifferenceIsFoundAndCorrected() {
        let edits: [(String, (NETunnelProviderManager) -> Void)] = [
            ("tunnel", { self.proto($0).providerBundleIdentifier = "other" }),
            ("server", { self.proto($0).serverAddress = "other.example" }),
            ("NetID", { self.proto($0).username = "other" }),
            ("sleep", { self.proto($0).disconnectOnSleep = true }),
            ("no protocol", { $0.protocolConfiguration = nil }),
            ("another protocol", { $0.protocolConfiguration = NEVPNProtocolIKEv2() }),
            ("name", { $0.localizedDescription = "Other" }),
            ("another VPN turned on", { $0.isEnabled = false }),
            ("on-demand left on", { $0.isOnDemandEnabled = true }),
            ("no rules", { $0.onDemandRules = nil }),
            ("old rules", { $0.onDemandRules = [NEOnDemandRuleIgnore()] }),
            ("extra rule", { $0.onDemandRules = [NEOnDemandRuleConnect(), NEOnDemandRuleIgnore()] }),
        ]
        for (name, edit) in edits {
            let m = saved()
            edit(m)
            XCTAssertTrue(wanted.apply(to: m), name)
            XCTAssertFalse(wanted.apply(to: m), "\(name), once corrected")
        }
    }

    func testEveryPartOfARuleCounts() {
        let edits: [(String, (NEOnDemandRule) -> Void)] = [
            ("interface", { $0.interfaceTypeMatch = .any }),
            ("Wi-Fi", { $0.ssidMatch = ["One", "Two"] }),
            ("search domain", { $0.dnsSearchDomainMatch = ["example"] }),
            ("DNS server", { $0.dnsServerAddressMatch = ["192.0.2.1"] }),
            ("probe", { $0.probeURL = URL(string: "https://example.com") }),
        ]
        var wanted = wanted
        wanted.onDemandRules = onWiFi(["One"])
        for (name, edit) in edits {
            let m = saved(wanted)
            let rules = onWiFi(["One"])
            edit(rules[0])
            m.onDemandRules = rules
            XCTAssertTrue(wanted.apply(to: m), name)
        }
    }

    func testMissingAndEmptyListsAreTheSame() {
        let rule = NEOnDemandRuleConnect()
        rule.ssidMatch = []
        rule.dnsSearchDomainMatch = []
        rule.dnsServerAddressMatch = []
        let m = saved()
        m.onDemandRules = [rule]
        XCTAssertFalse(wanted.apply(to: m))
    }

    /// A kind of rule it can't compare is always saved, even when it's the one wanted.
    func testUnknownRuleCountsAsDifferent() {
        var wanted = wanted
        wanted.onDemandRules = [NEOnDemandRuleEvaluateConnection()]
        XCTAssertTrue(wanted.apply(to: saved(wanted)))
    }
}
