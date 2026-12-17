package app.viberadio.playback

import java.io.File

/**
 * A tab-separated log file that keeps what the last [maxAgeMs] produced, and never more than
 * [maxLines] lines: the settings-change log looks for signals over months. A line's time is the first
 * tab-separated field, in wall-clock milliseconds; a line without one is kept until the line cap
 * drops it. The file is trimmed when it is first appended to after opening, once it holds twice
 * [maxLines], and every [TRIM_EVERY] appends, so a log of a few lines a minute is rewritten about
 * once a day. Pure JVM, so it's tested on the JVM.
 */
class RollingLogFile(
    private val file: File,
    private val maxLines: Int = DEFAULT_MAX_LINES,
    private val maxAgeMs: Long = SIX_MONTHS_MS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Lines in the file, once counted; -1 until the first append. */
    private var lines = -1
    private var appendsSinceTrim = 0

    @Synchronized
    fun readLines(): List<String> = if (file.exists()) file.readLines() else emptyList()

    @Synchronized
    fun append(newLines: List<String>) {
        if (newLines.isEmpty()) return
        file.parentFile?.mkdirs()
        val firstSinceOpen = lines < 0
        if (firstSinceOpen) lines = if (file.exists()) file.readLines().size else 0
        file.appendText(newLines.joinToString("") { it + "\n" })
        lines += newLines.size
        appendsSinceTrim += newLines.size
        if (firstSinceOpen || lines >= 2 * maxLines || appendsSinceTrim >= TRIM_EVERY) trim()
    }

    private fun trim() {
        appendsSinceTrim = 0
        val cutoff = if (maxAgeMs >= Long.MAX_VALUE / 2) Long.MIN_VALUE else clock() - maxAgeMs
        val all = file.readLines()
        val kept = all.filter { line ->
            val at = line.substringBefore('\t').toLongOrNull()
            at == null || at >= cutoff
        }.takeLast(maxLines)
        if (kept.size != all.size) file.writeText(kept.joinToString("") { "$it\n" })
        lines = kept.size
    }

    companion object {
        /** About six months. */
        const val SIX_MONTHS_MS = 183L * 24 * 60 * 60 * 1000

        /** A hard cap, so a runaway log can't fill the phone or the export. */
        const val DEFAULT_MAX_LINES = 100_000

        const val TRIM_EVERY = 1_000
    }
}
