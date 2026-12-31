import XCTest

final class EarlyReconnectTests: XCTestCase {
    private let early = EarlyReconnect()
    private func reach(_ lines: String...) { for l in lines { _ = early.saw(l) } }
    private let dial = "Reconnecting to the server", tls = "SSL negotiation with vpn.example.edu", answer = "Got CONNECT response: HTTP/1.1 200 OK", sleep = "sleep 10s, remaining timeout 1800s"
    /// No network, then one, and the early try starts.
    private func start(at now: ContinuousClock.Instant = .now) {
        early.networkChanged(online: false, at: now)
        early.networkChanged(online: true, at: now)
        XCTAssertTrue(early.begin(at: now))
        early.reconnecting(early: true)
        reach(dial)
    }

    func testATryThatGotThroughReplacesTheNormalOne() {
        start(); reach(tls); early.beforeConnect(); reach(answer)
        XCTAssertFalse(early.settled())
        start(at: .now + .seconds(6)); reach(tls); early.beforeConnect(); reach(answer) // and doesn't use up the next
        XCTAssertFalse(early.settled())
    }

    func testAfterALongSleepTheNormalOneStillComes() {
        start(); reach(tls); early.beforeConnect(); reach(answer)
        XCTAssertTrue(early.settled(at: .now + .seconds(600)))
    }

    func testWithoutAnEarlyTryTheNormalOneComesAsBefore() {
        early.networkChanged(online: true)
        XCTAssertTrue(early.settled())
    }

    func testATryThatHasNotReachedTheServerGivesWay() {
        start()
        XCTAssertTrue(early.settled())
        early.reconnecting(early: false)
        start(); reach(sleep)
        XCTAssertFalse(early.takeRetry())
        XCTAssertTrue(early.settled())
    }

    func testAHandshakeThatIsNotDoneGivesWayOnce() {
        start(); reach(tls)
        XCTAssertTrue(early.settled())
        early.reconnecting(early: false)
        early.networkChanged(online: false); early.networkChanged(online: true)
        XCTAssertFalse(early.begin())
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

    func testAChangeAfterTheConnectEndsEarlyTries() {
        start(); reach(tls); early.beforeConnect(); reach(answer)
        early.networkChanged(online: true)
        XCTAssertTrue(early.settled())
        early.reconnecting(early: false)
        early.networkChanged(online: false); early.networkChanged(online: true)
        XCTAssertFalse(early.begin())
        early.newSession() // still the same VPN start
        XCTAssertFalse(early.begin())
    }

    func testAChangeSoonAfterTheTwoSecondsAlsoEndsThem() {
        for (after, more) in [(2.2, false), (6, true)] {
            let early = EarlyReconnect(), now = ContinuousClock.now
            early.networkChanged(online: false, at: now); early.networkChanged(online: true, at: now)
            XCTAssertTrue(early.begin(at: now))
            _ = early.saw(dial); _ = early.saw(tls); early.beforeConnect(); _ = early.saw(answer)
            XCTAssertFalse(early.settled())
            early.networkChanged(online: false, at: now + .seconds(after)); early.networkChanged(online: true, at: now + .seconds(after))
            XCTAssertEqual(early.begin(), more)
        }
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
