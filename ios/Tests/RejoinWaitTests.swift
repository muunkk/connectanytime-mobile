import XCTest

final class RejoinWaitTests: XCTestCase {
    func testLimitGrowsWithTheOutage() {
        XCTAssertEqual(RejoinWait.limit(failingFor: .zero), 5)
        XCTAssertEqual(RejoinWait.limit(failingFor: .seconds(40)), 5)
        XCTAssertEqual(RejoinWait.limit(failingFor: .seconds(80)), 10)
        XCTAssertEqual(RejoinWait.limit(failingFor: .seconds(480)), 60)
        XCTAssertEqual(RejoinWait.limit(failingFor: .seconds(8 * 3600)), 60)
    }

    func testConnectionsThatDropKeepTheLongestLimit() {
        XCTAssertEqual(RejoinWait.limit(failingFor: nil), RejoinWait.longest)
    }
}
