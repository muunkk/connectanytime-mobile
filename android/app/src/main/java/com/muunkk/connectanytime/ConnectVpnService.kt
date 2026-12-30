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
    @Volatile private var stopping = false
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
    /** An automatic start whose VPN isn't up yet. Cleared under sessionLock. */
    @Volatile private var automatic = false
    /** That start is over its first tries and now waits in the rejoin loop (on the queue). */
    private var waiting = false
    /** Keystore failures in a row while [waiting]. */
    private var unreadable = 0
    /** What ends an automatic start from outside, until its VPN is up (on the main thread). */
    private var startWatch: StartWatch? = null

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
            } else if (manual) queue.execute { if (waiting && !stopping) connectInstead() }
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
        stopping = false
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
        automatic = !manual
        if (automatic) startWatch = StartWatch(this, store, ::holdsVpn) {
            synchronized(sessionLock) { if (automatic && !manualRequested) requestStop(false) }
        }.also { it.start() }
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
            var saved = sessionAtStart()
            var refused = false
            if (saved != null) {
                for (attempt in 1..4) {
                    refreshNetwork()
                    val result = resume(checkNotNull(saved))
                    if (result == 0) break
                    checkNotStopping()
                    if (result == NativeBridge.SESSION_ENDED) { store.clearSession(); saved = null; refused = true; break }
                    if (manual || manualRequested) break
                    if (attempt == 4) return waitForServer()
                    pause(attempt * 5_000L)
                }
            }
            if (session == 0L) {
                val mayLogin = StartRule.mayLogin(manual || manualRequested, store.disconnected)
                // An automatic start (after an update, a restart, Always-on) whose session was
                // refused: say so, as a rejoin does, rather than leave the VPN quietly off.
                if (StartRule.noticeEnded(refused, mayLogin)) Notices.ended(this)
                check(mayLogin) { StartRule.REFUSAL }
                val password = store.password() ?: error(getString(R.string.save_account))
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
                    pause(attempt * 3_000L)
                }
                saved = null
            }
            // Save before checking an OS stop: a completed login can still be
            // rejoined next time. A user's Disconnect wins under sessionLock.
            if (automatic && saved != null) saveRejoined(saved) else saveSession(saved, login = saved == null)
            settle()
            applyConfig(native.config(session)?.let(TunnelConfig::from) ?: error(getString(R.string.no_settings)))
            started()
            watchNetwork()
            run()
        } catch (e: Exception) {
            finish(if (stopping) null else safeMessage(e))
        }
    }

    /** The first connection of a run is up. */
    private fun started() {
        checkNotStopping()
        synchronized(sessionLock) { if (!stopping) { store.runStamp = runStamp(); store.running = true } }
        log(getString(R.string.connected))
        Notices.clear(this)
        state("Connected", true)
        // Re-deliver an internal (automatic) start only to update Android's
        // sticky return value; it cannot start a second login.
        startService(Intent(this, ConnectVpnService::class.java).setAction(ARM))
    }
    /** The server took the session: from here on it's a running VPN, and what only ends a start
     *  no longer applies. */
    private fun settle() {
        synchronized(sessionLock) { checkNotStopping(); automatic = false }
        closeStartWatch()
    }
    private fun closeStartWatch() { main.post { if (!automatic) { startWatch?.close(); startWatch = null } } }
    /** The saved session. The Keystore can be busy for a moment, say right after a restart, and
     *  an automatic start has nobody to try again: ask a few more times, then fail as ever. */
    private fun sessionAtStart(): SavedSession? {
        for (wait in KEYSTORE_WAITS) {
            if (!automatic || manualRequested) break
            try { return savedSession() } catch (e: Exception) { if (!fromKeystore(e)) throw e }
            log(getString(R.string.session_unreadable, wait / 1000))
            val end = SystemClock.uptimeMillis() + wait
            while (!manualRequested && SystemClock.uptimeMillis() < end) pause(500)
        }
        return savedSession()
    }
    /** An automatic start has nobody to tap Connect again. After its first tries, carry on as a
     *  dropped VPN does: the same waits, network watch and 30-minute limit, never a login. */
    private fun waitForServer() {
        waiting = true
        // With no network the watch reports nothing, so its first report is the return.
        if (underlying == null) networkBaseline.changed("offline")
        backoff.next(SystemClock.uptimeMillis()) // the try without a wait: one has just failed
        watchNetwork()
        scheduleRejoin()
    }
    /** Whether the VPN is still this app's. Android refuses to protect a socket once another app
     *  has it or consent is gone, and tells a service without an interface neither. */
    private fun holdsVpn() = try { java.net.DatagramSocket().use(::protect) } catch (_: java.io.IOException) { true }
    /** Connect tapped during that wait: what it does when the VPN is off, which may log in. */
    private fun connectInstead() {
        waiting = false; unreadable = 0
        synchronized(sessionLock) { automatic = false }
        closeStartWatch()
        pendingRejoin?.cancel(false); debounce?.cancel(false); watchdog?.cancel(false)
        watch?.close(); watch = null
        networkBaseline = NetworkBaseline(); online = false; down = false; downOnline = 0
        backoff.reset()
        start(true)
    }
    /** Saves the session an automatic start rejoined. A busy Keystore mustn't cost the
     *  connection: the session is saved again at the next reconnect and when the run ends. */
    private fun saveRejoined(saved: SavedSession) = try { saveSession(saved) } catch (e: Exception) {
        if (!fromKeystore(e)) throw e
        log(getString(R.string.save_session_failed, safeMessage(e)))
    }

    /** Keystore failures Store.recover kept the data through; ProviderException is
     *  Android Keystore's unchecked one, so it isn't a GeneralSecurityException. */
    private fun fromKeystore(e: Exception) = e is java.security.GeneralSecurityException || e is java.security.ProviderException
    private fun safeMessage(e: Exception): String =
        if (fromKeystore(e)) getString(R.string.credentials_error) else e.message ?: getString(R.string.start_error)
    private fun savedSession(): SavedSession? {
        val s = store.session()
        unreadable = 0
        if (s == null) return null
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
        val end = SystemClock.uptimeMillis() + ms
        while (!stopping && SystemClock.uptimeMillis() < end) Thread.sleep(minOf(100, end - SystemClock.uptimeMillis()).coerceAtLeast(1))
        checkNotStopping()
    }
    private fun resume(saved: SavedSession): Int {
        var (result, error) = resumeWith(saved.native())
        if (result == NativeBridge.SESSION_ENDED && saved.candidate.isNotEmpty()) {
            // A reconnect sent the server a newer key and never heard back: it may hold
            // that one. One more CONNECT, no password and no Duo.
            log(getString(R.string.rejoin_candidate))
            resumeWith(saved.candidateNative()).let { result = it.first; error = it.second }
        }
        if (result != 0) log(getString(R.string.rejoin_error, error))
        return result
    }
    /** One CONNECT with a saved cookie; on failure, the native error and no session. */
    private fun resumeWith(values: Array<String>): Pair<Int, String> {
        val s = newSession("")
        val token = generation
        val timer = deadlines.scheduleWithFixedDelay({
            synchronized(sessionLock) { if (session == s && generation == token) native.command(s, NativeBridge.DETACH) }
        }, 30, 1, TimeUnit.SECONDS)
        val result = try { native.resume(s, values) } finally { timer.cancel(false) }
        if (result == 0) return result to ""
        val error = native.error(s)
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
            if (waiting && !holdsVpn()) return finish(getString(R.string.need_consent))
            val saved = savedSession() ?: return sessionEnded()
            val result = resume(checkNotNull(saved))
            if (stopping) return finish(null)
            if (result == NativeBridge.SESSION_ENDED) return sessionEnded()
            if (result != 0) return scheduleRejoin()
            if (waiting) { saveRejoined(saved); settle() } else saveSession(saved)
            val cfg = native.config(session)?.let(TunnelConfig::from) ?: error(getString(R.string.no_settings))
            applyConfig(cfg)
            if (waiting) { started(); waiting = false; down = false } else connected()
            run()
        } catch (e: Exception) {
            freeSession()
            if (stopping) finish(null)
            // While waiting, what ends a start still does. A Keystore failure only if it keeps failing.
            else if (waiting && (!fromKeystore(e) || ++unreadable > KEYSTORE_WAITS.size)) finish(safeMessage(e))
            else { log(getString(R.string.rejoin_failed, safeMessage(e))); scheduleRejoin() }
        }
    }
    private fun sessionEnded() {
        store.clearSession()
        if (waiting && manualRequested) return connectInstead()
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
        state(if (waiting) WAITING else "Reconnecting…")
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
    private fun refreshNetwork() {
        underlying = physicalNetwork(getSystemService(ConnectivityManager::class.java))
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
            stopping = true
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
        stopping = true
        pendingRejoin?.cancel(false); debounce?.cancel(false); watchdog?.cancel(false)
        watch?.close(); watch = null
        synchronized(sessionLock) {
            automatic = false
            if (session != 0L) {
                native.command(session, if (logout) NativeBridge.CANCEL else NativeBridge.DETACH)
                freeSession()
            }
            if (logout) store.clearSession()
            store.running = false
        }
        runCatching { tetherProxy?.close() }; tetherProxy = null
        closeStartWatch()
        waiting = false; unreadable = 0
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
        /** The status of an automatic start that's waiting for the server. No VPN interface exists
         *  yet, so it isn't "Reconnecting…", which says that traffic waits in the VPN. */
        const val WAITING = "Connecting… waiting for the server"
        private val KEYSTORE_WAITS = longArrayOf(2_000, 8_000, 20_000)
    }
}
