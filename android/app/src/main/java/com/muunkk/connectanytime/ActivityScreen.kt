@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package com.muunkk.connectanytime

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

/** One activity line, split into the "MM-dd HH:mm:ss" stamp ActivityLog writes and its text. */
data class LogLine(val day: String?, val time: String?, val text: String)

private val stamp = Regex("""^(\d\d-\d\d) (\d\d:\d\d:\d\d) (.*)$""")

private val lineBreaks = charArrayOf('\n', '\r', '\u000B', '\u000C', '\u0085', '\u2028', '\u2029')

private fun String.twoDigitsAt(i: Int) = this[i] in '0'..'9' && this[i + 1] in '0'..'9'

// Leave Unicode digits and line endings (including a final newline) to the platform regex.
private fun String.hasSimpleStamp(): Boolean =
    length >= 15 && twoDigitsAt(0) && this[2] == '-' && twoDigitsAt(3) && this[5] == ' ' &&
        twoDigitsAt(6) && this[8] == ':' && twoDigitsAt(9) && this[11] == ':' && twoDigitsAt(12) && this[14] == ' ' &&
        lineBreaks.none { indexOf(it, 15) >= 0 }

/** Only the day is needed to group rows. Split the time and message when LazyColumn asks for them. */
private class ActivityRow(val raw: String, adjacentDay: String?) {
    private var parsed: LogLine? = null
    val day = if (raw.hasSimpleStamp()) {
        adjacentDay?.takeIf { raw.startsWith(it) } ?: raw.substring(0, 5)
    } else {
        // Unusual stamps need the original parser even to determine the day.
        val line = stamp.find(raw)?.destructured?.let { (day, time, text) -> LogLine(day, time, text) }
            ?: LogLine(null, null, raw)
        parsed = line
        line.day
    }

    @Synchronized
    fun line(): LogLine = parsed ?: LogLine(day, raw.substring(6, 14), raw.substring(15)).also { parsed = it }
}

internal class ActivityRows(lines: List<String>, previous: ActivityRows? = null) {
    // Match occurrences like ActivityKeys. Share the row even if neither snapshot
    // has displayed it yet, without retaining any previous snapshot.
    private val rows: Array<ActivityRow>

    init {
        val first = lines.firstOrNull()
        val offset = if (previous == null || first == null) -1 else previous.rows.indexOfFirst { it.raw === first }
        var adjacentDay: String? = null
        rows = Array(lines.size) { i ->
            val raw = lines[i]
            val old = if (previous != null && offset >= 0) previous.rows.getOrNull(offset + i) else null
            val row = if (old != null && old.raw === raw) old else ActivityRow(raw, adjacentDay)
            adjacentDay = row.day
            row
        }
    }

    // Newest first. Unstamped rows stay with the day above them.
    val groups: List<Pair<String?, List<LogLine>>> = buildList {
        var end = rows.size
        while (end > 0) {
            val newest = end - 1
            val day = rows[newest].day
            do {
                end--
            } while (end > 0 && (rows[end - 1].day ?: day) == day)
            add(day to Entries(newest, newest - end + 1))
        }
    }

    private inner class Entries(private val newest: Int, override val size: Int) : AbstractList<LogLine>() {
        override fun get(index: Int): LogLine {
            if (index !in indices) throw IndexOutOfBoundsException()
            return rows[newest - index].line()
        }
    }
}

@Composable
private fun dayLabel(day: String?): String {
    if (day == null) return ""
    val locale = LocalConfiguration.current.locales[0]
    val now = Calendar.getInstance()
    val yesterday = (now.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -1) }
    fun Calendar.key() = String.format(Locale.US, "%02d-%02d", get(Calendar.MONTH) + 1, get(Calendar.DAY_OF_MONTH))
    return when (day) {
        now.key() -> stringResource(R.string.today)
        yesterday.key() -> stringResource(R.string.yesterday)
        else -> runCatching {
            // The log stores no year; show month and day in the user's locale.
            val (month, date) = day.split("-").map(String::toInt)
            val c = Calendar.getInstance().apply { set(Calendar.MONTH, month - 1); set(Calendar.DAY_OF_MONTH, date) }
            val pattern = android.text.format.DateFormat.getBestDateTimePattern(locale, "MMMd")
            java.text.SimpleDateFormat(pattern, locale).format(c.time)
        }.getOrDefault(day)
    }
}

@Composable
fun ActivityScreen(log: ActivityLog, onBack: () -> Unit, onShare: (List<String>) -> Unit) {
    val lines by log.state.collectAsStateWithLifecycle()
    var confirmClear by rememberSaveable { mutableStateOf(false) }
    // Only publish a snapshot after composition succeeds. Older groups stay immutable.
    val previous = remember(log) { AtomicReference<ActivityRows>() }
    val rows = remember(log, lines) { ActivityRows(lines, previous.get()) }
    SideEffect { previous.set(rows) }
    val groups = rows.groups
    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Scaffold(modifier = Modifier.nestedScroll(scroll.nestedScrollConnection), topBar = {
        MediumFlexibleTopAppBar(
            title = { Text(stringResource(R.string.activity)) },
            subtitle = if (lines.isEmpty()) null else { { Text(pluralStringResource(R.plurals.activity_count, lines.size, lines.size)) } },
            navigationIcon = {
                IconButton(onClick = onBack, shapes = IconButtonDefaults.shapes()) {
                    Icon(painterResource(R.drawable.ic_back), contentDescription = stringResource(R.string.back))
                }
            },
            actions = {
                IconButton(enabled = lines.isNotEmpty(), onClick = { onShare(lines) }, shapes = IconButtonDefaults.shapes()) {
                    Icon(painterResource(R.drawable.ic_share), contentDescription = stringResource(R.string.share_activity))
                }
                IconButton(enabled = lines.isNotEmpty(), onClick = { confirmClear = true }, shapes = IconButtonDefaults.shapes()) {
                    Icon(painterResource(R.drawable.ic_delete), contentDescription = stringResource(R.string.clear_activity))
                }
            },
            scrollBehavior = scroll,
        )
    }) { padding ->
        if (lines.isEmpty()) {
            Empty(Modifier.fillMaxSize().padding(padding))
            return@Scaffold
        }
        // At large font sizes the time sits above its line instead of in a column.
        val stacked = LocalDensity.current.fontScale >= 1.5f
        val firstKey = rememberFirstActivityKey(log, lines)
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp)) {
            var next = firstKey + lines.size
            groups.forEachIndexed { g, (day, entries) ->
                val newest = next - 1
                next -= entries.size
                // Keep the first slot pinned to the live edge, even across midnight.
                if (day != null) item(key = if (g == 0) "top" else "day$newest") {
                    Text(dayLabel(day), style = MaterialTheme.typography.titleSmallEmphasized, color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = if (g == 0) 8.dp else 20.dp, bottom = 6.dp).semantics { heading() })
                }
                items(entries.size, key = { index ->
                    if (day == null && index == 0) "top" else newest - index
                }) { index -> Entry(entries[index], stacked) }
            }
        }
    }
    if (confirmClear) AlertDialog(onDismissRequest = { confirmClear = false },
        icon = { Icon(painterResource(R.drawable.ic_delete), contentDescription = null) },
        title = { Text(stringResource(R.string.clear_title)) }, text = { Text(stringResource(R.string.clear_help)) },
        confirmButton = { TextButton(onClick = { log.clear(); confirmClear = false }, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.clear)) } },
        dismissButton = { TextButton(onClick = { confirmClear = false }, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.cancel)) } })
}

@Composable
private fun Entry(line: LogLine, stacked: Boolean) {
    val mono = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
    val time = @Composable {
        line.time?.let { Text(it, style = mono, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
    // ActivityKeys starts a fresh range on recreation. Keep selection in memory
    // so the list does not save unreachable row keys on every restore.
    CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
        SelectionContainer {
            if (stacked) Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) { time(); Text(line.text, style = mono) }
            else Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                time(); Text(line.text, style = mono, modifier = Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun Empty(modifier: Modifier) {
    Box(modifier, contentAlignment = Alignment.Center) { Column(Modifier.verticalScroll(rememberScrollState()).padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(painterResource(R.drawable.ic_list), contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(48.dp))
        Spacer(Modifier.height(16.dp))
        Text(stringResource(R.string.no_activity), style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
        Spacer(Modifier.height(8.dp))
        Text(stringResource(R.string.no_activity_help), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
    } }
}
