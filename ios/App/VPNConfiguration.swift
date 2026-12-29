import Foundation
import NetworkExtension

/// What Connect needs the saved VPN configuration to say. The only place that defines it:
/// `apply` both writes it and tells whether it was already there, so a field added here
/// is saved and compared alike.
struct VPNConfiguration {
    var server: String
    var netID: String
    var onDemandRules: [NEOnDemandRule]

    /// Puts it into `m`, with auto-connect off, for a manual start. Returns whether
    /// anything differed, so `m` needs saving; if not, `m` is left untouched. Add fields
    /// with `set`, never by assigning them, or a change to one could go unsaved.
    func apply(to m: NETunnelProviderManager) -> Bool {
        var changed = false
        func set<Object: AnyObject, Value>(_ field: ReferenceWritableKeyPath<Object, Value>, of object: Object,
                                           to value: Value, same: (Value, Value) -> Bool) {
            guard !same(object[keyPath: field], value) else { return }
            object[keyPath: field] = value
            changed = true
        }
        func set<Object: AnyObject, Value: Equatable>(_ field: ReferenceWritableKeyPath<Object, Value>, of object: Object,
                                                      to value: Value) {
            set(field, of: object, to: value, same: ==)
        }

        let saved = m.protocolConfiguration as? NETunnelProviderProtocol
        let proto = saved ?? NETunnelProviderProtocol()
        set(\.providerBundleIdentifier, of: proto, to: AppConfig.tunnelBundleID)
        set(\.serverAddress, of: proto, to: server.trimmingCharacters(in: .whitespaces))
        set(\.username, of: proto, to: netID.trimmingCharacters(in: .whitespaces))
        set(\.disconnectOnSleep, of: proto, to: false)
        if saved == nil || changed {
            m.protocolConfiguration = proto
            changed = true
        }
        set(\.localizedDescription, of: m, to: "NYU Shanghai VPN")
        set(\.isEnabled, of: m, to: true)
        set(\.onDemandRules, of: m, to: onDemandRules, same: Self.sameRules)
        set(\.isOnDemandEnabled, of: m, to: false)
        return changed
    }

    /// NEOnDemandRule has no equality of its own. A kind of rule this doesn't know counts
    /// as different, so it's replaced.
    private static func sameRules(_ a: [NEOnDemandRule]?, _ b: [NEOnDemandRule]?) -> Bool {
        let a = (a ?? []).map(Rule.init), b = (b ?? []).map(Rule.init)
        return a == b && !a.contains(nil)
    }

    /// Everything a rule can hold. A missing list and an empty one both match anything.
    private struct Rule: Equatable {
        let action: NEOnDemandRuleAction
        let interface: NEOnDemandRuleInterfaceType
        let ssids, searchDomains, dnsServers: [String]
        let probeURL: URL?

        init?(_ rule: NEOnDemandRule) {
            guard [.connect, .disconnect, .ignore].contains(rule.action) else { return nil }
            action = rule.action
            interface = rule.interfaceTypeMatch
            ssids = rule.ssidMatch ?? []
            searchDomains = rule.dnsSearchDomainMatch ?? []
            dnsServers = rule.dnsServerAddressMatch ?? []
            probeURL = rule.probeURL
        }
    }
}
