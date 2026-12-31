package com.muunkk.connectanytime

import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Saves on its own thread while the caller waits, but only for [waitMs]: OpenConnect's next
 *  request waits too, and Android's Keystore can be slow or stuck. A late save still
 *  finishes. Until it has, later calls don't wait at all, so being stuck costs one wait. */
internal class BoundedSave(private val waitMs: Long = 1_000) {
    // Keeps no thread while idle, so there's nothing to shut down.
    private val thread = ThreadPoolExecutor(0, 1, 10, TimeUnit.SECONDS, LinkedBlockingQueue())
    @Volatile private var last: Future<*>? = null

    /** Throws what [save] threw, or a TimeoutException. */
    fun run(save: () -> Unit) {
        val wait = if (last?.isDone == false) 0 else waitMs
        val task = thread.submit(save)
        last = task
        try { task.get(wait, TimeUnit.MILLISECONDS) } catch (e: ExecutionException) { throw e.cause ?: e }
    }
}
