import Foundation

/// The reconnect made soon after a network appears where there was none. Other changes wait
/// 2 s, in case more follow. But here the old connection died with its network, so nothing
/// works meanwhile, and in the saved logs no other change came within 5 s.
///
/// If one does come, a try that hasn't sent its CONNECT never will: that request hands the
/// server a new session key. The normal reconnect still comes after the 2 s, unless this try
/// got through or has reached the server by then. A try that reached the server for nothing
/// is the last until the VPN is started again, so at most one key or handshake is wasted.
///
/// Told what OpenConnect does by its log lines and save handler, on its thread. Thread-safe.
final class EarlyReconnect {
    /// From the network change. Path updates that belong together come sooner than this.
    static let delay = 0.5
    /// How long its TLS handshake may take in all, if the usual 2 s end during it: if the
    /// network swallows it, the normal try mustn't wait.
    static let handshake = Duration.seconds(1)
    enum Action: Equatable { case kick, wait(Duration), none }

    private enum Stage { case dialing, handshake, up }
    private let lock = NSCondition()
    private var stage = Stage.up
    private var handshakeBegan = SuspendingClock.now
    private var onThisNetwork = false // it got to `stage` since the last network change
    private var unanswered = false    // a CONNECT may have handed the server a new key
    private var trying = false
    private var began: ContinuousClock.Instant? // the last early try
    private var late = false          // still trying after the 2 s
    private var retryDue = false
    private var held = false          // no CONNECT until OpenConnect is told to reconnect or stop
    private var off = false
    private var stopped = false

    /// Whether to reconnect now. If OpenConnect has reached the server on this network by
    /// itself, that's the early try. Not while the server may hold a key it hasn't confirmed.
    func begin(at now: ContinuousClock.Instant = .now) -> Bool {
        lock.withLock {
            guard !off, !held, !unanswered else { return false }
            (trying, began) = (true, now)
            return !onThisNetwork || stage == .dialing
        }
    }

    func networkChanged(online: Bool, at now: ContinuousClock.Instant = .now) {
        lock.withLock {
            // Also just after the 2 s, when the normal one wouldn't have reached it yet.
            let recent = began.map { now - $0 < .seconds(5) } ?? false
            if trying || recent, unanswered || (onThisNetwork && stage != .dialing) { off = true }
            if trying, online {
                held = !stopped && !unanswered && !(onThisNetwork && stage == .up)
                trying = false
            }
            (onThisNetwork, late, retryDue) = (false, false, false)
        }
    }

    /// The usual 2 s are over: whether to reconnect, or ask `again` after a wait. Neither if
    /// the try got through, or its CONNECT is unanswered: if that fails, `saw` says so.
    ///
    /// The 2 s don't count sleep: after more than a nap in them, the connection may be dead.
    func settled(again: Bool = false, at now: SuspendingClock.Instant = .now, awake: ContinuousClock.Instant = .now) -> Action {
        lock.withLock {
            guard trying else { return again ? .none : .kick }
            if onThisNetwork, stage == .up { trying = false; return awake - (began ?? awake) > .seconds(30) ? .kick : .none }
            late = true
            if unanswered, stage == .handshake { return .none }
            if onThisNetwork, stage == .handshake {
                let left = Self.handshake - (now - handshakeBegan)
                if left > .zero { return .wait(left) }
                off = true
            }
            (trying, late) = (false, false)
            return .kick
        }
    }

    /// Returns true if the early try failed after the 2 s, so the normal one is due: see
    /// takeRetry. OpenConnect itself would wait 10 s.
    func saw(_ line: String, at now: SuspendingClock.Instant = .now) -> Bool {
        lock.withLock {
            if line.hasPrefix("Reconnecting to the server") {
                stage = .dialing
            } else if line.hasPrefix("SSL negotiation with") {
                (stage, onThisNetwork, handshakeBegan) = (.handshake, true, now)
            } else if line.hasPrefix("Got CONNECT response") {
                (stage, onThisNetwork, unanswered) = (.up, true, false)
            } else if line.hasPrefix("sleep ") {
                if trying, onThisNetwork, stage == .handshake { off = true }
                stage = .dialing
                if trying, late { (trying, late, retryDue) = (false, false, true) }
            }
            return retryDue
        }
    }

    /// False if the network has changed since: that has a reconnect of its own.
    func takeRetry() -> Bool {
        lock.withLock {
            defer { retryDue = false }
            return retryDue
        }
    }

    /// From OpenConnect's save handler. Before a CONNECT with a new key, waits for as long as
    /// it's held. What ends that is always a request to reconnect or stop, made first, and
    /// then OpenConnect drops the CONNECT unsent (openconnect-strap-cookie.patch).
    func beforeConnect() {
        lock.withLock {
            guard stage != .up else { return } // called again because the server took the key
            if held {
                while held { lock.wait() }
            } else {
                unanswered = true
            }
        }
    }

    /// OpenConnect has been told to reconnect.
    func reconnecting(early: Bool) {
        lock.withLock {
            held = false
            if !early { (trying, late, retryDue) = (false, false, false) }
            lock.broadcast()
        }
    }

    /// OpenConnect has been told to stop, for good.
    func stop() {
        lock.withLock {
            (held, stopped) = (false, true)
            lock.broadcast()
        }
    }

    /// The tunnel runs on a new OpenConnect session.
    func newSession() {
        lock.withLock {
            (stage, onThisNetwork, unanswered) = (.up, false, false)
            (trying, late, retryDue, held) = (false, false, false, false)
        }
    }
}
