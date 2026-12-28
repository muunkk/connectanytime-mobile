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
            history.clear()
            return ["stale"]
        }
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
