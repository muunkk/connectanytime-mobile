import Foundation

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

/// A path change can accelerate a pending retry or kick a live connection.
/// A fresh rejoin on this path makes only the kick redundant. If that connection
/// drops before the deadline, the retry should still get its head start.
struct PendingReconnect {
    enum Action: Equatable { case rejoin, kick, none }

    private let work: DispatchWorkItem
    var rejoined = false

    init(work: DispatchWorkItem) { self.work = work }

    func cancel() { work.cancel() }

    func action(rejoinPending: Bool, connected: Bool) -> Action {
        if rejoinPending { return .rejoin }
        return connected && !rejoined ? .kick : .none
    }
}
