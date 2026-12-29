import XCTest

final class ActivityHistoryTests: XCTestCase {
    @MainActor
    func testLoadingAndNewerRefreshWins() async {
        let history = ActivityHistory()
        XCTAssertNil(history.lines)
        await history.refresh { ["first"] }
        await history.refresh {
            XCTAssertEqual(history.lines, ["first"])
            await history.refresh { ["newest"] }
            return ["older"]
        }
        XCTAssertEqual(history.lines, ["newest"])
    }

    @MainActor
    func testCancelledReadDoesNotPublish() async {
        let history = ActivityHistory()
        await Task {
            await history.refresh {
                withUnsafeCurrentTask { $0?.cancel() }
                return ["cancelled"]
            }
        }.value
        XCTAssertNil(history.lines)
    }

    @MainActor
    func testClearDiscardsPendingRead() async {
        let history = ActivityHistory()
        await history.refresh { ["first"] }
        await history.refresh {
            await history.clear { true }?.value
            return ["stale"]
        }
        XCTAssertEqual(history.lines, [])
    }

    @MainActor
    func testSlowClearKeepsSnapshotAndOrdersReopenAfterDelete() async {
        let history = ActivityHistory()
        await history.refresh { ["first"] }
        let (result, completion) = AsyncStream<Bool>.makeStream()
        let clear = history.clear {
            XCTAssertFalse(Thread.isMainThread)
            var iterator = result.makeAsyncIterator()
            return await iterator.next() ?? false
        }
        XCTAssertTrue(history.isClearing)
        XCTAssertEqual(history.lines, ["first"])
        XCTAssertNil(history.clear { XCTFail("Duplicate delete"); return false })
        await history.refresh { XCTFail("Read during clear"); return ["stale"] }
        history.invalidate()

        let reopened = ActivityHistory()
        Task { @MainActor in
            XCTAssertNil(reopened.lines)
            completion.yield(true)
            completion.finish()
        }
        await reopened.refresh {
            XCTAssertFalse(history.isClearing)
            XCTAssertEqual(history.lines, [])
            return ["later"]
        }
        await clear?.value
        XCTAssertEqual(reopened.lines, ["later"])
    }

    @MainActor
    func testFailedClearKeepsSnapshotAndAllowsRetry() async {
        let history = ActivityHistory()
        await history.refresh { ["first"] }
        await history.clear { false }?.value
        XCTAssertTrue(history.clearFailed)
        XCTAssertFalse(history.isClearing)
        XCTAssertEqual(history.lines, ["first"])
        await history.clear { true }?.value
        XCTAssertFalse(history.clearFailed)
        XCTAssertEqual(history.lines, [])
    }

    @MainActor
    func testDisappearanceDiscardsPendingReadAndAllowsReload() async {
        let history = ActivityHistory()
        await history.refresh {
            history.invalidate()
            return ["stale"]
        }
        XCTAssertNil(history.lines)
        await history.refresh { [] }
        XCTAssertEqual(history.lines, [])
    }
}
