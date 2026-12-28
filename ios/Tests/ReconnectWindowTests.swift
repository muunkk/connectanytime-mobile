import XCTest

final class ReconnectWindowTests: XCTestCase {
    func testAttemptGetsAFullAwakeMinuteEvenAcrossSleep() {
        let start = SuspendingClock.now
        var window = ReconnectWindow(now: start, online: true)
        // Three awake seconds after a long sleep is still only three seconds.
        XCTAssertEqual(window.action(at: start + .seconds(3)), .wait)
        XCTAssertEqual(window.action(at: start + .seconds(60)), .retry)
        window.lastAttempt = start + .seconds(60)
        XCTAssertEqual(window.action(at: start + .seconds(119)), .wait)
        XCTAssertEqual(window.action(at: start + .seconds(120)), .retry)
    }

    func testOfflineTimeDoesNotUseUpTheSessionOrTriggerAnImmediateRetry() {
        let start = SuspendingClock.now
        var window = ReconnectWindow(now: start, online: true)
        window.networkChanged(online: false, at: start + .seconds(30))
        let back = start + .seconds(3600)
        XCTAssertEqual(window.action(at: back), .wait)
        window.networkChanged(online: true, at: back)
        XCTAssertEqual(window.action(at: back), .wait)
        XCTAssertEqual(window.action(at: back + .seconds(1769)), .retry)
        XCTAssertEqual(window.action(at: back + .seconds(1770)), .stop)
    }
}

final class PendingReconnectTests: XCTestCase {
    func testFreshRejoinSuppressesOnlyTheCurrentPathKick() {
        var path = PendingReconnect(work: DispatchWorkItem {})
        XCTAssertEqual(path.action(rejoinPending: false, connected: true), .kick)
        path.rejoined = true
        XCTAssertEqual(path.action(rejoinPending: false, connected: true), .none)

        let next = PendingReconnect(work: DispatchWorkItem {})
        XCTAssertEqual(next.action(rejoinPending: false, connected: true), .kick)
    }

    func testFailedAttemptAndEarlyDropStillAccelerateTheRetry() {
        var path = PendingReconnect(work: DispatchWorkItem {})
        XCTAssertEqual(path.action(rejoinPending: true, connected: false), .rejoin)
        path.rejoined = true
        XCTAssertEqual(path.action(rejoinPending: true, connected: false), .rejoin)
        XCTAssertEqual(path.action(rejoinPending: false, connected: false), .none)
    }
}
