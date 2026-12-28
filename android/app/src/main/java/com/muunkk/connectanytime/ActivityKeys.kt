package com.muunkk.connectanytime

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

/** The nonempty window is oldest first. Publish its keys only after composition succeeds. */
@Composable
internal fun rememberFirstActivityKey(log: ActivityLog, lines: List<String>): Long {
    val previous = remember(log) { AtomicReference<ActivityKeys>() }
    val keys = remember(log, lines) { ActivityKeys(lines, previous.get()) }
    SideEffect { previous.set(keys) }
    return keys.first
}

internal class ActivityKeys(private val lines: List<String>, previous: ActivityKeys? = null) {
    // Start a fresh range on recreation so saved row state cannot follow an unrelated line.
    val first: Long = if (previous == null) Random.nextLong() else {
        // ActivityLog keeps surviving String instances when it evicts from the front.
        // Equal text (even the same timestamp) need not be the same occurrence.
        val oldest = lines.first()
        val offset = previous.lines.indexOfFirst { it === oldest }
        previous.first + if (offset < 0) previous.lines.size else offset
    }
}
