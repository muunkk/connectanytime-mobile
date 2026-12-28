import CoreTransferable
import UniformTypeIdentifiers
import XCTest

final class ActivityExportTests: XCTestCase {
    func testSharesOriginalTextAfterClearAndRefresh() async throws {
        XCTAssertEqual(ActivityExport.exportedContentTypes(), String.exportedContentTypes())
        let histories = [
            [], ["one"], ["", "é🌴", "e\u{301}", "行\nline\r\n", ""],
            (0..<1500).map { "\($0) " + String(repeating: "🍎", count: 128) }
        ]
        for var lines in histories {
            let original = ([AppConfig.buildDescription] + lines).joined(separator: "\n")
            let snapshot = ActivityExport(lines: lines)
            lines.removeAll(keepingCapacity: true)
            lines.append("refreshed")

            for type in original.exportedContentTypes() {
                let expected = try await original.exported(as: type)
                let actual = try await snapshot.exported(as: type)
                XCTAssertEqual(actual, expected)
            }
        }
    }
}
