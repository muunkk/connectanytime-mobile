import SwiftUI

/// Both the visible and spoken labels omit seconds at a day or more.
struct SessionDurationSchedule: TimelineSchedule, Hashable {
    let loginAt: Date
    let showsRemaining: Bool

    func entries(from startDate: Date, mode: TimelineScheduleMode) -> UnfoldFirstSequence<Date> {
        // Start at the current login-relative second, even on a mid-minute toggle
        // or if the clock has moved back before login.
        let elapsed = startDate.timeIntervalSince(loginAt).rounded(.down)
        return sequence(first: loginAt.addingTimeInterval(elapsed)) { date in
            let elapsed = date.timeIntervalSince(loginAt)
            let shown = showsRemaining ? SessionClock.limit - elapsed : elapsed
            if showsRemaining && shown <= 0 { return nil }
            guard shown >= 86_400 else { return date.addingTimeInterval(1) }

            // Duration changes on the minute. Remaining changes one second
            // after it, including the transition from 1d to 23:59:59.
            let seconds = shown.truncatingRemainder(dividingBy: 60)
            return date.addingTimeInterval(showsRemaining ? seconds + 1 : 60 - seconds)
        }
    }
}
