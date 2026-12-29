import XCTest

/// What the tunnel does with these decisions is tested by scripts/test-offline-rejoin.sh.
final class OfflineWaitTests: XCTestCase {
    private let start = ContinuousClock.now

    func testSkipsWhileOfflineButTriesEveryHalfHour() {
        var wait = OfflineWait()
        XCTAssertEqual(wait.next(offline: true, at: start), .skip(first: true))
        XCTAssertEqual(wait.next(offline: true, at: start + .seconds(60)), .skip(first: false))
        XCTAssertEqual(wait.next(offline: true, at: start + .seconds(1799)), .skip(first: false))
        XCTAssertEqual(wait.next(offline: true, at: start + .seconds(1800)), .attempt)
        XCTAssertEqual(wait.next(offline: true, at: start + .seconds(1860)), .skip(first: false))
        XCTAssertEqual(wait.next(offline: true, at: start + .seconds(3600)), .attempt)
    }

    func testAnySignOfANetworkIsAnAttempt() {
        var wait = OfflineWait()
        XCTAssertEqual(wait.next(offline: false, at: start), .attempt)
        XCTAssertEqual(wait.next(offline: true, at: start), .skip(first: true))
        XCTAssertEqual(wait.next(offline: false, at: start + .seconds(5)), .attempt)
        XCTAssertEqual(wait.next(offline: true, at: start + .seconds(10)), .skip(first: true))
    }
}
