import SwiftUI

/// Match the login-relative seconds of the duration row, skipping unchanged labels.
struct SessionEndSchedule: TimelineSchedule, Hashable {
    let loginAt: Date
    let calendar: Calendar

    func entries(from startDate: Date, mode: TimelineScheduleMode) -> [Date] {
        // Render immediately, including when reopening mid-countdown or after expiry.
        let now = loginAt.addingTimeInterval(startDate.timeIntervalSince(loginAt).rounded(.down))
        let end = loginAt.addingTimeInterval(SessionClock.limit)
        var dates = [now]

        // Local days can be shorter or longer than 24 hours.
        var day = now
        while let midnight = calendar.dateInterval(of: .day, for: day)?.end, midnight > day {
            let tick = loginAt.addingTimeInterval(midnight.timeIntervalSince(loginAt).rounded(.up))
            guard end.timeIntervalSince(tick) >= 3600 else { break }
            dates.append(tick)
            day = tick
        }

        // Exactly 3600 seconds left still shows the date, and 60 still shows "1 min".
        for minutes in (1...60).reversed() {
            let tick = end.addingTimeInterval(1 - Double(minutes * 60))
            if tick > now { dates.append(tick) }
        }
        return dates
    }
}
