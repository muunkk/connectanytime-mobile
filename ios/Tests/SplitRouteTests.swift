import XCTest

final class SplitRouteTests: XCTestCase {
    func testPrefixMasks() {
        let masks = [
            (0, "0.0.0.0"),
            (1, "128.0.0.0"),
            (8, "255.0.0.0"),
            (24, "255.255.255.0"),
            (31, "255.255.255.254"),
            (32, "255.255.255.255"),
        ]
        for (prefix, mask) in masks {
            let route = SplitRoute.ipv4("10.0.0.0/\(prefix)")
            XCTAssertEqual(route?.address, "10.0.0.0", "prefix \(prefix)")
            XCTAssertEqual(route?.mask, mask, "prefix \(prefix)")
        }
    }

    func testEveryPrefix() {
        for bits in 0...32 {
            let mask = UInt32.max << (32 - bits)
            let expected = [24, 16, 8, 0].map { String((mask >> $0) & 255) }.joined(separator: ".")
            XCTAssertEqual(SplitRoute.ipv4("a/\(bits)")?.mask, expected, "prefix \(bits)")
        }
    }

    func testUnusualPrefixesAndAddresses() {
        XCTAssertEqual(SplitRoute.ipv4("host/+008")?.mask, "255.0.0.0")
        XCTAssertEqual(SplitRoute.ipv4("host/-0")?.mask, "0.0.0.0")
        XCTAssertEqual(SplitRoute.ipv4("host//+8/")?.address, "host")
        XCTAssertNil(SplitRoute.ipv4("host/999999999999999999999999999999"))
        XCTAssertNil(SplitRoute.ipv4("::ffff:10.0.0.1/255.255.255.0"))
        XCTAssertNil(SplitRoute.ipv4("host/"))
    }

    func testDelimitersInsideGraphemeClusters() {
        XCTAssertNil(SplitRoute.ipv4("host/\u{301}a.b"))
        XCTAssertNil(SplitRoute.ipv4("host/.\u{301}"))
        XCTAssertEqual(SplitRoute.ipv4("a:\u{301}/8")?.address, "a:\u{301}")
        XCTAssertEqual(SplitRoute.ipv4("例/マ.スク")?.mask, "マ.スク")
    }

    func testDottedMaskPassesThrough() {
        let route = SplitRoute.ipv4("10.0.0.0/255.0.0.0")
        XCTAssertEqual(route?.address, "10.0.0.0")
        XCTAssertEqual(route?.mask, "255.0.0.0")
    }

    func testRejectedRoutes() {
        for route in ["10.0.0.0/33", "10.0.0.0/-1", "10.0.0.0/nope",
                      "10.0.0.0", "10.0.0.0/8/24", "", "2001:db8::/32"] {
            XCTAssertNil(SplitRoute.ipv4(route), route)
        }
    }

    func testEmptyPartsAreOmitted() {
        let route = SplitRoute.ipv4("/10.0.0.0//8/")
        XCTAssertEqual(route?.address, "10.0.0.0")
        XCTAssertEqual(route?.mask, "255.0.0.0")
    }

    func testDottedMaskIsNotValidated() {
        let route = SplitRoute.ipv4("10.0.0.0/not.a.mask")
        XCTAssertEqual(route?.address, "10.0.0.0")
        XCTAssertEqual(route?.mask, "not.a.mask")
    }
}
