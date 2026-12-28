import XCTest

final class ActivityLogTests: XCTestCase {
    func testReadsExactlyTheSameBytesAsCharacterSplit() {
        let fragments = ["", "\n", "\n\n", "\r", "\r\n", " ", "\0", "東京", "👩🏽‍💻", "e\u{301}", "\u{2028}"]
        for a in fragments {
            for b in fragments {
                for c in fragments {
                    let history = a + b + c
                    let expected = history.split(separator: "\n").map { Array($0.utf8) }
                    XCTAssertEqual(ActivityLog.lines(in: history).map { Array($0.utf8) }, expected,
                                   history.debugDescription)
                }
            }
        }
    }

    func testFlushCountsPendingMessagesBeforeSplittingEmbeddedNewlines() {
        let history = (0..<1600).map { "saved \($0)" }.joined(separator: "\n\n") + "\n"
        let saved = history.split(separator: "\n").map(String.init)
        XCTAssertEqual(ActivityLog.lines(in: history), saved)
        for count in [1, 50, 1499, 1500, 1600] {
            var pending = (1..<count).map { "reconnect \($0)" }
            pending.append("東京\r\nVPN stopped\n\n")
            let expected = (saved + pending).suffix(1500).joined(separator: "\n")
            XCTAssertEqual(Array(ActivityLog.appending(pending, to: history).utf8), Array(expected.utf8))
        }
    }

    func testAppendMatchesSplitAcrossRepeatedCapWraps() {
        let lines = (0..<4507).map { "東京 \($0)\r\ne\u{301}" }
        for separator in ["\n", "\n\n"] {
            let history = "\n" + lines.joined(separator: separator) + "\n"
            for pending in [[], [""], ["a\nb", "", "👩🏽‍💻"], Array(repeating: "x", count: 1499)] {
                let expected = (lines + pending).suffix(1500).joined(separator: "\n")
                XCTAssertEqual(Array(ActivityLog.appending(pending, to: history).utf8), Array(expected.utf8))
            }
        }
    }

    func testAppendPreservesCRLFAtEndAndEmptyPendingEntries() {
        XCTAssertEqual(ActivityLog.appending(["", "b"], to: "\n\n"), "\nb")
        XCTAssertEqual(ActivityLog.appending([""], to: "a\r\n"), "a\r\n\n")
        XCTAssertEqual(ActivityLog.appending([], to: "a\r\n\n\nb\n"), "a\r\n\nb")
    }

    func testFirstFlushAndLegacyBlankLines() {
        XCTAssertEqual(ActivityLog.appending(["VPN stopped"], to: ""), "VPN stopped")
        XCTAssertEqual(ActivityLog.appending(["stop"], to: "\n\na\r\nb\n\n \n"), "a\r\nb\n \nstop")
    }
}
