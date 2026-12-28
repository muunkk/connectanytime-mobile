#!/bin/bash
# Host regression for the service queue. Requires kotlinc and java.
# Compile the actual retry and debounce paths with stand-ins for Android and JNI.
set -euo pipefail
cd "$(dirname "$0")/../app/src/main/java/com/muunkk/connectanytime"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
{
echo 'import java.util.concurrent.*'
sed -n '/^class RejoinBackoff {/,/^}/p' Logic.kt
cat <<'KT'
object SystemClock { fun uptimeMillis() = System.nanoTime() / 1_000_000 }
object NativeBridge { const val RECONNECT = 0; const val SESSION_ENDED = -2 }
object R { object string { const val rejoin_wait = 1; const val rejoin_failed = 2; const val no_settings = 3
    const val long_unreachable = 4; const val connection_ended = 5; const val save_session_failed = 6 } }
object android { object system { object Os { fun strerror(errno: Int) = "" } } }
object store { fun session() = 1 }
object TunnelConfig { fun from(value: Int) = value }
object native { fun config(session: Long): Int? = 1 }

class Probe(val scenario: String) {
    val queue = Executors.newSingleThreadScheduledExecutor()
    val backoff = RejoinBackoff()
    var pendingRejoin: ScheduledFuture<*>? = null
    var debounce: ScheduledFuture<*>? = null
    var stopping = false
    var generation = 0
    var givingUp = false
    var endedOnPurpose: String? = null
    var session = 0L
    var lastKick = 0L
    var attempts = 0
    var commands = 0
    var starts = 0

    fun command(cmd: Int) { check(cmd == NativeBridge.RECONNECT); commands++ }
    fun getString(id: Int, vararg args: Any?) = ""
    fun log(message: String) {}
    fun safeMessage(e: Exception) = e.toString()
    fun reconnecting() {}
    fun connected() {}
    fun checkNotStopping() = check(!stopping)
    fun savedSession(): Int? = 1
    fun saveSession(value: Int) {}
    fun sessionEnded() = finish(null)
    fun finish(error: String?) { stopping = true; debounce?.cancel(false); pendingRejoin?.cancel(false) }
    fun freeSession() { session = 0; generation++ }
    fun resume(saved: Int): Int {
        attempts++
        generation++
        if (attempts == 1) when (scenario) {
            "resume failure" -> return -1
            "expired" -> return NativeBridge.SESSION_ENDED
            "stop" -> stopping = true
            "during resume" -> queue.execute { change(2) }
        }
        session = 1
        return 0
    }
    fun applyConfig(cfg: Int) { if (scenario == "apply failure" && attempts == 1) error("apply") }
    fun run() {
        starts++
        if (starts == 1 && scenario == "later change") queue.schedule({ change(2) }, 1250, TimeUnit.MILLISECONDS)
        if (starts != 1 || scenario != "immediate drop") return
        val s = session
        val result = 0
KT
# Deliver an immediate native exit through the service's actual completion handler.
sed -n '/^    private fun run()/,/^    }$/ {
    /^            queue.execute {/,/^            }$/p
}' ConnectVpnService.kt
cat <<'KT'
    }

    fun change(n: Int?) {
KT
sed -n '/^    private fun watchNetwork()/,/^    }$/ {
    /debounce?.cancel(false)/, /}, 2, TimeUnit.SECONDS)/p
}' ConnectVpnService.kt
echo '    }'
sed -n '/^    private fun scheduleRejoin(/,/^    }$/p; /^    private fun rejoin()/,/^    }$/p' ConnectVpnService.kt
cat <<'KT'
    fun start() = queue.submit {
        if (scenario == "live") session = 1 else {
            backoff.next(SystemClock.uptimeMillis()) // consume the immediate retry
            scheduleRejoin()
        }
        if (scenario == "early") change(1) else queue.schedule({
            change(1)
            if (scenario == "burst") { change(null); change(2); change(3) }
        }, 4, TimeUnit.SECONDS)
    }
}

fun main() {
    // Expected saved-session attempts, successful starts and RECONNECT commands.
    val expected = mapOf(
        "success" to listOf(1, 1, 0), "burst" to listOf(1, 1, 0),
        "during resume" to listOf(1, 1, 1), "live" to listOf(0, 0, 1),
        "resume failure" to listOf(2, 1, 0), "apply failure" to listOf(2, 1, 0),
        "expired" to listOf(1, 0, 0), "stop" to listOf(1, 0, 0),
        "early" to listOf(1, 1, 0), "immediate drop" to listOf(2, 2, 0),
        "later change" to listOf(1, 1, 1),
    )
    val probes = expected.keys.map(::Probe)
    try {
        probes.map { it.start() }.forEach { it.get() }
        val early = probes.single { it.scenario == "early" }
        check(early.queue.schedule(Callable { early.starts }, 3, TimeUnit.SECONDS).get() == 1)
        val results = probes.map { p -> p.queue.schedule(Callable {
            listOf(p.attempts, p.starts, p.commands)
        }, 6, TimeUnit.SECONDS) }
        for ((p, result) in probes.zip(results)) {
            val actual = result.get()
            println("${p.scenario}: $actual")
            check(actual == expected[p.scenario])
        }
    } finally {
        probes.forEach { it.queue.shutdownNow() }
    }
}
KT
} > "$tmp/Probe.kt"
kotlinc -nowarn "$tmp/Probe.kt" -include-runtime -d "$tmp/probe.jar"
java -jar "$tmp/probe.jar"
