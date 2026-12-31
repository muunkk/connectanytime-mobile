import Foundation

/// The reconnect made soon after a network appears where there was none. Other changes wait
/// 2 s, in case more follow. But here the old connection died with its network, so nothing
/// works meanwhile, and in the saved logs no other change came within 5 s.
///
/// Only when there were no other changes just before, and the server turns out to be near on
/// the new network: that's how long another change could lose its answer to a CONNECT. A plain
/// TCP connection finds that out, so the old connection stays until the new network works.
///
/// If another change does come, a try that hasn't sent its CONNECT never will: that request
/// hands the server a new session key. The normal reconnect still comes after the 2 s, unless
/// this try got through or its CONNECT is unanswered. A try that reached the server for
/// nothing is the last until the VPN is started again, so at most one key is wasted.
///
/// Told what OpenConnect does by its log lines and save handler, on its thread. Thread-safe.
final class EarlyReconnect {
    /// From the network change. Path updates that belong together come sooner than this.
    static let delay = 0.5
    /// The connection has to be there by then, also from the change.
    static let latest = 1.2
    /// ... and take no longer. Another change that loses the answer to a CONNECT costs about
    /// five round trips more, so 0.3 s.
    static let roundTrip = 0.06
    /// Without other changes before the network was lost.
    static let calm = Duration.seconds(10)

    private enum Stage { case dialing, handshake, up }
    private let lock = NSCondition()
    private var stage = Stage.up
    private var onThisNetwork = false // it got to `stage` since the last network change
    private var unanswered = false    // a CONNECT may have handed the server a new key
    private var trying = false
    private var lastChange: ContinuousClock.Instant?
    private var allowed = false       // for the last change, until the normal try
    private var late = false          // still trying after the 2 s
    private var retryDue = false
    private var held = false          // no CONNECT until OpenConnect is told to reconnect or stop
    private var off = false
    private var stopped = false

    /// Whether there may be an early try. Not while the server may hold a key it hasn't confirmed.
    var isAllowed: Bool { lock.withLock { allowed && !off && !held && !unanswered } }

    /// Whether to reconnect now. If OpenConnect has reached the server on this network by
    /// itself, that's the early try.
    func begin() -> Bool {
        lock.withLock {
            guard allowed, !off, !held, !unanswered else { return false }
            trying = true
            return !onThisNetwork || stage == .dialing
        }
    }

    func networkChanged(online: Bool, at now: ContinuousClock.Instant = .now) {
        lock.withLock {
            // The network that follows a loss is one change with it.
            if !online || !allowed { allowed = !online && lastChange.map { now - $0 > Self.calm } ?? true }
            lastChange = now
            if trying, unanswered || (onThisNetwork && stage != .dialing) { off = true }
            if trying, online {
                held = !stopped && !unanswered && !(onThisNetwork && stage == .up)
                trying = false
            }
            (onThisNetwork, late, retryDue) = (false, false, false)
        }
    }

    /// The usual 2 s are over: whether to reconnect. Not if the early try got through, or its
    /// CONNECT is unanswered: if that fails, `saw` says so. A handshake that isn't done by
    /// then may never be, on a network that swallows it, so the normal try doesn't wait. And
    /// if the phone slept meanwhile, the connection may have been forgotten.
    func settled(at now: ContinuousClock.Instant = .now) -> Bool {
        lock.withLock {
            allowed = false
            guard trying else { return true }
            let reached = onThisNetwork ? stage : .dialing
            if unanswered, reached == .handshake { late = true; return false }
            trying = false
            if reached == .handshake { off = true }
            return reached != .up || lastChange.map { now - $0 > .seconds(3) } ?? false
        }
    }

    /// Returns true if the early try failed after the 2 s, so the normal one is due: see
    /// takeRetry. OpenConnect itself would wait 10 s.
    func saw(_ line: String) -> Bool {
        lock.withLock {
            if line.hasPrefix("Reconnecting to the server") {
                stage = .dialing
            } else if line.hasPrefix("SSL negotiation with") {
                (stage, onThisNetwork) = (.handshake, true)
            } else if line.hasPrefix("Got CONNECT response") {
                (stage, onThisNetwork, unanswered) = (.up, true, false)
                if late { (trying, late) = (false, false) }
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
