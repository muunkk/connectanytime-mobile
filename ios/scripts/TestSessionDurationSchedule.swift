// Run from ios on macOS:
// swiftc -O Shared/Shared.swift App/SessionDurationSchedule.swift scripts/TestSessionDurationSchedule.swift -o /tmp/test-duration && /tmp/test-duration
import SwiftUI

@main
struct TestSessionDurationSchedule {
    static func main() {
        let login = Date(timeIntervalSinceReferenceDate: 800_000_037.123)
        let limit = Int(SessionClock.limit)
        let old = PeriodicTimelineSchedule(from: login, by: 1)

        for remaining in [false, true] {
            let schedule = SessionDurationSchedule(loginAt: login, showsRemaining: remaining)
            func labels(_ date: Date) -> (String, String) {
                let elapsed = date.timeIntervalSince(login)
                let shown = remaining ? (SessionClock.limit - elapsed).rounded(.up) : elapsed
                return ((remaining && shown >= 1 ? "−" : "") + SessionClock.span(shown), SessionClock.spoken(shown))
            }

            // Compare the last scheduled label with every original tick through expiry.
            var entries = schedule.entries(from: login, mode: .normal).makeIterator()
            var next = entries.next()
            var current = ("", "")
            var count = 0
            for date in old.entries(from: login, mode: .normal).prefix(limit + 121) {
                if next == date {
                    current = labels(date)
                    next = entries.next()
                    count += 1
                }
                precondition(current == labels(date), "Mismatch at \(date.timeIntervalSince(login))")
                precondition(next.map { $0 > date } ?? remaining)
            }
            if remaining { precondition(next == nil) }

            let start = login.addingTimeInterval(remaining ? 0 : 86_400)
            let end = start.addingTimeInterval(172_800)
            let longCount = schedule.entries(from: start, mode: .normal).prefix { $0 <= end }.count
            precondition(longCount == 2_881)
            print(remaining ? "Remaining" : "Duration", "48h: 172801 ->", longCount, "72h + 120s:", count)
        }

        // Recreate both modes mid-second, moving backwards across every boundary.
        for second in stride(from: limit + 120, through: -121, by: -1) {
            let now = login.addingTimeInterval(Double(second) + 0.875)
            for remaining in [false, true] {
                let schedule = SessionDurationSchedule(loginAt: login, showsRemaining: remaining)
                var entries = schedule.entries(from: now, mode: .normal).makeIterator()
                precondition(entries.next() == login.addingTimeInterval(Double(second)))
                let shown = remaining ? limit - second : second
                if remaining && shown <= 0 {
                    precondition(entries.next() == nil)
                    continue
                }
                // Find the first change independently by scanning the next minute.
                func bucket(_ value: Int) -> Int { value < 86_400 ? value : value / 60 * 60 }
                let step = (1...60).first { bucket(shown + (remaining ? -$0 : $0)) != bucket(shown) }!
                precondition(entries.next() == login.addingTimeInterval(Double(second + step)))
            }
        }
    }
}
