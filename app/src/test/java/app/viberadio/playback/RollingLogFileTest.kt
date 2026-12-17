package app.viberadio.playback

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Test

class RollingLogFileTest {
    private val day = 24L * 60 * 60 * 1000

    private fun file() = Files.createTempDirectory("rolling").toFile().resolve("log.tsv")

    @Test
    fun `lines older than the age limit go when the file is opened and appended to`() {
        val f = file()
        f.writeText("100\told\n${400 * day}\tmid\n")
        val now = 500 * day
        val log = RollingLogFile(f, maxLines = 100, maxAgeMs = 183 * day, clock = { now })
        log.append(listOf("$now\tnew"))
        assertEquals(listOf("${400 * day}\tmid", "$now\tnew"), log.readLines())
    }

    @Test
    fun `the age cut follows the clock over time`() {
        val f = file()
        var now = 10 * day
        val log = RollingLogFile(f, maxLines = 100, maxAgeMs = 183 * day, clock = { now })
        log.append(listOf("${10 * day}\ta"))
        now = 400 * day
        // Only trimmed on the next trim: the first one after opening.
        val reopened = RollingLogFile(f, maxLines = 100, maxAgeMs = 183 * day, clock = { now })
        reopened.append(listOf("${400 * day}\tb"))
        assertEquals(listOf("${400 * day}\tb"), reopened.readLines())
    }

    @Test
    fun `lines without a time are kept until the line cap drops them`() {
        val f = file()
        val log = RollingLogFile(f, maxLines = 2, maxAgeMs = day, clock = { 0 })
        log.append(listOf("x\tone", "x\ttwo", "x\tthree"))
        assertEquals(listOf("x\ttwo", "x\tthree"), log.readLines())
    }
}
