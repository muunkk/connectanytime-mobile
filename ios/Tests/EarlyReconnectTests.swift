import XCTest

final class EarlyReconnectTests: XCTestCase {
    private let early = EarlyReconnect()
    private func reach(_ lines: String...) { for l in lines { _ = early.saw(l) } }
    private let dial = "Reconnecting to the server", tls = "SSL negotiation with vpn.example.edu", answer = "Got CONNECT response: HTTP/1.1 200 OK", sleep = "sleep 10s, remaining timeout 1800s"
    /// No network, then one.
    private func lose(at now: ContinuousClock.Instant = .now) {
        early.networkChanged(online: false, at: now)
        early.networkChanged(online: true, at: now)
    }
    /// ... and the early try starts.
    private func start(at now: ContinuousClock.Instant = .now) {
        lose(at: now)
        XCTAssertTrue(early.begin())
        early.reconnecting(early: true)
        reach(dial)
    }

    func testATryThatGotThroughReplacesTheNormalOne() {
        start(); reach(tls); early.beforeConnect(); reach(answer)
        XCTAssertFalse(early.settled())
        start(at: .now + .seconds(20)); reach(tls); early.beforeConnect(); reach(answer) // and doesn't use up the next
        XCTAssertFalse(early.settled())
    }

    func testAfterASleepTheNormalOneStillComes() {
        start(); reach(tls); early.beforeConnect(); reach(answer)
        XCTAssertTrue(early.settled(at: .now + .seconds(4)))
    }

    func testWithoutAnEarlyTryTheNormalOneComesAsBefore() {
        early.networkChanged(online: true)
        XCTAssertTrue(early.settled())
    }

    func testATryThatHasNotReachedTheServerGivesWay() {
        start()
        XCTAssertTrue(early.settled())
        early.reconnecting(early: false)
        start(at: .now + .seconds(20)); reach(sleep)
        XCTAssertFalse(early.takeRetry())
        XCTAssertTrue(early.settled())
    }

    func testAHandshakeThatIsNotDoneGivesWayOnce() {
        start(); reach(tls)
        XCTAssertTrue(early.settled())
        early.reconnecting(early: false)
        lose(at: .now + .seconds(20))
        XCTAssertFalse(early.isAllowed)
    }

    func testAnUnansweredConnectIsNeverCut() {
        start(); reach(tls); early.beforeConnect()
        XCTAssertFalse(early.settled())
        XCTAssertTrue(early.saw(sleep)) // it failed by itself: now the normal try is due
    }

    func testAConnectThatFailedWithinTheTwoSecondsGivesWay() {
        start(); reach(tls); early.beforeConnect(); reach(sleep)
        XCTAssertTrue(early.settled())
    }

    func testAFailureAfterTheTwoSecondsMakesTheNormalTryDue() {
        start(); reach(tls); early.beforeConnect()
        XCTAssertFalse(early.settled())
        XCTAssertTrue(early.saw(sleep))
        XCTAssertTrue(early.takeRetry())
        XCTAssertFalse(early.takeRetry())
    }

    func testAnAnswerAfterTheTwoSecondsIsNotAWastedTry() {
        start(); reach(tls); early.beforeConnect()
        XCTAssertFalse(early.settled())
        reach(answer)
        lose(at: .now + .seconds(20))
        XCTAssertTrue(early.isAllowed)
    }

    func testAChangeAfterTheConnectEndsEarlyTries() {
        start(); reach(tls); early.beforeConnect(); reach(answer)
        early.networkChanged(online: true)
        XCTAssertTrue(early.settled())
        early.reconnecting(early: false)
        lose(at: .now + .seconds(20))
        XCTAssertFalse(early.isAllowed)
        early.newSession() // still the same VPN start
        XCTAssertFalse(early.isAllowed)
    }

    func testOnlyWithoutOtherChangesJustBefore() {
        let now = ContinuousClock.now
        early.networkChanged(online: true, at: now)
        XCTAssertFalse(early.isAllowed) // not after no network
        lose(at: now + .seconds(9))
        XCTAssertFalse(early.isAllowed)
        early.networkChanged(online: false, at: now + .seconds(20))
        early.networkChanged(online: true, at: now + .seconds(60)) // however long it's gone
        XCTAssertTrue(early.isAllowed)
        XCTAssertTrue(early.settled())
        XCTAssertFalse(early.isAllowed) // too late
    }

    /// The CONNECT waits from the change until OpenConnect has been told to reconnect or stop.
    func testAChangeBeforeTheConnectHoldsIt() {
        for stop in [false, true] {
            let early = EarlyReconnect()
            early.networkChanged(online: false); early.networkChanged(online: true)
            XCTAssertTrue(early.begin())
            early.reconnecting(early: true)
            _ = early.saw(dial); _ = early.saw(tls)
            early.networkChanged(online: true)
            let sent = expectation(description: "released")
            let lock = NSLock()
            var released = false
            Thread { early.beforeConnect(); lock.withLock { released = true }; sent.fulfill() }.start()
            Thread.sleep(forTimeInterval: 0.2)
            XCTAssertFalse(lock.withLock { released })
            if stop { early.stop() } else { early.reconnecting(early: false) }
            wait(for: [sent], timeout: 5)
        }
    }
}
