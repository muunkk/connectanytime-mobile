import CFNetwork
import Foundation
import Network
import UserNotifications

/// iOS can keep using the Android hotspot's proxy after sharing stops.
/// This is a hint only. Don't contact the proxy, load its PAC file or log its address.
enum HotspotProxy {
    static let notificationID = "hotspot-proxy"
    static let title = "A Wi-Fi proxy may block Duo"
    static let advice = "If you stopped sharing the Android VPN, turn off its proxy in Settings → Wi-Fi → ⓘ next to the hotspot → Configure Proxy → Off. Tap Save."

    static var settings: [String: Any] {
        CFNetworkCopySystemProxySettings()?.takeRetainedValue() as? [String: Any] ?? [:]
    }

    static func notification(for settings: [String: Any]) -> UNNotificationRequest? {
        guard matches(settings) else { return nil }
        let content = UNMutableNotificationContent()
        content.title = title
        content.body = advice
        content.sound = .default
        return UNNotificationRequest(identifier: notificationID, content: content, trigger: nil)
    }

    static func clearNotification() {
        UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: [notificationID])
    }

    static func matches(_ settings: [String: Any]) -> Bool {
        if settings[kCFNetworkProxiesProxyAutoConfigEnable as String] as? Bool == true,
           let value = settings[kCFNetworkProxiesProxyAutoConfigURLString as String] as? String,
           let url = URL(string: value), url.scheme == "http", url.port == 1080,
           url.path == "/proxy.pac", isPrivateAddress(url.host) {
            return true
        }
        return settings[kCFNetworkProxiesHTTPEnable as String] as? Bool == true
            && settings[kCFNetworkProxiesHTTPPort as String] as? Int == 1080
            && isPrivateAddress(settings[kCFNetworkProxiesHTTPProxy as String] as? String)
    }

    private static func isPrivateAddress(_ host: String?) -> Bool {
        guard let host, let address = IPv4Address(host) else { return false }
        let bytes = address.rawValue
        return bytes[0] == 10 || (bytes[0] == 172 && (16...31).contains(bytes[1]))
            || (bytes[0] == 192 && bytes[1] == 168)
    }
}
