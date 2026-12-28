import XCTest

final class SessionClockTests: XCTestCase {
    private let login = Date(timeIntervalSince1970: 1_800_000_000)

    func testSpokenCacheMatchesFormatterInBothDirections() {
        let cache = SessionClock.SpokenCache()
        let samples = [-1, 0, 1, 58, 59.999, 60, 61, 119.999, 120, 3599, 3600, 3659, 86399, 86400, 86459, SessionClock.limit]
        for seconds in samples + samples.reversed() {
            XCTAssertEqual(cache.value(for: seconds), SessionClock.spoken(seconds), "at \(seconds) seconds")
        }
    }

    func testSpanUnderADayKeepsTheHour() {
        XCTAssertEqual(SessionClock.span(0), "0:00:00")
        XCTAssertEqual(SessionClock.span(14 * 60 + 7), "0:14:07")
        XCTAssertEqual(SessionClock.span(2 * 3600 + 14 * 60 + 7), "2:14:07")
        XCTAssertEqual(SessionClock.span(86_399), "23:59:59")
    }

    func testSpanFromADayOnIsInDaysLeavingOutZeroParts() {
        XCTAssertEqual(SessionClock.span(86_400), "1d")
        XCTAssertEqual(SessionClock.span(86_400 + 4 * 3600), "1d 4h")
        XCTAssertEqual(SessionClock.span(86_400 + 14 * 60), "1d 14m")
        XCTAssertEqual(SessionClock.span(2 * 86_400 + 23 * 3600 + 13 * 60 + 59), "2d 23h 13m")
    }

    func testSpanNeverGoesNegative() {
        XCTAssertEqual(SessionClock.span(-5), "0:00:00")
    }

    func testEndIsTheLimitWhileAnHourOrMoreIsLeft() {
        let end = login.addingTimeInterval(SessionClock.limit)
        XCTAssertEqual(SessionClock.end(loginAt: login, now: login), .at(end))
        XCTAssertEqual(SessionClock.end(loginAt: login, now: end.addingTimeInterval(-3600)), .at(end))
    }

    func testEndCountsMinutesInTheLastHour() {
        let end = login.addingTimeInterval(SessionClock.limit)
        XCTAssertEqual(SessionClock.end(loginAt: login, now: end.addingTimeInterval(-3599)), .inMinutes(59))
        XCTAssertEqual(SessionClock.end(loginAt: login, now: end.addingTimeInterval(-47 * 60 - 30)), .inMinutes(47))
        XCTAssertEqual(SessionClock.end(loginAt: login, now: end.addingTimeInterval(-60)), .inMinutes(1))
    }

    func testEndIsSoonUnderAMinuteAndPastTheLimit() {
        let end = login.addingTimeInterval(SessionClock.limit)
        XCTAssertEqual(SessionClock.end(loginAt: login, now: end.addingTimeInterval(-59)), .soon)
        XCTAssertEqual(SessionClock.end(loginAt: login, now: end.addingTimeInterval(600)), .soon)
    }

    func testDayIsTodayTomorrowOrWeekday() {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = TimeZone(identifier: "Asia/Shanghai")!
        let now = calendar.date(from: DateComponents(year: 2026, month: 11, day: 30, hour: 9))! // a Monday
        XCTAssertEqual(SessionClock.day(of: now.addingTimeInterval(3 * 3600), now: now, calendar: calendar), "Today")
        XCTAssertEqual(SessionClock.day(of: now.addingTimeInterval(24 * 3600), now: now, calendar: calendar), "Tomorrow")
        // In the calendar's time zone, whatever the Mac's: 09:00 Thursday in Shanghai.
        XCTAssertEqual(SessionClock.day(of: now.addingTimeInterval(72 * 3600), now: now, calendar: calendar,
                                        locale: Locale(identifier: "en_US")), "Thu")
    }
}
