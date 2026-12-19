import CFNetwork
import XCTest

final class HotspotProxyTests: XCTestCase {
    func testNotificationIsImmediateAndKeepsTheProxyAddressPrivate() throws {
        let settings: [String: Any] = [
            kCFNetworkProxiesProxyAutoConfigEnable as String: true,
            kCFNetworkProxiesProxyAutoConfigURLString as String: "http://192.168.43.1:1080/proxy.pac"
        ]
        let warning = try XCTUnwrap(HotspotProxy.notification(for: settings))
        XCTAssertEqual(warning.identifier, HotspotProxy.notificationID)
        XCTAssertNil(warning.trigger)
        XCTAssertFalse((warning.content.title + warning.content.body).contains("192.168.43.1"))
        XCTAssertTrue(warning.content.userInfo.isEmpty)
        XCTAssertNil(HotspotProxy.notification(for: [:]))
    }

    func testManualProxy() {
        var settings: [String: Any] = [
            kCFNetworkProxiesHTTPEnable as String: NSNumber(value: 1),
            kCFNetworkProxiesHTTPPort as String: 1080,
            kCFNetworkProxiesHTTPProxy as String: "192.168.43.1"
        ]
        XCTAssertTrue(HotspotProxy.matches(settings))
        settings[kCFNetworkProxiesHTTPEnable as String] = false
        XCTAssertFalse(HotspotProxy.matches(settings))
        settings[kCFNetworkProxiesHTTPEnable as String] = true
        settings[kCFNetworkProxiesHTTPPort as String] = 8080
        XCTAssertFalse(HotspotProxy.matches(settings))
        settings[kCFNetworkProxiesHTTPPort as String] = 1080
        settings[kCFNetworkProxiesHTTPProxy as String] = "127.0.0.1"
        XCTAssertFalse(HotspotProxy.matches(settings))
    }

    func testAutomaticProxy() {
        var settings: [String: Any] = [
            kCFNetworkProxiesProxyAutoConfigEnable as String: true,
            kCFNetworkProxiesProxyAutoConfigURLString as String: "http://172.16.0.1:1080/proxy.pac"
        ]
        XCTAssertTrue(HotspotProxy.matches(settings))
        settings[kCFNetworkProxiesProxyAutoConfigEnable as String] = false
        XCTAssertFalse(HotspotProxy.matches(settings))
        settings[kCFNetworkProxiesProxyAutoConfigEnable as String] = true
        for url in ["http://10.0.0.1:1080/office.pac", "http://172.32.0.1:1080/proxy.pac",
                    "http://10.0.0.1:8080/proxy.pac", ""] {
            settings[kCFNetworkProxiesProxyAutoConfigURLString as String] = url
            XCTAssertFalse(HotspotProxy.matches(settings))
        }
    }
}
