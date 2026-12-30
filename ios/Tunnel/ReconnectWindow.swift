import Foundation

/// The longest wait before the next try at rejoining the session on a new connection.
enum RejoinWait {
    static let longest = 60.0

    /// `failingFor`: how long rejoins have been failing on this network; nil if the last one
    /// got through and its connection then dropped, since each of those is a new tunnel on
    /// the server. An eighth of that time, so the wait adds little to any outage and the
    /// tries stay few: about 30 in the first 10 minutes, then one a minute.
    static func limit(failingFor: Duration?) -> Double {
        failingFor.map { min(max(5, $0 / .seconds(8)), longest) } ?? longest
    }
}

/// A minute per attempt, 30 minutes for the outage. Both clocks pause during sleep.
/// Only time with a network counts toward the outage, even if a timer tick is missed.
struct ReconnectWindow {
    enum Action { case wait, retry, stop }
    static let limitMinutes = 30
    var lastAttempt: SuspendingClock.Instant
    private var onlineSince: SuspendingClock.Instant?
    private var elapsed: Duration = .zero

    init(now: SuspendingClock.Instant = .now, online: Bool) {
        lastAttempt = now
        onlineSince = online ? now : nil
    }

    mutating func networkChanged(online: Bool, at now: SuspendingClock.Instant = .now) {
        if let onlineSince { elapsed += now - onlineSince }
        onlineSince = online ? now : nil
        lastAttempt = now // a separate, debounced reconnect handles the new network
    }

    func action(at now: SuspendingClock.Instant = .now) -> Action {
        guard let onlineSince else { return .wait }
        if elapsed + (now - onlineSince) >= .seconds(Self.limitMinutes * 60) { return .stop }
        return now - lastAttempt >= .seconds(60) ? .retry : .wait
    }
}
