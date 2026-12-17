package app.viberadio.diagnostics

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SettingsEventsTest {

    @Test
    fun `events round-trip, with tabs and newlines in text flattened`() {
        val event = SettingsEvent(
            1_000, SettingsEvent.KIND_CHANGED, "channel_names.custom.breeze", "", "Da\tn",
            now = NowPlaying(true, "breeze", "track:1", "So\tng\nx", "h", -20f, 0.5f, 2f, "e1", -18f, 0f, -10f, "graphic", -18f, true),
        )
        assertEquals(event.copy(to = "Da n", now = event.now.copy(title = "So ng x")), SettingsEvent.decode(SettingsEvent.encode(event)))
        val bare = SettingsEvent(1, SettingsEvent.KIND_OPENED)
        assertEquals(bare, SettingsEvent.decode(SettingsEvent.encode(bare)))
    }

    @Test
    fun `lines that aren't events are skipped`() {
        assertNull(SettingsEvent.decode("garbage"))
        assertNull(SettingsEvent.decode(SettingsEvent.encode(SettingsEvent(1, "opened")).substringBeforeLast('\t')))
        assertNull(SettingsEvent.decode(SettingsEvent.encode(SettingsEvent(1, "opened")).replaceFirst("1\topened", "x\topened")))
    }

    @Test
    fun `the store keeps what is under the age limit`() {
        val file = Files.createTempDirectory("settings-events").toFile().resolve("e.tsv")
        val day = 24L * 60 * 60 * 1000
        file.writeText(SettingsEvent.encode(SettingsEvent(1, "opened")) + "\n")
        val store = FileSettingsEventStore(file, maxAgeMs = 183 * day, clock = { 400 * day })
        store.append(SettingsEvent(400 * day, "changed"))
        assertEquals(listOf(400 * day), store.readAll().map { it.atMs })
    }
}
