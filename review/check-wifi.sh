#!/bin/bash
# Compile the app's actual rule update and arming paths with in-memory stand-ins.
set -eu
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
{
cat <<'SWIFT'
import Foundation
enum NEVPNStatus { case invalid, disconnected, connecting, connected, reasserting, disconnecting }
enum ConnectIntent { static var disconnected = false }
enum SavedSessionItem { static let exists = true }
enum UserDefaults { static var standard: Self { .mock }; case mock; func set(_ i: Int, forKey: String) {} }
class NEOnDemandRule {}
class NEOnDemandRuleIgnore: NEOnDemandRule {}
class NEOnDemandRuleConnect: NEOnDemandRule {
    enum Link { case wiFi }
    var interfaceTypeMatch: Link = .wiFi
    var ssidMatch: [String]?
}
class NETunnelProviderManager {
    var protocolConfiguration: Int? = 1
    var status: NEVPNStatus = .connected
    var connection: NETunnelProviderManager { self }
    var isOnDemandEnabled = false, fail = false
    var onDemandRules: [NEOnDemandRule]?
    var writes = [Bool]()
    func loadFromPreferences() async throws {}
    func saveToPreferences() async throws {
        if fail { throw NSError(domain:"mock",code:1) }
        writes.append(isOnDemandEnabled)
    }
}
enum VPNQuickControl {
    struct Logger { func log(_ message: String) {} }
    static let logger = Logger()
SWIFT
for fn in armIfConnected mayArm; do
    sed -n "/^    static func $fn(/,/^    }$/p" ios/Shared/VPNQuickControl.swift
done
cat <<'SWIFT'
}
@MainActor final class Controller {
    static let onDemandRulesVersion = 2
    var manager: NETunnelProviderManager? = NETunnelProviderManager()
    var status: NEVPNStatus { manager!.status }
    var rulesSavePending = false, stayConnected = false
    var autoNetworks = [String]()
    var lastQueued: Task<Void, Never>?
SWIFT
for fn in addAutoNetwork inOrder applyOnDemand armOnDemandIfConnected onDemandRules; do
    if [[ "$fn" == "inOrder" || "$fn" == "applyOnDemand" ]]; then echo "    @discardableResult"; fi
    sed -n "/^    .*func $fn(/,/^    }$/p" ios/App/VPNController.swift
done
cat <<'SWIFT'
}
@main struct Run {
    @MainActor static func main() async {
        var ok = true
        for (state, cancelled, fail, shouldArm) in [
            (NEVPNStatus.connected, false, false, true), (.reasserting, false, false, true),
            (.disconnected, false, false, false), (.connecting, false, false, false),
            (.connected, true, false, false), (.connected, false, true, false)
        ] {
            let controller = Controller()
            let manager = controller.manager!
            manager.status = state
            manager.fail = fail
            ConnectIntent.disconnected = cancelled
            controller.addAutoNetwork("Example")
            await controller.lastQueued?.value
            await controller.lastQueued?.value
            let armed = manager.writes.last == true
            print(armed == shouldArm ? "PASS" : "FAIL", state, "disconnect", cancelled, "save failure", fail, "armed", armed)
            ok = ok && armed == shouldArm
        }
        exit(ok ? 0 : 1)
    }
}
SWIFT
} > "$work/Check.swift"
swiftc -parse-as-library -swift-version 5 "$work/Check.swift" -o "$work/test"
"$work/test"
