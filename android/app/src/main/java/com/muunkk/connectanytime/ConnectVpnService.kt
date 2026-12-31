package com.muunkk.connectanytime

import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.Network
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.service.quicksettings.TileService
import android.content.ComponentName
import java.net.InetAddress
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

class ConnectVpnService : VpnService() {
    private val queue = Executors.newSingleThreadScheduledExecutor()
    // Deadline timers cannot use queue: it blocks waiting for Duo or TLS.
    private val deadlines = Executors.newSingleThreadScheduledExecutor()
    private val sessionLock = Any()
    private var session = 0L
    @Volatile private var generation = 0 // written under sessionLock; nextTun reads it on OpenConnect's thread
    private val stopSignal = RetryStopSignal(SystemClock::uptimeMillis)
    private val stopping get() = stopSignal.stopping
    @Volatile private var logout = false
    @Volatile private var manualRequested = false
    private var launched = false // on Android's main thread only
    private val native = NativeBridge()
    private val app get() = application as ConnectApp
    private val store get() = app.store
    private fun log(s: String) = app.log.add(s)
    /** The VPN interfaces: the one OpenConnect uses, and one it is switching to. */
    private val tuns = TunHandoff<ParcelFileDescriptor> { runCatching { it.close() } }
    /** Settings of the newest established interface. */
    private var installed: TunnelConfig? = null
    /** The server's latest settings, to log what a reconnect changed. */
    private var serverConfig: TunnelConfig? = null
    @Volatile private var tetherAddress: String? = null
    @Volatile private var tetherProxy: TetherProxy? = null
    internal fun tetherVpnInterface(): String? = tetherAddress?.let { address ->
        java.net.NetworkInterface.getByInetAddress(android.net.InetAddresses.parseNumericAddress(address))?.name
    }
    private var watch: NetworkWatch? = null
    /** The physical network the VPN runs over; its kind is shown on the sharing card and widget. */
    private var underlying: Network? = null
        set(value) { field = value; ConnectApp.mutableUplink.value = uplinkOf(getSystemService(ConnectivityManager::class.java), value) }
    private var networkBaseline = NetworkBaseline()
    private var online = false
    private var watchdog: ScheduledFuture<*>? = null
    private var debounce: ScheduledFuture<*>? = null
    private var pendingRejoin: ScheduledFuture<*>? = null
    private val backoff = RejoinBackoff()
    private var down = false
    private var downOnline = 0L
    private var lastCheck = SystemClock.uptimeMillis()
    private var lastElapsed = SystemClock.elapsedRealtime()
    private var lastAwake = SystemClock.uptimeMillis()
    @Volatile private var destroyed = false
    @Volatile private var finished = false
    /** Latest Connect waiting for cleanup; published on main before queueing it. */
    @Volatile private var pendingConnect: Long? = null
    private val commands = CommandGeneration()
    @Volatile private var latestStartId = 0
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private var lastKick = 0L
    private var givingUp = false
    private var server = ""
    private var user = ""
    private var foreground = false
    /** Why the service itself ended the current run, to log instead of OpenConnect's errno. */
    private var endedOnPurpose: String? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        if (intent?.action == ARM && !launched) { stopSelfResult(startId); return START_NOT_STICKY }
        val manual = intent?.action == CONNECT
        val commandToken = if (manual || intent?.action == DISCONNECT) commands.next() else null
        if (intent?.action == DISCONNECT) {
            // Durable intent first: a crash or concurrent successful login must not
            // resurrect a session after Disconnect.
            synchronized(sessionLock) { store.disconnected = true; store.clearSession() }
            requestStop(true)
            // Also when this run already finished: a Disconnect delivered after finish()'s
            // stop (which used an older start ID) would otherwise leave a started service.
            if (!launched || finished) { stopSelfResult(startId); return START_NOT_STICKY }
            return START_NOT_STICKY
        }
        if (manual) manualRequested = true
        if (launched) {
            // Connect right after Disconnect (or a failure) reaches this instance while it's
            // still winding down. Ignoring it would drop the tap; run it once this one has
            // finished. `queue` is serial, so this lands either before finish (which then
            // restarts) or after it.
            if (manual && (stopping || finished)) {
                pendingConnect = commandToken
                queue.execute {
                    val token = checkNotNull(commandToken)
                    if (commands.isCurrent(token) && finished) main.post { restart(token) }
                }
            }
            // A late ARM (or other non-Connect start) after this run finished would leave a
            // started, non-foreground service behind; stop for it instead.
            if (finished && pendingConnect == null) { stopSelfResult(startId); return START_NOT_STICKY }
            return if (store.stayConnected && store.hasSession && !stopping) START_STICKY else START_NOT_STICKY
        }
        // Android re-creating the service after its process was killed (sticky). That
        // only stands for Stay Connected; once you turn it off, the earlier sticky return
        // mustn't bring the VPN back. Always-on VPN starts carry an intent and go ahead.
        if (intent == null && !store.stayConnected) {
            log(getString(R.string.stay_off))
            stopSelfResult(latestStartId)
            return START_NOT_STICKY
        }
        stopSignal.reset()
        logout = false
        finished = false
        if (manual) store.disconnected = false
        val refusal = StartRule.refusal(manual, store.hasSession, store.disconnected)
        if (refusal != null) {
            RefusedStarts(this, store, app.log).note()
            ConnectApp.mutableState.value = VpnState(error = refusal)
            stopSelfResult(latestStartId)
            return START_NOT_STICKY
        }
        launched = true
        foreground = true
        val notification = Notices.ongoing(this, "Connecting…")
        if (Build.VERSION.SDK_INT >= 34) startForeground(Notices.ONGOING, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)
        else startForeground(Notices.ONGOING, notification)
        queue.execute { start(manual) }
        // Not sticky until a successful login saved a session. Android remembers
        // a later onStartCommand return; arm that with an internal action below.
        return if (store.stayConnected && store.hasSession) START_STICKY else START_NOT_STICKY
    }

    private fun state(status: String, connected: Boolean = false, error: String? = null) {
        if (tetherProxy == null && connected) tetherProxy = TetherProxy(this, app)
        tetherProxy?.state(connected && !stopping, status == "Reconnecting…" && !stopping)
        ConnectApp.mutableState.value = VpnState(status, status != "Not connected", connected, error)
        if (foreground) getSystemService(android.app.NotificationManager::class.java).notify(Notices.ONGOING, Notices.ongoing(this, status))
        TileService.requestListeningState(this, ComponentName(this, ConnectTileService::class.java))
    }
    private fun start(manual: Boolean) {
        try {
            RefusedStarts(this, store, app.log).end()
            log(BuildConfig.BUILD_DESCRIPTION)
            if (store.running) log(getString(when (RunStamp.cause(store.runStamp, runStamp())) {
                RunStamp.Cause.Reboot -> R.string.was_on_reboot
                RunStamp.Cause.Update -> R.string.was_on_update
                RunStamp.Cause.Unexpected -> R.string.unclean
            }))
            store.running = false
            server = store.server
            user = store.user
            require(user.isNotBlank()) { getString(R.string.enter_account) }
            log(getString(R.string.connecting_server, server, if (manual) "manual" else "auto"))
            state("Connecting… approve Duo on your phone")
            var saved = savedSession()
            var refused = false
            var unanswered = false
            if (saved != null) {
                for (attempt in 1..4) {
                    refreshNetwork()
                    val wait = attempt * 5_000L
                    // With no handle even pinned DNS returns EAI_AGAIN. Save this
                    // otherwise wasted attempt for a return during the wait. An early
                    // resume ends by the next scheduled attempt and never replaces it.
                    val retryAt = if (attempt <= 2 && underlying == null && !manual && !manualRequested) {
                        awaitStartupNetwork(wait) ?: continue
                    } else null
                    val result = resume(checkNotNull(saved), retryAt)
                    if (result == 0) break
                    checkNotStopping()
                    unanswered = result == NativeBridge.UNREACHABLE
                    if (result == NativeBridge.SESSION_ENDED) { store.clearSession(); saved = null; refused = true; break }
                    // Connect tapped during an early resume: still try the scheduled one
                    // before a password and Duo.
                    if (retryAt == null && (manual || manualRequested)) break
                    if (attempt == 4) error(getString(R.string.unreachable))
                    pause(retryAt?.let(stopSignal::remaining) ?: wait)
                }
            }
            if (session == 0L) {
                val mayLogin = StartRule.mayLogin(manual || manualRequested, store.disconnected)
                // An automatic start (after an update, a restart, Always-on) whose session was
                // refused: say so, as a rejoin does, rather than leave the VPN quietly off.
                if (StartRule.noticeEnded(refused, mayLogin)) Notices.ended(this)
                check(mayLogin) { StartRule.REFUSAL }
                val password = store.password() ?: error(getString(R.string.save_account))
                var rejoined = false
                for (attempt in 1..3) {
                    checkNotStopping()
                    refreshNetwork()
                    val s = newSession(password)
                    val token = generation
                    val start = SystemClock.uptimeMillis()
                    var timedOut = false
                    val timer = deadlines.scheduleWithFixedDelay({
                        synchronized(sessionLock) {
                            if (session == s && generation == token) {
                                val aborted = native.abortBeforePassword(s)
                                if (!aborted && SystemClock.uptimeMillis() - start >= 180_000) {
                                    timedOut = true
                                    native.command(s, NativeBridge.CANCEL)
                                }
                            }
                        }
                    }, 20, 1, TimeUnit.SECONDS)
                    val result = try { native.connect(s) } finally { timer.cancel(false) }
                    if (result == 0) break
                    val message = native.error(s)
                    freeSession()
                    checkNotStopping()
                    if (synchronized(sessionLock) { timedOut }) error(getString(R.string.login_timeout))
                    if (result != NativeBridge.UNREACHABLE || attempt == 3) error(message)
                    log(getString(R.string.try_again, message))
                    val wait = attempt * 3_000L
                    val offline = saved?.takeIf { underlying == null }
                    if (offline == null) {
                        // The network is up but the server can't be reached: keep trying the
                        // session until the next login is due, unless the server answered.
                        val retryAt = SystemClock.uptimeMillis() + wait
                        val again = saved?.takeIf { unanswered }?.let { rejoinBefore(it, retryAt) }
                        if (again == 0) { rejoined = true; break }
                        // It answered, so only a login is left. One that gets through replaces
                        // the stored session; otherwise the next start asks about it again.
                        if (again != NativeBridge.UNREACHABLE) unanswered = false
                        pause(stopSignal.remaining(retryAt))
                        continue
                    }
                    // With no network, nothing reached the server. Rejoin as soon as a
                    // validated one returns. A password and Duo keep the schedule: a link
                    // that comes and goes mustn't use one up.
                    val retryAt = awaitStartupNetwork(wait, connect = true) ?: continue
                    val early = resume(offline, retryAt)
                    if (early == 0) { rejoined = true; break }
                    checkNotStopping()
                    if (early == NativeBridge.SESSION_ENDED) { store.clearSession(); saved = null }
                    unanswered = early == NativeBridge.UNREACHABLE
                    pause(stopSignal.remaining(retryAt))
                }
                if (!rejoined) saved = null
            }
            // Save before checking an OS stop: a completed login can still be
            // rejoined next time. A user's Disconnect wins under sessionLock.
            saveSession(saved, login = saved == null)
            checkNotStopping()
            applyConfig(native.config(session)?.let(TunnelConfig::from) ?: error(getString(R.string.no_settings)))
            checkNotStopping()
            synchronized(sessionLock) { if (!stopping) { store.runStamp = runStamp(); store.running = true } }
            log(getString(R.string.connected))
            Notices.clear(this)
            state("Connected", true)
            // Re-deliver an internal (automatic) start only to update Android's
            // sticky return value; it cannot start a second login.
            startService(Intent(this, ConnectVpnService::class.java).setAction(ARM))
            watchNetwork()
            run()
        } catch (e: Exception) {
            finish(if (stopping) null else safeMessage(e))
        }
    }

    private fun safeMessage(e: Exception): String = when (e) {
        // Keystore failures Store.recover kept the data through; ProviderException is
        // Android Keystore's unchecked one, so it isn't a GeneralSecurityException.
        is java.security.GeneralSecurityException, is java.security.ProviderException -> getString(R.string.credentials_error)
        else -> e.message ?: getString(R.string.start_error)
    }
    private fun savedSession(): SavedSession? {
        val s = store.session() ?: return null
        if (s.server == server && s.user == user) return s
        store.clearSession()
        return null
    }
    /** [login]: a new session, saved with its login time. Rejoins and reconnects keep theirs. */
    private fun saveSession(previous: SavedSession?, login: Boolean = false) = synchronized(sessionLock) {
        if (logout || store.disconnected) { store.clearSession(); return@synchronized }
        val values = native.saved(session)
        check(values[0].isNotBlank() && values[1].isNotBlank()) { getString(R.string.no_session) }
        store.saveSession(SavedSession(server, user, values[0], values[1], previous?.dnsName ?: values[2], previous?.ip ?: values[3], values[4]),
            loginAt = if (login) System.currentTimeMillis() else null)
    }
    private fun newSession(password: String): Long = synchronized(sessionLock) {
        checkNotStopping()
        val token = ++generation
        val cb = object : NativeBridge.Callbacks {
            // C caps logs at 1023 bytes; replace any truncated UTF-8 tail.
            override fun onLog(line: ByteArray) = log(line.toString(Charsets.UTF_8))
            override fun onEvent(event: Int, config: Array<String>?) {
                val cfg = config?.let(TunnelConfig::from)
                queue.execute {
                    if (token != generation || stopping) return@execute
                    when (event) {
                        NativeBridge.RECONNECTED -> reconnected(cfg)
                        NativeBridge.TUN_SWITCHED -> switchedTun()
                        else -> {
                            reconnecting()
                            if (event == NativeBridge.ATTEMPT) lastKick = SystemClock.uptimeMillis()
                        }
                    }
                }
            }
            // OpenConnect's thread, between packets. Only the run of this session asks.
            override fun nextTun(): Int = if (token != generation) -1 else tuns.take()?.fd ?: -1
            override fun verify(chain: Array<ByteArray>, hostname: String) = PlatformTrust.verify(chain, hostname)
            override fun protectSocket(fd: Int) = protect(fd)
        }
        val bytes = password.toByteArray(Charsets.UTF_8)
        try {
            native.create(server.toByteArray(Charsets.UTF_8), user.toByteArray(Charsets.UTF_8), bytes, cb)
                .also { check(it != 0L) { getString(R.string.client_error) }; session = it }
        } finally { bytes.fill(0) }
    }
    private fun freeSession() = synchronized(sessionLock) {
        if (session != 0L) native.free(session)
        session = 0L
        generation++ // discard any callback queued by the connection just freed
    }
    private fun command(cmd: Int) = synchronized(sessionLock) { if (session != 0L) native.command(session, cmd) }
    private fun checkNotStopping() { check(!stopping) { getString(R.string.cancelled) } }
    private fun pause(ms: Long) {
        stopSignal.await(ms)
        checkNotStopping()
    }
    /** Waits [ms] for a validated network. Returns the original deadline for an early resume,
     *  or null once that has passed. [connect]: Connect was tapped and has a saved session to
     *  resume. Otherwise a Connect tapped during the wait keeps the schedule. */
    private fun awaitStartupNetwork(ms: Long, connect: Boolean = false): Long? {
        val cm = getSystemService(ConnectivityManager::class.java)
        fun validatedNetwork(): Network? = try {
            physicalNetwork(cm)?.takeIf { cm.getNetworkCapabilities(it)?.validatedPhysical() == true }
        } catch (_: RuntimeException) { null }
        // Stale or secondary network hints must not consume the only early attempt.
        val retryAt = stopSignal.awaitNetwork(ms, { validatedNetwork() != null }) { wake ->
            onStartupNetwork(cm, wake)
        }
        checkNotStopping()
        if (retryAt == null) return null
        // Unregistering can block through a handoff or loss of validation.
        // Recheck once, then fall back to the timer without rearming on flaps.
        val network = validatedNetwork()
        // In the last 100 ms a fast failure could put two resumes almost back
        // to back. Keep just the scheduled attempt at its original deadline.
        val remaining = stopSignal.remaining(retryAt)
        // An early resume that couldn't be stopped would hold up the scheduled one.
        if (network == null || (manualRequested && !connect) || remaining <= 100L || !native.lookupCanStop()) {
            pause(remaining)
            return null
        }
        refreshNetwork(network)
        return retryAt
    }

    /** Tries [saved] once a second until the login due at [retryAt], for as long as the server
     *  doesn't answer: rejoining needs no password or Duo. A try still going by then is
     *  detached, so the login starts exactly when it would have. One made later could reach the
     *  server where it otherwise wouldn't have, and send a Duo push nobody expects. */
    private fun rejoinBefore(saved: SavedSession, retryAt: Long): Int {
        var next = SystemClock.uptimeMillis() + 500
        // Under 0.4 s is too little to get through. And as in awaitStartupNetwork, not if
        // nothing could stop it.
        while (retryAt - next >= 400) {
            pause(stopSignal.remaining(next))
            refreshNetwork()
            if (!native.lookupCanStop()) break
            val result = resume(saved, retryAt)
            if (result != NativeBridge.UNREACHABLE) return result
            checkNotStopping()
            next = maxOf(next + 1_000, SystemClock.uptimeMillis())
        }
        return NativeBridge.UNREACHABLE
    }
    private fun resume(saved: SavedSession, deadline: Long? = null): Int {
        var (result, error) = resumeWith(saved.native(), deadline)
        if (result == NativeBridge.SESSION_ENDED && saved.candidate.isNotEmpty()) {
            // A reconnect sent the server a newer key and never heard back: it may hold
            // that one. One more CONNECT, no password and no Duo.
            log(getString(R.string.rejoin_candidate))
            resumeWith(saved.candidateNative(), deadline).let { result = it.first; error = it.second }
        }
        if (result != 0) log(getString(R.string.rejoin_error, error))
        return result
    }
    /** One CONNECT with a saved cookie; on failure, the native error and no session.
     *  Detached after 30 s, or at [deadline]: that keeps the server's session. */
    private fun resumeWith(values: Array<String>, deadline: Long?): Pair<Int, String> {
        val s = newSession("")
        val token = generation
        var returned = false
        var detached = false
        val timer = deadlines.scheduleWithFixedDelay({
            synchronized(sessionLock) {
                if (!returned && session == s && generation == token) { detached = true; native.command(s, NativeBridge.DETACH) }
            }
        }, deadline?.let(stopSignal::remaining) ?: 30_000L, 1_000L, TimeUnit.MILLISECONDS)
        var result = try { native.resume(s, values) } finally { timer.cancel(false) }
        val late = synchronized(sessionLock) { returned = true; detached }
        // Detached just as it succeeded: the connection would drop as soon as it ran.
        // The scheduled resume is due now, so leave it to that.
        // Nor is a stop at the deadline an answer from the server.
        if (late && deadline != null && result != NativeBridge.SESSION_ENDED) result = NativeBridge.UNREACHABLE
        if (result == 0) return result to ""
        val error = native.error(s).ifEmpty { "Timed out." }
        freeSession()
        return result to error
    }
    private fun run() {
        val s = session
        val fd = checkNotNull(tuns.current()).fd
        endedOnPurpose = null
        Thread({
            val result = native.run(s, fd)
            queue.execute {
                // Before the native state goes, however the run ended: the server may hold a
                // key newer than the saved one (a reconnect got its 200, then failed), and
                // errno can't tell a detach from a logout. saveSession clears the session
                // after logout or Disconnect; one the server ended gets a 401 on the next
                // rejoin, which clears it.
                if (s != 0L && session == s) {
                    try { saveSession(store.session()) } catch (e: Exception) { log(getString(R.string.save_session_failed, safeMessage(e))) }
                }
                freeSession()
                if (stopping) finish(null)
                else if (givingUp) finish(getString(R.string.long_unreachable))
                else {
                    // OpenConnect returns -errno; say what it means rather than a bare number.
                    // Not when the service ended it: a detach mid-reconnect reads as EINTR.
                    log(endedOnPurpose ?: getString(R.string.connection_ended, if (result < 0) android.system.Os.strerror(-result) else "closed by the server"))
                    endedOnPurpose = null
                    scheduleRejoin()
                }
            }
        }, "connectanytime.openconnect").start()
    }
    private fun scheduleRejoin(delay: Long? = null) {
        if (stopping) return finish(null)
        reconnecting()
        pendingRejoin?.cancel(false)
        val wait = delay ?: backoff.next(SystemClock.uptimeMillis())
        if (wait > 0) log(getString(R.string.rejoin_wait, wait / 1000))
        pendingRejoin = queue.schedule({ rejoin() }, wait, TimeUnit.MILLISECONDS)
    }
    private fun rejoin() {
        pendingRejoin = null
        try {
            checkNotStopping()
            val saved = savedSession() ?: return sessionEnded()
            val result = resume(checkNotNull(saved))
            if (stopping) return finish(null)
            if (result == NativeBridge.SESSION_ENDED) return sessionEnded()
            if (result != 0) return scheduleRejoin()
            saveSession(saved)
            val cfg = native.config(session)?.let(TunnelConfig::from) ?: error(getString(R.string.no_settings))
            applyConfig(cfg)
            connected()
            run()
        } catch (e: Exception) {
            freeSession()
            if (stopping) finish(null)
            else { log(getString(R.string.rejoin_failed, safeMessage(e))); scheduleRejoin() }
        }
    }
    private fun sessionEnded() {
        store.clearSession()
        Notices.ended(this)
        finish(StartRule.REFUSAL)
    }
    /** OpenConnect reconnected in-process with the existing session (on the queue). */
    private fun reconnected(cfg: TunnelConfig?) {
        lastKick = SystemClock.uptimeMillis()
        if (cfg != null) {
            val previous = serverConfig
            serverConfig = cfg
            val switch = cfg.needsNewInterface(installed)
            val changes = previous?.let(cfg::changes).orEmpty()
            if (changes.isNotEmpty()) log(getString(if (switch) R.string.settings_changed_switch else R.string.settings_changed_keep, changes.joinToString(", ")))
            // Keep the session and its connection: establish the new interface now, so
            // traffic moves to it rather than bypassing the VPN, and let OpenConnect switch
            // to it between packets. "Reconnecting…" until it has.
            if (switch) try {
                tuns.offer(establish(cfg))
                command(NativeBridge.SWITCH_TUN)
            } catch (e: Exception) {
                // Only if Android refused the interface. End this run (it saves the session
                // as it ends); rejoining builds a new interface.
                log(getString(R.string.switch_failed, safeMessage(e)))
                endedOnPurpose = getString(R.string.ended_for_interface)
                command(NativeBridge.DETACH)
                return
            }
        }
        // Also waits for an interface offered before a newer reconnect overtook it.
        if (!tuns.awaitPending()) connected()
        // This CONNECT gave the server a new STRAP key, now in the cookie too: save it, or
        // rejoining after a restart or update would present the old key and get a 401.
        // After the switch: the Keystore write mustn't hold it up.
        try { saveSession(store.session()) } catch (e: Exception) { log(getString(R.string.save_session_failed, safeMessage(e))) }
    }
    private fun switchedTun() {
        val up = tuns.switched()
        log(getString(R.string.switched_interface))
        // Not if a newer reconnect started meanwhile: it's still running.
        if (up) connected()
    }
    private fun connected() {
        if (stopping) return
        if (down) log(getString(R.string.back_up))
        down = false; downOnline = 0; lastCheck = SystemClock.uptimeMillis()
        state("Connected", true)
    }
    private fun reconnecting() {
        tuns.reconnecting() // a switch reported from now on doesn't mean the VPN is up
        if (!down) { down = true; downOnline = 0; lastCheck = SystemClock.uptimeMillis(); lastKick = lastCheck }
        state("Reconnecting…")
    }
    private fun watchNetwork() {
        val cm = getSystemService(ConnectivityManager::class.java)
        watch = NetworkWatch(cm) { n, id ->
            native.setNetwork(n?.networkHandle ?: 0)
            queue.execute {
                val changed = networkBaseline.changed(id)
                underlying = n
                setUnderlyingNetworks(n?.let { arrayOf(it) } ?: emptyArray())
                accountDown(SystemClock.uptimeMillis())
                online = n != null
                if (changed && !stopping) {
                    log(if (n == null) getString(R.string.network_lost) else getString(R.string.network_changed))
                    reconnecting()
                    debounce?.cancel(false)
                    if (n != null) debounce = queue.schedule({
                        if (!stopping) {
                            if (session == 0L) { backoff.reset(); scheduleRejoin(0) }
                            else { lastKick = SystemClock.uptimeMillis(); command(NativeBridge.RECONNECT) }
                        }
                    }, 2, TimeUnit.SECONDS)
                }
            }
        }.also { it.start() }
        watchdog = queue.scheduleWithFixedDelay({ checkReconnect() }, 10, 10, TimeUnit.SECONDS)
    }
    private fun accountDown(now: Long) {
        if (down && online) downOnline += now - lastCheck
        lastCheck = now
    }
    private fun checkReconnect() {
        val now = SystemClock.uptimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        val slept = (elapsed - lastElapsed) - (now - lastAwake)
        if (slept >= 60_000) log(getString(R.string.woke, slept / 60_000))
        lastAwake = now
        lastElapsed = elapsed
        accountDown(now)
        if (!down || !online || stopping || givingUp) return
        if (downOnline >= 1_800_000) {
            givingUp = true
            log(getString(R.string.stopping_unreachable))
            if (session == 0L) finish(getString(R.string.long_unreachable))
            else command(NativeBridge.DETACH)
        } else if (session != 0L && now - lastKick >= 60_000) {
            log(getString(R.string.slow_reconnect))
            lastKick = now
            command(NativeBridge.RECONNECT)
        }
    }
    /** This boot and this install, to tell a restart or update from a real crash. */
    private fun runStamp() = RunStamp.of(
        android.provider.Settings.Global.getInt(contentResolver, android.provider.Settings.Global.BOOT_COUNT, -1),
        packageManager.getPackageInfo(packageName, 0).lastUpdateTime)
    /** The network watch only starts once connected, so each startup attempt picks up
     *  the current physical network itself: one that came back (or went) during the
     *  retry waits would otherwise leave DNS on a stale handle. */
    private fun refreshNetwork(network: Network? = physicalNetwork(getSystemService(ConnectivityManager::class.java))) {
        underlying = network
        native.setNetwork(underlying?.networkHandle ?: 0)
    }
    @Suppress("DEPRECATION")
    private fun physicalNetwork(cm: ConnectivityManager): Network? {
        val active = cm.activeNetwork
        fun physical(n: Network) = cm.getNetworkCapabilities(n)?.let {
            it.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                it.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } == true
        return active?.takeIf(::physical) ?: cm.allNetworks.firstOrNull(::physical)
    }
    /** Before a run (none is using an interface): keep the current one if it can
     *  carry [cfg], otherwise establish a new one. */
    private fun applyConfig(cfg: TunnelConfig) {
        serverConfig = cfg
        val current = tuns.idle()
        if (current != null && !cfg.needsNewInterface(installed)) return
        tuns.install(establish(cfg))
    }
    private fun establish(cfg: TunnelConfig): ParcelFileDescriptor {
        val builder = Builder().setSession(getString(R.string.app_name)).setBlocking(false).setMetered(false)
        val addr = Prefix.parse("${cfg.address}/${cfg.mask}")
        builder.addAddress(cfg.address, addr.bits)
        val full = cfg.includes.isEmpty()
        val includes = if (full) listOf(Prefix.parse("0.0.0.0/0")) else cfg.includes.map(Prefix::parse)
        val excludes = cfg.excludes.map(Prefix::parse)
        val routes = if (Build.VERSION.SDK_INT >= 33) includes else Prefix.complement(includes, excludes)
        routes.forEach { builder.addRoute(InetAddress.getByName(it.text.substringBefore("/")), it.bits) }
        if (Build.VERSION.SDK_INT >= 33) excludes.forEach { builder.excludeRoute(IpPrefix(InetAddress.getByName(it.text.substringBefore("/")), it.bits)) }
        if (cfg.address6.isNotBlank()) {
            val parts = cfg.address6.split("/")
            require(parts.size == 2)
            builder.addAddress(InetAddress.getByName(parts[0]), parts[1].toInt())
            if (full) builder.addRoute("::", 0)
        } else if (full) {
            // Cisco's Drop All Traffic policy: consume IPv6 in the tunnel even
            // without a server IPv6 address, instead of leaking it outside.
            builder.addAddress("fd00:ca::1", 128).addRoute("::", 0)
        }
        cfg.dns.forEach { builder.addDnsServer(it) }
        cfg.domain.split(Regex("\\s+")).filter(String::isNotBlank).forEach { builder.addSearchDomain(it) }
        if (cfg.mtu > 0) builder.setMtu(cfg.mtu)
        // Set the physical network before establish, then keep it up to date.
        if (underlying == null) {
            underlying = physicalNetwork(getSystemService(ConnectivityManager::class.java))
        }
        builder.setUnderlyingNetworks(underlying?.let { arrayOf(it) } ?: emptyArray())
        // Never allowBypass. The caller closes the old fd only after this one is up.
        val replacement = builder.establish() ?: error(getString(R.string.need_consent))
        installed = cfg
        tetherAddress = cfg.address
        log(getString(R.string.applied_settings))
        return replacement
    }
    private fun requestStop(logOut: Boolean) {
        synchronized(sessionLock) {
            stopSignal.stop()
            logout = logout || logOut
            if (session != 0L) native.command(session, if (logout) NativeBridge.CANCEL else NativeBridge.DETACH)
            store.running = false
        }
        tetherProxy?.state(false, false)
        // When the queue is idle (between connections), no native run will
        // deliver connectionEnded. Cancel the scheduled rejoin and finish here.
        queue.execute { if (session == 0L) finish(null) }
    }
    private fun finish(error: String?) {
        if (finished) return
        finished = true
        stopSignal.stop()
        pendingRejoin?.cancel(false); debounce?.cancel(false); watchdog?.cancel(false)
        watch?.close(); watch = null
        synchronized(sessionLock) {
            if (session != 0L) {
                native.command(session, if (logout) NativeBridge.CANCEL else NativeBridge.DETACH)
                freeSession()
            }
            if (logout) store.clearSession()
            store.running = false
        }
        runCatching { tetherProxy?.close() }; tetherProxy = null
        tetherAddress = null
        tuns.closeAll()
        if (error != null) log(getString(R.string.failed, error)) else log(if (logout) getString(R.string.disconnected) else getString(R.string.stopped_session))
        app.log.flush()
        foreground = false
        state("Not connected", error = error)
        stopForeground(STOP_FOREGROUND_REMOVE)
        // Leave nothing from this run for a restart in the same instance.
        installed = null; serverConfig = null; networkBaseline = NetworkBaseline(); online = false; underlying = null
        down = false; downOnline = 0; givingUp = false; endedOnPurpose = null
        backoff.reset()
        main.post {
            val pending = pendingConnect
            if (pending != null && !destroyed && commands.isCurrent(pending)) restart(pending)
            else stopSelfResult(latestStartId)
        }
        if (destroyed) { deadlines.shutdown(); queue.shutdown() }
    }

    /** Runs a Connect that waited for the previous run to finish (main thread). */
    private fun restart(token: Long) {
        if (destroyed || !commands.isCurrent(token)) return
        pendingConnect = null
        launched = false
        manualRequested = false
        onStartCommand(Intent(this, ConnectVpnService::class.java).setAction(CONNECT), 0, latestStartId)
    }
    override fun onRevoke() { requestStop(false); super.onRevoke() }
    override fun onDestroy() {
        destroyed = true
        if (!queue.isShutdown) requestStop(false)
        // Don't free native state here: the blocking call must return first.
        if (!queue.isShutdown) queue.execute { if (session == 0L) { deadlines.shutdown(); queue.shutdown() } }
        super.onDestroy()
    }
    companion object {
        const val CONNECT = "com.muunkk.connectanytime.CONNECT"
        const val DISCONNECT = "com.muunkk.connectanytime.DISCONNECT"
        const val AUTOMATIC = "com.muunkk.connectanytime.AUTOMATIC"
        const val ARM = "com.muunkk.connectanytime.ARM"
    }
}
