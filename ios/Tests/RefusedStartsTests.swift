import XCTest

final class RefusedStartsTests: XCTestCase {
    private var suiteName: String!
    private var defaults: UserDefaults!
    private let start = Date(timeIntervalSince1970: 1_700_000_000)

    override func setUp() {
        super.setUp()
        suiteName = "RefusedStartsTests.\(UUID().uuidString)"
        defaults = UserDefaults(suiteName: suiteName)!
    }

    override func tearDown() {
        defaults.removePersistentDomain(forName: suiteName)
        defaults = nil
        suiteName = nil
        super.tearDown()
    }

    func testContinuousRefusalsRefreshOncePerBucketAcrossLaunches() throws {
        var refreshes = 0
        for i in 0..<240 {
            let store = try XCTUnwrap(UserDefaults(suiteName: suiteName))
            let now = start.addingTimeInterval(Double(i) / 4)
            let result = RefusedStarts.recordWithReload(at: now, in: store)
            XCTAssertEqual(result.entry, i == 0 ? .first : .nothing)
            if result.reload { refreshes += 1 }
        }
        XCTAssertEqual(refreshes, 12)
        let run = try XCTUnwrap(RefusedStarts.finish(at: start.addingTimeInterval(60), in: defaults))
        XCTAssertEqual(run.count, 240)
        XCTAssertEqual(run.last, start.addingTimeInterval(59.75))
        XCTAssertTrue(RefusedStarts.recordWithReload(at: run.last, in: defaults).reload)
    }

    func testReloadExceptionsAndBucketEdges() {
        func refresh(_ seconds: TimeInterval) -> Bool {
            RefusedStarts.recordWithReload(at: start.addingTimeInterval(seconds), in: defaults).reload
        }
        XCTAssertTrue(refresh(2))
        XCTAssertFalse(refresh(4.99))
        XCTAssertTrue(refresh(5))
        XCTAssertTrue(refresh(11))
        XCTAssertTrue(refresh(10)) // clock moved back in the same bucket
        defaults.removeObject(forKey: "refusedStartsLast")
        XCTAssertTrue(refresh(11)) // older build
        XCTAssertTrue(refresh(1801))
        XCTAssertTrue(refresh(1802)) // summary in the same bucket
        XCTAssertFalse(refresh(1803))
    }

    func testFirstRecord() {
        XCTAssertEqual(RefusedStarts.record(at: start, in: defaults), .first)
        XCTAssertEqual(defaults.integer(forKey: "refusedStartsCount"), 1)
        for key in ["refusedStartsSince", "refusedStartsLogged", "refusedStartsLast"] {
            XCTAssertEqual(defaults.object(forKey: key) as? Date, start, key)
        }
    }

    func testSummaryEveryHalfHour() {
        XCTAssertEqual(RefusedStarts.record(at: start, in: defaults), .first)
        XCTAssertEqual(RefusedStarts.record(at: start.addingTimeInterval(1799), in: defaults), .nothing)
        XCTAssertEqual(RefusedStarts.record(at: start.addingTimeInterval(1800), in: defaults),
                       .summary(count: 3, since: start))
        XCTAssertEqual(defaults.object(forKey: "refusedStartsLogged") as? Date, start.addingTimeInterval(1800))
        XCTAssertEqual(RefusedStarts.record(at: start.addingTimeInterval(3599), in: defaults), .nothing)
        XCTAssertEqual(RefusedStarts.record(at: start.addingTimeInterval(3601), in: defaults),
                       .summary(count: 5, since: start))
    }

    func testSummaryFallsBackToSince() {
        XCTAssertEqual(RefusedStarts.record(at: start, in: defaults), .first)
        defaults.removeObject(forKey: "refusedStartsLogged")
        XCTAssertEqual(RefusedStarts.record(at: start.addingTimeInterval(1799), in: defaults), .nothing)
        XCTAssertEqual(RefusedStarts.record(at: start.addingTimeInterval(1800), in: defaults),
                       .summary(count: 3, since: start))
    }

    func testFinishUsesLastRefusalAndClearsRun() throws {
        let last = start.addingTimeInterval(1900)
        XCTAssertEqual(RefusedStarts.record(at: start, in: defaults), .first)
        XCTAssertEqual(RefusedStarts.record(at: start.addingTimeInterval(1800), in: defaults),
                       .summary(count: 2, since: start))
        XCTAssertEqual(RefusedStarts.record(at: last, in: defaults), .nothing)
        let run = try XCTUnwrap(RefusedStarts.finish(at: start.addingTimeInterval(10_000), in: defaults))
        XCTAssertEqual(run.count, 3)
        XCTAssertEqual(run.since, start)
        XCTAssertEqual(run.last, last)
        for key in ["refusedStartsSince", "refusedStartsCount", "refusedStartsLogged", "refusedStartsLast"] {
            XCTAssertNil(defaults.object(forKey: key), key)
        }
        XCTAssertNil(RefusedStarts.finish(at: start.addingTimeInterval(10_001), in: defaults))
        XCTAssertEqual(RefusedStarts.record(at: start.addingTimeInterval(10_002), in: defaults), .first)
    }

    func testFinishWithoutRun() {
        XCTAssertNil(RefusedStarts.finish(at: start, in: defaults))
    }

    func testFinishOldRunFallsBackToNow() throws {
        defaults.set(start, forKey: "refusedStartsSince")
        defaults.set(4, forKey: "refusedStartsCount")
        defaults.set(start.addingTimeInterval(1800), forKey: "refusedStartsLogged")
        let now = start.addingTimeInterval(10_000)
        let run = try XCTUnwrap(RefusedStarts.finish(at: now, in: defaults))
        XCTAssertEqual(run.count, 4)
        XCTAssertEqual(run.since, start)
        XCTAssertEqual(run.last, now)
        for key in ["refusedStartsSince", "refusedStartsCount", "refusedStartsLogged", "refusedStartsLast"] {
            XCTAssertNil(defaults.object(forKey: key), key)
        }
    }
}
