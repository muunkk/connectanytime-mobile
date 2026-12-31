import Network
import NetworkExtension
import os

final class PacketTunnelProvider: NEPacketTunnelProvider {
    private let logger = Logger(subsystem: "com.muunkk.connectanytime", category: "tunnel")
    private let queue = DispatchQueue(label: "connectanytime.tunnel")
    private var session: OpaquePointer?
    /// Guards freeing `session` against stopTunnel cancelling it. stopTunnel can't
    /// use `queue`: that's blocked while logging in (waiting for Duo).
    private let sessionLock = NSLock()
    private var _stopping = false
    /// The single retry wait on `queue`, under sessionLock.
    private var _retryWait: DispatchSemaphore?
    /// An early rejoin was given up on, so this start makes no more (see resumeEarly).
    /// Only touched on `queue`.
    private var earlyGaveUp = false
    /// Early rejoins whose thread hasn't returned yet, under sessionLock.
    private var _earlyRunning = 0
    /// The rejoin under way, so a timer can abort it if it hangs (under sessionLock).
    private var _resumeToken: UUID?
    /// Likewise the login under way (see connectWithDeadline), and whether it ran out of time.
    private var _loginToken: UUID?
    private var _loginTimedOut = false
    /// Set by stopTunnel on iOS's thread, read on `queue`.
    private var stopping: Bool { sessionLock.withLock { _stopping } }
    private var pathMonitor: NWPathMonitor?
    private var lastNetwork: String?
    private var watchdog: DispatchSourceTimer?
    private var outage: ReconnectWindow?
    private var givingUp = false
    /// Bumped whenever a reconnect starts, so the result of an earlier one (such as a
    /// slow settings update) can't mark a newer one as done or end it.
    private var reconnectEpoch = 0
    /// Tunnel settings: the last ones iOS confirmed, and the newest the server sent.
    private var installedKey: String?
    private var wanted: WantedSettings?
    private var applyingSettings = false

    private struct WantedSettings {
        let key: String
        let settings: NEPacketTunnelNetworkSettings
        let epoch: Int // the reconnect that produced them
    }
    private var pendingReconnect: DispatchWorkItem?
    /// The next try at rejoining the session on a new connection (see rejoin).
    private var pendingRejoin: DispatchWorkItem?
    private var lastRejoin: ContinuousClock.Instant?
    private var rejoinTries = 0
    private var server = ""
    private var user = ""
    /// iOS's tunnel interface, kept across rejoins. -1 until the tunnel is up.
    private var tunFD: Int32 = -1
    /// Why we ended the connection, when it's our doing rather than OpenConnect's.
    private var endReason: String?

    /// OpenConnect's own limit on retrying a dropped connection. The watchdog restarts
    /// its attempts every minute, so this isn't reached; and when its connection does
    /// end, we rejoin the session on a new one (see rejoin).
    private static let reconnectTimeout: Int32 = 30 * 60

    override func startTunnel(options: [String: NSObject]?, completionHandler: @escaping (Error?) -> Void) {
        // Refresh the Control Center toggle whichever way this ends; otherwise it can
        // keep showing "Connected" after a failed or dropped connection. Before the
        // completion too: iOS may tear this process down right after a failure.
        let done: (Error?) -> Void = { error in
            VPNQuickControl.reloadControl()
            completionHandler(error)
            VPNQuickControl.reloadControl()
        }
        let manual = options?[AppConfig.manualStartKey] != nil
        guard let proto = protocolConfiguration as? NETunnelProviderProtocol,
              let user = proto.username, !user.isEmpty else {
            log(AppConfig.buildDescription)
            return done(failure("Open ConnectAnytime and enter your NetID."))
        }
        let server = proto.serverAddress ?? AppConfig.defaultServer
        self.server = server
        self.user = user
        let saved = savedSession()
        // One saved for another NetID or server, before you changed it: no use now.
        if saved == nil, sessionStore.load() != nil { sessionStore.clear() }
        // An automatic start with no session to rejoin can only fail, and Stay Connected
        // asks again at once, several times a second, until the app is opened (only the
        // app can turn it off). Note the run of them instead of each one, so the log
        // keeps what led up to it.
        if saved == nil, !KeychainItem.isLocked(SavedSessionItem.account),
           let refusal = Self.loginRefusal(manual: manual) {
            RefusedStarts.note(refusal, log: log)
            return done(NSError(domain: "ConnectAnytime", code: 1, userInfo: [NSLocalizedDescriptionKey: refusal]))
        }
        RefusedStarts.end(log: log)
        log(AppConfig.buildDescription)
        if RunMarker.isSet {
            // Set while the tunnel is up, cleared whenever it stops: so the last run ended
            // without stopping, e.g. iOS ended the extension or it crashed.
            log("The VPN extension quit unexpectedly last time")
            RunMarker.clear()
        }
        log("Connecting to \(server) (\(manual ? "manual" : "auto")\(saved != nil ? ", rejoining session" : ""))")

        queue.async {
            let s: OpaquePointer
            do {
                s = try self.startSession(saved, manual: manual)
            } catch {
                return done(error)
            }
            // Stopped just as the login finished: don't bring the tunnel up. (saveSession
            // doesn't keep a session you just disconnected.)
            if self.stopping {
                self.finishSession()
                return done(self.failure("Cancelled."))
            }

            var cfg = ocb_config()
            guard ocb_get_config(s, &cfg) == 0 else {
                self.finishSession()
                return done(self.failure("The server didn't send tunnel settings."))
            }
            let settings = Self.networkSettings(cfg, server: server)
            let key = String(cString: cfg.key)
            ocb_config_free(&cfg)

            self.setTunnelNetworkSettings(settings) { error in
                self.queue.async { if error == nil { self.installedKey = key } }
                if let error {
                    self.queue.async { self.finishSession() }
                    return done(self.failure("Couldn't apply VPN settings: \(error.localizedDescription)"))
                }
                let fd = ocb_find_utun_fd()
                guard fd >= 0 else {
                    self.queue.async { self.finishSession() }
                    return done(self.failure("Couldn't find the tunnel interface."))
                }
                self.log("Connected")
                RefusedStarts.clearNotification()
                self.sessionLock.withLock { if !self._stopping { RunMarker.set() } } // see stopTunnel
                done(nil)
                // The toggle says "Connecting…" until it reads the VPN as up, which iOS may
                // only report a moment after done's refresh; once more later, in case iOS
                // drops a refresh from the extension.
                for delay in [1.0, 5.0] {
                    DispatchQueue.global().asyncAfter(deadline: .now() + delay) { VPNQuickControl.reloadControl() }
                }
                self.queue.async {
                    self.tunFD = fd
                    self.watchNetwork()
                    self.run(s)
                }
            }
        }
    }

    /// Try the existing session first. Only a manual start can cross into login.
    private func startSession(_ saved: SavedSession?, manual: Bool) throws -> OpaquePointer {
        var unanswered: SavedSession?
        if let saved {
            let (resumed, result) = try restore(saved, manual: manual)
            if let resumed {
                saveSession(resumed)
                return resumed
            }
            if result == OCB_UNREACHABLE { unanswered = saved }
        }
        if saved == nil, KeychainItem.isLocked(SavedSessionItem.account) {
            throw failure("Unlock your iPhone to reconnect the VPN.")
        }
        if let refusal = Self.loginRefusal(manual: manual) { throw failure(refusal) }
        guard let password = SharedKeychain.read() else {
            throw failure("Open ConnectAnytime and save your password.")
        }
        // Unless it may still be rejoined, the login time goes with the old session.
        if unanswered == nil { SessionClock.clear() }
        let (session, isNew) = try login(password: password, unanswered: unanswered)
        guard isNew else {
            saveSession(session)
            return session
        }
        // A new login time belongs only to the new session, once saved.
        SessionClock.clear()
        saveSession(session) { SessionClock.loggedIn() }
        return session
    }

    /// A refusal ends the saved session. A network failure leaves it available
    /// for the next automatic start, even when the server might hold a newer key.
    /// If the network comes back during a wait, one extra try is made right away. The four
    /// scheduled ones still happen when they would have, so an extra try that fails, or
    /// hangs, costs nothing: seven at most. A manual start gets one try, and its result.
    private func restore(_ saved: SavedSession, manual: Bool) throws -> (OpaquePointer?, Int32) {
        var message = [CChar](repeating: 0, count: 512)
        var attempt = 1
        /// Whether the server ended the session.
        func ended(_ result: Int32) throws -> Bool {
            if stopping { throw failure("Cancelled.") }
            guard result == OCB_SESSION_ENDED else { return false }
            log("The server has ended the saved session")
            sessionStore.clear()
            return true
        }
        while true {
            let (resumed, result) = resume(saved, err: &message)
            if let resumed { return (resumed, 0) }
            if try ended(result) || manual { return (nil, result) }
            guard attempt < 4 else { throw failure(String(cString: message)) }
            let retryAt = ContinuousClock.now + .seconds(Double(attempt) * 5)
            if networkReturns(saved, before: retryAt) {
                let (resumed, result) = resumeEarly(saved, until: retryAt)
                if let resumed { return (resumed, 0) }
                if try ended(result) { return (nil, result) }
            }
            guard pause(until: retryAt) else { throw failure("Cancelled.") }
            attempt += 1
        }
    }

    /// A new network may take a few seconds to come up. Retry only if the
    /// bridge knows it never started sending a password or Duo answer.
    /// `unanswered`: a saved session the server hasn't answered about. It's tried during
    /// the waits, since rejoining needs no password or Duo. The logins still start exactly
    /// when they would have: one made later could reach the server where it otherwise
    /// wouldn't have, and send a Duo push nobody expects. `isNew` is false if it rejoined.
    private func login(password: String, unanswered: SavedSession?) throws -> (OpaquePointer, isNew: Bool) {
        var saved = unanswered
        var message = [CChar](repeating: 0, count: 512)
        var attempt = 1
        while true {
            guard let client = newSession(server: server, user: user, password: password) else {
                throw failure(stopping ? "Cancelled." : "Couldn't start the VPN client.")
            }
            let (result, timedOut) = connectWithDeadline(client, err: &message)
            if result == 0 { return (client, true) }
            finishSession()
            if stopping { throw failure("Cancelled.") }
            if timedOut {
                throw failure("The VPN server stopped answering during the login. Tap Connect to try again.")
            }
            let reason = String(cString: message)
            guard result == OCB_UNREACHABLE, attempt < 3 else { throw failure(reason) }
            log("\(reason) Trying again")
            let retryAt = ContinuousClock.now + .seconds(Double(attempt) * 3)
            if let session = saved {
                let (resumed, result) = rejoin(session, before: retryAt)
                if let resumed { return (resumed, false) }
                // It answered, so only a login is left. One that gets through replaces the
                // stored session; otherwise the next start asks about it again.
                if result != OCB_UNREACHABLE { saved = nil }
            }
            guard pause(until: retryAt) else { throw failure("Cancelled.") }
            attempt += 1
        }
    }

    /// Tries `saved` once a second until the login due at `retryAt`, for as long as the
    /// server doesn't answer. A try still going by then is given up on, so the login is
    /// never late (see resumeEarly). None starts while an earlier one is stuck in a name
    /// lookup, or with under 0.4 s left, too little to get through.
    private func rejoin(_ saved: SavedSession, before retryAt: ContinuousClock.Instant) -> (OpaquePointer?, Int32) {
        var next = ContinuousClock.now + .milliseconds(500)
        while retryAt - next >= .milliseconds(400), pause(until: next),
              sessionLock.withLock({ _earlyRunning == 0 }) {
            let (resumed, result) = resumeEarly(saved, until: retryAt)
            if resumed != nil || result != OCB_UNREACHABLE { return (resumed, result) }
            next = max(next + .seconds(1), ContinuousClock.now)
        }
        return (nil, OCB_UNREACHABLE)
    }

    override func stopTunnel(with reason: NEProviderStopReason, completionHandler: @escaping () -> Void) {
        // Log out when you disconnect. When iOS stops the tunnel on its own (no network,
        // sleep, an update), leave the server's session open, like Cisco's client, so
        // the next start rejoins it without Duo.
        let logOut = Self.endsSession(reason)
        log("Stopping (\(Self.describe(reason))\(logOut ? "" : ", keeping the session"))")
        sessionLock.withLock {
            _stopping = true
            _retryWait?.signal()
            if let s = session { logOut ? ocb_cancel(s) : ocb_detach(s) }
            RunMarker.clear() // under the lock, so startTunnel can't set it again after
        }
        // Before completing, and for good: a save still under way on another thread (see
        // saveSession) has either finished, and is deleted here, or finds the session
        // logged out. iOS may end this process as soon as the completion handler runs.
        if logOut { sessionStore.logOut() }
        ActivityLog.flush()
        completionHandler()
        VPNQuickControl.reloadControl()
    }

    /// When the phone went to sleep (under sessionLock), for the Activity log: whether a
    /// session ends while it's asleep, and for how long it slept.
    private var _asleepSince: Date?

    override func sleep(completionHandler: @escaping () -> Void) {
        sessionLock.withLock { _asleepSince = Date() }
        ActivityLog.flush() // iOS may suspend this process
        completionHandler()
    }

    override func wake() {
        guard let since = sessionLock.withLock({ () -> Date? in
            defer { _asleepSince = nil }
            return _asleepSince
        }) else { return }
        let minutes = Int(Date().timeIntervalSince(since) / 60)
        // Brief naps are frequent and say little; a long one is what an overnight drop follows.
        if minutes >= 1 {
            log("Woke after \(minutes) min asleep (since \(since.formatted(date: .omitted, time: .shortened)))")
        }
    }

    // MARK: Helpers

    /// A new OpenConnect session, set as the current one. Nil if creating it failed
    /// or the tunnel is already stopping.
    /// `early`: nil too once that rejoin has been given up on.
    private func newSession(server: String, user: String, password: String,
                            early: EarlyResume? = nil) -> OpaquePointer? {
        let ctx = Unmanaged.passUnretained(self).toOpaque()
        guard let s = ocb_new(server, user, password, AppConfig.duoSecondPassword, { ctx, _, line in
            guard let ctx, let line else { return }
            Unmanaged<PacketTunnelProvider>.fromOpaque(ctx).takeUnretainedValue().log(String(cString: line))
        }, { ctx, event, cfg in
            guard let ctx else { return }
            let provider = Unmanaged<PacketTunnelProvider>.fromOpaque(ctx).takeUnretainedValue()
            // cfg is only valid during this call.
            let config = cfg.map { (String(cString: $0.pointee.key),
                                    PacketTunnelProvider.networkSettings($0.pointee, server: provider.server)) }
            provider.queue.async {
                switch Int(event) {
                case Int(OCB_ATTEMPT): provider.reconnecting(attempt: true)
                case Int(OCB_RECONNECTED): provider.reconnected(config)
                default: provider.reconnecting()
                }
            }
        }, ctx) else { return nil }
        // While the tunnel is up, OpenConnect has the session saved before each request
        // that hands the server a new key, and when the server has taken it. On
        // OpenConnect's thread, which waits: see saveSession.
        ocb_set_save_handler(s) { ctx, s in
            guard let ctx, let s else { return }
            Unmanaged<PacketTunnelProvider>.fromOpaque(ctx).takeUnretainedValue().saveSession(s)
        }
        // Checked under the lock stopTunnel takes, so a stop can't slip in between and
        // leave this session running, say waiting for Duo.
        let stopped = sessionLock.withLock {
            let stopped = _stopping || early?.over == true
            if !stopped { session = s }
            return stopped
        }
        if stopped { ocb_free(s) }
        return stopped ? nil : s
    }

    /// The session from the last login, if it's for this server and NetID.
    private func savedSession() -> SavedSession? {
        sessionStore.load().flatMap { $0.server == server && $0.user == user ? $0 : nil }
    }

    /// Keeps what rejoining `s` takes, as it stands now. Every connection leaves the
    /// server holding a new key for the session (see SavedSession), and iOS can end the
    /// extension without warning, after which the next start can only rejoin with what
    /// was saved. So this follows the login, each rejoin and reconnect, and the end of a
    /// run; and while the tunnel is up OpenConnect calls it too, on its own thread,
    /// before each request that presents a new key and when the server has taken it
    /// (ocb_set_save_handler). That request isn't sent until this returns, so the key is
    /// in the Keychain before the server can hold it, even if the answer never comes.
    /// The address saved is the one the session was made on (see ocb_session_saved): a
    /// later one, from an IPv6-only network, would read as a translated one.
    /// Never undoes a Disconnect's logout, or leaves an older session in place of a
    /// newer one: the store reads the session and writes it in one step (SessionStore).
    /// Thread-safe, and waits for nothing but the Keychain; in particular not for
    /// `queue`, which a login or a rejoin may be holding.
    /// `kept`: see SessionStore.save.
    private func saveSession(_ s: OpaquePointer, kept: () -> Void = {}) {
        let (server, user) = (self.server, self.user) // set before any session exists
        let saved = sessionStore.save({
            var now = ocb_saved()
            guard ocb_session_saved(s, &now) == 0 else { return nil }
            defer { ocb_saved_free(&now) } // wipes its copies of the cookies
            func str(_ p: UnsafeMutablePointer<CChar>?) -> String? { p.map { String(cString: $0) } }
            return SavedSession(server: server, user: user,
                                url: String(cString: now.url), cookie: String(cString: now.cookie),
                                dnsName: str(now.dnsname), ip: str(now.ip), candidate: str(now.candidate))
        }, kept: kept)
        // Without it the next start can't rejoin, or rejoins with a key the server has
        // since replaced. Said once; the next save tries again.
        if saved == .failed(first: true) { log("Couldn't save the VPN session to the Keychain") }
    }

    /// Rejoins `saved` on a new OpenConnect session, which becomes the current one.
    /// Returns it, or nil with ocb_resume's result (OCB_SESSION_ENDED if the server no
    /// longer has the session). If the server refuses the saved cookie and a reconnect
    /// left a candidate (see SavedSession), that's tried too, once, before the session
    /// counts as ended. If the candidate's attempt fails some other way, such as the
    /// network dropping, the result is that failure, not the cookie's refusal: the
    /// session is kept and the caller tries again later. Blocks; call on `queue`, or for
    /// `early` while `queue` waits for it.
    private func resume(_ saved: SavedSession, err: inout [CChar],
                        early: EarlyResume? = nil) -> (OpaquePointer?, Int32) {
        var failed = false // the last attempt's ocb_resume failed, and `err` says why
        let (s, result) = saved.rejoin(refused: { $0.1 == OCB_SESSION_ENDED }) { cookie, isCandidate in
            // The last reconnect sent the server a newer key and never heard back: the
            // server may hold that one. One more request; no password, no Duo.
            if isCandidate { log("The saved session key was refused; trying the newer one") }
            let attempt = resumeOnce(saved, cookie: cookie, err: &err, early: early)
            failed = attempt.failed
            return (attempt.session, attempt.result)
        }
        if failed { log("Couldn't rejoin the session: \(String(cString: err))") }
        return (s, result)
    }

    /// One attempt at rejoining `saved`, presenting `cookie`. `failed`: ocb_resume ran
    /// and failed, leaving its reason in `err`. A connect or TLS handshake has no timeout
    /// of its own, so an attempt that hangs is aborted after 30 s.
    private func resumeOnce(_ saved: SavedSession, cookie: String, err: inout [CChar],
                            early: EarlyResume?) -> (session: OpaquePointer?, result: Int32, failed: Bool) {
        guard let s = newSession(server: server, user: user, password: "", early: early) else { return (nil, -1, false) }
        let token = UUID()
        sessionLock.withLock { if session == s { _resumeToken = token } } // else given up on: see below
        let timer = DispatchSource.makeTimerSource(queue: .global())
        timer.schedule(deadline: .now() + 30, repeating: 1)
        var logged = false
        timer.setEventHandler { [weak self] in
            guard let self else { return timer.cancel() }
            let stuck = self.sessionLock.withLock {
                guard self._resumeToken == token, let s = self.session else { return false }
                ocb_detach(s) // fails the attempt, leaving the server's session open
                return true
            }
            guard stuck else { return timer.cancel() }
            if !logged { self.log("Rejoining is taking too long; giving up on this attempt") }
            logged = true
        }
        timer.resume()
        defer { timer.cancel() }
        let result = ocb_resume(s, saved.url, cookie, saved.dnsName, saved.ip, &err, err.count)
        // Given up on meanwhile (see resumeEarly): `session` may already be the next one.
        // Let go of it in the same step, and free only `s`: never whatever is there by then.
        let current = sessionLock.withLock {
            guard session == s else { return false }
            _resumeToken = nil
            if result != 0 { session = nil }
            return true
        }
        if current, result == 0 { return (s, 0, false) }
        ocb_free(s)
        return (nil, current ? result : -1, current)
    }

    /// A rejoin made before its scheduled time. Both under sessionLock.
    private final class EarlyResume {
        var result: (OpaquePointer?, Int32)?
        var over = false // given up on: it must leave `session` alone and free its own
    }

    /// Rejoins `saved` ahead of the try due at `retryAt`, giving up by then so that one
    /// isn't held up. On a thread of its own: a name lookup can't be interrupted, so one
    /// that hangs is left to end by itself. Detaching keeps the server's session.
    /// Whether it got through or was given up on is settled under the lock, so one that
    /// succeeds just then is either used or freed, never used after being told to stop.
    private func resumeEarly(_ saved: SavedSession, until retryAt: ContinuousClock.Instant) -> (OpaquePointer?, Int32) {
        let early = EarlyResume()
        let done = DispatchSemaphore(value: 0)
        sessionLock.withLock { _earlyRunning += 1 }
        Thread { // keeps self, which OpenConnect's callbacks use, until it returns
            var err = [CChar](repeating: 0, count: 512)
            let result = self.resume(saved, err: &err, early: early)
            let unwanted = self.sessionLock.withLock {
                self._earlyRunning -= 1
                if !early.over { early.result = result }
                return early.over ? result.0 : nil
            }
            if let unwanted { ocb_free(unwanted) }
            done.signal()
        }.start()
        pause(until: retryAt, orSignal: done)
        return sessionLock.withLock {
            if let result = early.result { return result }
            early.over = true
            earlyGaveUp = true
            if let s = session, !_stopping { ocb_detach(s) } // stopTunnel has told it already
            session = nil
            _resumeToken = nil
            return (nil, OCB_UNREACHABLE)
        }
    }

    /// Waits for the network to come back, until `retryAt` at the latest. False if it
    /// didn't, or so late that the scheduled try is as good. Not once an early rejoin has
    /// been given up on: its lookup may still be stuck, and they mustn't pile up.
    private func networkReturns(_ saved: SavedSession, before retryAt: ContinuousClock.Instant) -> Bool {
        guard !earlyGaveUp,
              let host = saved.dnsName ?? URL(string: saved.url)?.host else { return false }
        let wake = DispatchSemaphore(value: 0)
        let network = NetworkReturn(host: host) { wake.signal() }
        defer { network.cancel() }
        while pause(until: retryAt, orSignal: wake), ContinuousClock.now < retryAt {
            // Not if it went away again just now.
            if network.ready { return retryAt - ContinuousClock.now > .milliseconds(100) }
        }
        return false
    }

    /// Logs in on `s` (ocb_connect). Reaching the server has no timeout of its own, and a
    /// network that drops traffic, say a hotspot whose phone has no signal, would hang it
    /// until you tap Disconnect. So it's aborted if it hasn't sent the password within
    /// 20 s, failing with OCB_UNREACHABLE (safe to retry). Once the password is sent the
    /// server waits for Duo, which gives up after about a minute, so it's only aborted
    /// after 3 minutes; `timedOut` is then true, and it mustn't be retried: that would
    /// send another Duo push. Blocks; call on `queue`.
    private func connectWithDeadline(_ s: OpaquePointer, err: inout [CChar]) -> (Int32, timedOut: Bool) {
        let token = UUID()
        sessionLock.withLock { _loginToken = token; _loginTimedOut = false }
        let start = DispatchTime.now()
        let timer = DispatchSource.makeTimerSource(queue: .global())
        timer.schedule(deadline: start + 20, repeating: 1)
        var logged = false
        timer.setEventHandler { [weak self] in
            guard let self else { return timer.cancel() }
            let late = DispatchTime.now() >= start + 180
            let (current, aborted) = self.sessionLock.withLock {
                guard self._loginToken == token, let s = self.session else { return (false, false) }
                if ocb_cancel_unless_answered(s) { return (true, true) } // password not sent
                if late {
                    self._loginTimedOut = true
                    ocb_cancel(s) // no cookie yet, so nothing to log out of
                }
                return (true, false)
            }
            guard current else { return timer.cancel() } // ocb_connect returned
            if aborted, !logged {
                self.log("The VPN server didn't answer within 20 s")
                logged = true
            }
        }
        timer.resume()
        defer { timer.cancel() }
        let result = ocb_connect(s, &err, err.count)
        let timedOut = sessionLock.withLock {
            _loginToken = nil
            return _loginTimedOut
        }
        if timedOut { log("No answer from the VPN server for 3 minutes during the login") }
        return (result, timedOut && result != 0)
    }

    /// Waits until a given time or a signal on `wait`, returning early (false) if the
    /// tunnel is stopping.
    @discardableResult
    private func pause(until: ContinuousClock.Instant, orSignal wait: DispatchSemaphore = .init(value: 0)) -> Bool {
        // Register before checking stopping so a concurrent stop can't be missed.
        sessionLock.withLock { _retryWait = wait }
        defer { sessionLock.withLock { _retryWait = nil } }
        if stopping { return false }

        // A dispatch timeout pauses during device sleep. Keep the continuous
        // deadline and let either it or stopTunnel wake this synchronous queue.
        let timer = Task.detached {
            try await ContinuousClock().sleep(until: until, tolerance: .zero)
            wait.signal()
        }
        wait.wait()
        timer.cancel()
        return !stopping
    }

    /// Why this start mustn't log in, or nil if it may. Logging in sends a Duo push, so
    /// like Cisco's client only a connect you asked for does it. An automatic one can't
    /// work anyway: while on-demand is starting the VPN, iOS holds other apps'
    /// connections, so Duo's approval would wait for the VPN that's waiting for it.
    private static func loginRefusal(manual: Bool) -> String? {
        // Turning the VPN on in iOS Settings looks the same as an automatic start (no
        // options), so it only rejoins too.
        manual ? nil : "The VPN session has ended. Tap Connect in ConnectAnytime to log in again."
    }

    /// Whether this stop is someone turning the VPN off, as opposed to iOS stopping it
    /// for now. Another VPN taking over (superceded) keeps the session, so it can be
    /// rejoined once that one is done.
    private static func endsSession(_ reason: NEProviderStopReason) -> Bool {
        switch reason {
        case .userInitiated, .userLogout, .userSwitch, .configurationDisabled, .configurationRemoved,
             .providerDisabled, .authenticationCanceled:
            true
        default:
            false
        }
    }

    private static func describe(_ reason: NEProviderStopReason) -> String {
        switch reason {
        case .none: "no reason"
        case .userInitiated: "turned off"
        case .providerFailed: "the VPN extension failed"
        case .noNetworkAvailable: "no network"
        case .unrecoverableNetworkChange: "network change"
        case .providerDisabled: "VPN extension disabled"
        case .authenticationCanceled: "login cancelled"
        case .configurationFailed: "configuration failed"
        case .idleTimeout: "idle"
        case .configurationDisabled: "VPN configuration disabled"
        case .configurationRemoved: "VPN configuration removed"
        case .superceded: "another VPN took over"
        case .userLogout: "user logged out"
        case .userSwitch: "user switched"
        case .connectionFailed: "connection failed"
        case .sleep: "sleep"
        case .appUpdate: "app update"
        case .internalError: "iOS internal error"
        @unknown default: "reason \(reason.rawValue)"
        }
    }

    private static func describe(_ type: NWInterface.InterfaceType?) -> String {
        switch type {
        case .wifi: "Wi-Fi"
        case .cellular: "cellular"
        case .wiredEthernet: "Ethernet"
        default: "other"
        }
    }

    /// Frees the OpenConnect session, leaving the tunnel up.
    private func freeSession() {
        sessionLock.withLock {
            if let s = session { ocb_free(s) }
            session = nil
        }
    }

    private func finishSession() {
        pathMonitor?.cancel()
        pathMonitor = nil
        lastNetwork = nil
        watchdog?.cancel()
        watchdog = nil
        outage = nil
        givingUp = false
        pendingReconnect?.cancel()
        pendingReconnect = nil
        pendingRejoin?.cancel()
        pendingRejoin = nil
        endReason = nil
        installedKey = nil
        wanted = nil
        applyingSettings = false
        tunFD = -1
        freeSession()
    }

    /// Runs the tunnel on `s` until it ends, then rejoins the session on a new one.
    private func run(_ s: OpaquePointer) {
        let fd = tunFD
        Thread {
            let result = ocb_run(s, fd, Self.reconnectTimeout) // blocks until cancelled or the connection ends
            self.queue.async { self.connectionEnded(s, result: result) }
        }.start()
    }

    /// OpenConnect's connection ended: it gave up retrying, the server refused or ended
    /// it, or we aborted it. Unless you're disconnecting, that doesn't end the VPN:
    /// rejoining the session settles whether the server still has it. If it does, the
    /// tunnel carries on, as Cisco's client does, with no Duo; if the server answers
    /// that it's over, only then does the VPN stop and wait for you to tap Connect.
    private func connectionEnded(_ s: OpaquePointer, result: Int32) {
        guard session == s else { return }
        let reason = endReason
        endReason = nil
        // However it ended: its last reconnect may have reached the server, which then
        // holds a newer key than the saved one, or sent one and heard nothing back. Each
        // was saved as it happened (see saveSession), so this only matters if that save
        // failed. (If the server ended the session, the rejoin below is refused and
        // clears it.)
        saveSession(s)
        freeSession()
        if stopping { return finishSession() }
        if givingUp { return giveUp() }
        log("The connection ended (\(reason ?? String(cString: strerror(-result)))); rejoining the session")
        scheduleRejoin()
    }

    /// Rejoin right away the first time; back off while it keeps failing or dropping.
    private func scheduleRejoin() {
        pendingRejoin?.cancel()
        if let lastRejoin, ContinuousClock.now - lastRejoin > .seconds(120) { rejoinTries = 0 }
        let delay = rejoinTries == 0 ? 0 : min(5 * pow(2, Double(rejoinTries - 1)), 60)
        rejoinTries += 1
        if delay > 0 { log("Trying to rejoin again in \(Int(delay)) s") }
        let work = DispatchWorkItem { [weak self] in self?.rejoin() }
        pendingRejoin = work
        queue.asyncAfter(deadline: .now() + delay, execute: work)
    }

    /// Rejoins the session on a new OpenConnect session, on the same tunnel, which
    /// stays up meanwhile ("Reconnecting…"; traffic waits rather than bypassing the
    /// VPN). Keeps trying, straight away after a network change, until it's back, the
    /// server says the session has ended, or you disconnect.
    private func rejoin() {
        pendingRejoin = nil
        guard !stopping, tunFD >= 0 else { return finishSession() }
        guard session == nil else { return }
        reconnecting()
        lastRejoin = .now
        guard let saved = savedSession() else {
            // Can't read it before the first unlock after a restart; it may still be valid.
            if KeychainItem.isLocked(SavedSessionItem.account) { return scheduleRejoin() }
            return end("The VPN session has ended. Tap Connect in ConnectAnytime to log in again.")
        }
        var err = [CChar](repeating: 0, count: 512)
        let (s, result) = resume(saved, err: &err)
        // The server may have taken the candidate rather than the cookie. (A Disconnect
        // meanwhile can't have its logout undone: see saveSession.)
        if let s { saveSession(s) }
        if stopping { return finishSession() }
        guard let s else {
            if result == OCB_SESSION_ENDED {
                sessionStore.clear()
                return end("The server has ended your VPN session. Tap Connect to log in again.")
            }
            return scheduleRejoin()
        }
        log("Rejoined the session")
        var cfg = ocb_config()
        let config = ocb_get_config(s, &cfg) == 0
            ? cfg.key.map { (key: String(cString: $0), settings: Self.networkSettings(cfg, server: server)) } : nil
        ocb_config_free(&cfg)
        reconnected(config, rejoined: true) // as after OpenConnect's own reconnects: apply any new settings
        run(s)
    }

    /// Stops the VPN. Call with no OpenConnect session running.
    private func end(_ message: String) {
        finishSession()
        RunMarker.clear()
        VPNQuickControl.reloadControl()
        cancelTunnelWithError(failure(message))
        VPNQuickControl.reloadControl()
    }

    /// On a network change, reconnect right away with the existing session
    /// instead of waiting for the old connection to time out. Like Cisco's
    /// client, this doesn't log in again, so there's no Duo push.
    private func watchNetwork() {
        guard tunFD >= 0, pathMonitor == nil else { return }
        let monitor = NWPathMonitor(prohibitedInterfaceTypes: [.other, .loopback]) // skip our own tunnel
        monitor.pathUpdateHandler = { [weak self] path in
            guard let self, self.tunFD >= 0 else { return }
            // The first interface is the one in use. Its name alone misses Wi-Fi → Wi-Fi
            // (both en0); the gateway differs.
            let network = path.status != .satisfied ? "offline"
                : ([path.availableInterfaces.first?.name ?? ""] + path.gateways.map { "\($0)" }.sorted()).joined(separator: ",")
            defer { self.lastNetwork = network }
            guard let last = self.lastNetwork else {
                // The first path may arrive after OpenConnect has already started retrying.
                self.outage?.networkChanged(online: network != "offline")
                return
            }
            guard last != network else { return }
            self.log(network == "offline" ? "Network lost" : "Network changed (\(Self.describe(path.availableInterfaces.first?.type)))")
            self.reconnecting()
            self.pendingReconnect?.cancel()
            self.outage?.networkChanged(online: network != "offline")
            guard network != "offline" else { return }
            // Path updates come in bursts (interface, then gateways); reconnect once,
            // after they settle. Each reconnect is a new tunnel on the server, so extra
            // ones only add churn.
            let work = DispatchWorkItem { [weak self] in
                guard let self, self.tunFD >= 0, !self.stopping, !self.givingUp else { return }
                if let rejoin = self.pendingRejoin {
                    rejoin.cancel()
                    self.rejoinTries = 0
                    self.log("Rejoining the session on the new network")
                    self.rejoin()
                } else if self.session != nil {
                    self.log("Reconnecting with the existing session")
                    self.kickReconnect()
                }
            }
            self.pendingReconnect = work
            self.queue.asyncAfter(deadline: .now() + 2, execute: work)
        }
        pathMonitor = monitor
        monitor.start(queue: queue)

        let timer = DispatchSource.makeTimerSource(queue: queue)
        timer.schedule(deadline: .now() + 10, repeating: 10)
        timer.setEventHandler { [weak self] in self?.checkReconnect() }
        timer.resume()
        watchdog = timer
    }

    /// `attempt`: OpenConnect is starting a connection attempt, so the watchdog
    /// shouldn't abort it for another minute.
    private func reconnecting(attempt: Bool = false) {
        reasserting = true
        reconnectEpoch += 1
        if outage == nil { outage = ReconnectWindow(online: lastNetwork != "offline") }
        if attempt { outage?.lastAttempt = .now }
    }

    /// OpenConnect is back up. The server may have assigned new tunnel settings,
    /// typically a new address because it hadn't yet noticed the old connection drop.
    /// The session is still valid, so apply them instead of ending it. Reconnecting
    /// is over once the tunnel has the newest settings.
    /// `rejoined`: it's back on a new OpenConnect session, which rejoin has just saved.
    private func reconnected(_ config: (key: String, settings: NEPacketTunnelNetworkSettings)?,
                             rejoined: Bool = false) {
        guard let s = session else { return }
        // First of all, and every time: the reconnect gave the server a new key for the
        // session, so the saved one no longer rejoins it, and iOS can end the extension
        // at any moment. (OpenConnect's thread saved it as the server answered; this is
        // the same save again, in case that one failed.)
        if !rejoined { saveSession(s) }
        outage?.lastAttempt = .now // it's up: don't let the watchdog drop it while settings apply
        if let config {
            wanted = WantedSettings(key: config.key, settings: config.settings, epoch: reconnectEpoch)
        } else if !applyingSettings {
            return finishReconnect(epoch: reconnectEpoch) // couldn't read settings; keep the current ones
        } else if let w = wanted {
            wanted = WantedSettings(key: w.key, settings: w.settings, epoch: reconnectEpoch)
        }
        if !applyingSettings { applyWantedSettings() }
    }

    private func applyWantedSettings() {
        guard session != nil, let want = wanted else { return }
        guard want.key != installedKey else {
            wanted = nil
            return finishReconnect(epoch: want.epoch)
        }
        log("Applying new tunnel settings from the server")
        applyingSettings = true
        setTunnelNetworkSettings(want.settings) { error in
            self.queue.async {
                self.applyingSettings = false
                if error == nil { self.installedKey = want.key }
                guard let s = self.session else { return } // between connections: the rejoin applies its own
                if let newer = self.wanted, newer.epoch != want.epoch || newer.key != want.key {
                    return self.applyWantedSettings() // the server sent newer settings meanwhile
                }
                self.wanted = nil
                guard want.epoch == self.reconnectEpoch else { return } // a newer reconnect will apply its own
                if let error {
                    // Try again on a new connection, keeping the session.
                    self.endReason = "couldn't apply new VPN settings: \(error.localizedDescription)"
                    ocb_detach(s)
                } else {
                    self.finishReconnect(epoch: want.epoch)
                }
            }
        }
    }

    /// Clears "Reconnecting…" unless another reconnect has started since.
    private func finishReconnect(epoch: Int) {
        guard epoch == reconnectEpoch else { return }
        if outage != nil { log("Back up") }
        reasserting = false
        outage = nil
    }

    /// Drop the current connection and reconnect now with the existing session.
    private func kickReconnect() {
        guard let s = session else { return }
        outage?.lastAttempt = .now
        reconnectEpoch += 1
        ocb_reconnect(s)
    }

    /// Every 10 s. OpenConnect's retry timeout only counts its sleeps, and a connect or
    /// TLS handshake can hang with no timeout. While reconnecting, retry a minute after
    /// the latest attempt started (not sooner: that would abort it). Not while offline:
    /// the network coming back starts an attempt.
    private func checkReconnect() {
        guard let outage, !givingUp, !stopping else { return }
        switch outage.action() {
        case .wait: return
        case .retry: kickReconnect()
        case .stop:
            log("Couldn't reach the VPN server in \(ReconnectWindow.limitMinutes) minutes; stopping")
            givingUp = true
            // Ends the connection without logging out; connectionEnded then stops.
            guard let s = session else { return giveUp() }
            ocb_detach(s)
        }
    }

    /// Stops the VPN, keeping the session: if the server still has it once it can be
    /// reached, Stay Connected or the next Connect rejoins it without Duo.
    private func giveUp() {
        end("Couldn't reach the VPN server for \(ReconnectWindow.limitMinutes) minutes. Tap Connect to try again.")
    }

    /// The saved session (see SavedSession), in the Keychain.
    private let sessionStore = SessionStore(
        read: { KeychainItem.read(SavedSessionItem.account) },
        write: { KeychainItem.save($0, as: SavedSessionItem.account) },
        delete: {
            KeychainItem.delete(SavedSessionItem.account)
            SessionClock.clear() // the login time goes with its session
        })

    /// Whether the tunnel is up, kept across launches of the extension, so the next start
    /// can tell when the last run ended without stopping (see startTunnel).
    private enum RunMarker {
        private static let account = "running"
        static var isSet: Bool { KeychainItem.read(account) != nil }
        static func set() { KeychainItem.save("1", as: account) }
        static func clear() { KeychainItem.delete(account) }
    }

    private func failure(_ message: String) -> NSError {
        log("Failed: \(message)")
        ActivityLog.flush() // iOS may end this process right after
        return NSError(domain: "ConnectAnytime", code: 1, userInfo: [NSLocalizedDescriptionKey: message])
    }

    /// OpenConnect's INFO-level messages and our own; never contains typed input.
    private func log(_ message: String) {
        logger.log("\(message, privacy: .public)")
        // Not the retry countdowns, which would push out what led up to them.
        if !message.hasPrefix("sleep ") { ActivityLog.add(message) }
    }

    private static func networkSettings(_ cfg: ocb_config, server: String) -> NEPacketTunnelNetworkSettings {
        func str(_ p: UnsafeMutablePointer<CChar>?) -> String? { p.map { String(cString: $0) } }
        func lines(_ p: UnsafeMutablePointer<CChar>?) -> [String] {
            (str(p) ?? "").split(separator: "\n").map(String.init)
        }

        let settings = NEPacketTunnelNetworkSettings(tunnelRemoteAddress: str(cfg.gateway) ?? server)
        let includes = lines(cfg.split_includes)
        let tunnelAll = includes.isEmpty

        let v4 = NEIPv4Settings(addresses: [str(cfg.addr) ?? "0.0.0.0"], subnetMasks: [str(cfg.netmask) ?? "255.255.255.255"])
        v4.includedRoutes = tunnelAll ? [.default()] : includes.compactMap(ipv4Route)
        v4.excludedRoutes = lines(cfg.split_excludes).compactMap(ipv4Route)
        settings.ipv4Settings = v4

        if let a6 = str(cfg.addr6), let slash = a6.firstIndex(of: "/"), let len = Int(a6[a6.index(after: slash)...]) {
            let v6 = NEIPv6Settings(addresses: [String(a6[..<slash])], networkPrefixLengths: [NSNumber(value: len)])
            v6.includedRoutes = tunnelAll ? [.default()] : []
            settings.ipv6Settings = v6
        } else if tunnelAll {
            // No IPv6 on the VPN. Route IPv6 into the tunnel anyway so it's dropped,
            // as Cisco does ("Drop All Traffic"), instead of leaking around the VPN.
            let v6 = NEIPv6Settings(addresses: ["fd00:ca::1"], networkPrefixLengths: [128])
            v6.includedRoutes = [.default()]
            settings.ipv6Settings = v6
        }

        let dns = [cfg.dns.0, cfg.dns.1, cfg.dns.2].compactMap(str)
        if !dns.isEmpty {
            let d = NEDNSSettings(servers: dns)
            if let domain = str(cfg.domain) { d.searchDomains = domain.split(separator: " ").map(String.init) }
            let splitDNS = lines(cfg.split_dns)
            d.matchDomains = tunnelAll ? [""] : (splitDNS.isEmpty ? d.searchDomains : splitDNS)
            settings.dnsSettings = d
        }
        if cfg.mtu > 0 { settings.mtu = NSNumber(value: cfg.mtu) }
        return settings
    }

    /// "10.0.0.0/255.0.0.0" or "10.0.0.0/8" → route. IPv6 entries are skipped.
    private static func ipv4Route(_ route: String) -> NEIPv4Route? {
        SplitRoute.ipv4(route).map { NEIPv4Route(destinationAddress: $0.address, subnetMask: $0.mask) }
    }
}
