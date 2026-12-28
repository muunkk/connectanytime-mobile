// Run from ios on macOS:
// swiftc -O Shared/Shared.swift App/SessionEndSchedule.swift scripts/TestSessionEndSchedule.swift -o /tmp/test-ends && /tmp/test-ends
import SwiftUI

@main
struct TestSessionEndSchedule {
    static func main() {
        for (zone, start) in [
            ("America/New_York", "2026-03-07T12:14:37Z"),
            ("America/New_York", "2026-10-31T12:14:37Z"),
            ("Asia/Shanghai", "2026-12-29T15:59:59Z"),
            ("Australia/Lord_Howe", "2026-10-03T11:23:45Z")
        ] {
            var calendar = Calendar(identifier: .gregorian)
            calendar.timeZone = TimeZone(identifier: zone)!
            let login = ISO8601DateFormatter().date(from: start)!.addingTimeInterval(0.123)
            let schedule = SessionEndSchedule(loginAt: login, calendar: calendar)
            let entries = schedule.entries(from: login, mode: .normal)
            let old = PeriodicTimelineSchedule(from: login, by: 1)
            let count = Int(SessionClock.limit) + 1

            func label(_ now: Date) -> String {
                switch SessionClock.end(loginAt: login, now: now) {
                case .at(let end): SessionClock.day(of: end, now: now, calendar: calendar)
                case .inMinutes(let minutes): "in \(minutes) min"
                case .soon: "soon"
                }
            }

            var index = 0
            var shown = label(entries[0])
            for tick in old.entries(from: login, mode: .normal).prefix(count) {
                if index + 1 < entries.count && entries[index + 1] <= tick {
                    index += 1
                    shown = label(entries[index])
                }
                precondition(shown == label(tick), "\(zone) at \(tick)")
            }
            precondition(entries.count <= 65 && index == entries.count - 1)

            // Reopening just before or after each transition and well past expiry.
            for date in entries + [login.addingTimeInterval(SessionClock.limit + 600)] {
                for offset in [-0.1, 0.0, 0.1] {
                    let resumed = date.addingTimeInterval(offset)
                    if resumed < login { continue }
                    let tick = old.entries(from: resumed, mode: .normal).first(where: { _ in true })!
                    let expected = [tick] + entries.filter { $0 > tick }
                    precondition(schedule.entries(from: resumed, mode: .normal) == expected)
                }
            }
            print(zone, start, count, "->", entries.count, "entries")
        }
    }
}
