package app.viberadio.diagnostics

import app.viberadio.dial.ChannelNames
import app.viberadio.playback.audio.AudioSettings
import app.viberadio.playback.audio.AudioStream
import app.viberadio.playback.audio.CompressorSettings
import app.viberadio.playback.audio.SeparationSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ValueDiffTest {

    @Test
    fun `equal values have no changes`() {
        assertTrue(ValueDiff.changes("audio", AudioSettings.DEFAULT, AudioSettings.DEFAULT).isEmpty())
    }

    @Test
    fun `a top-level field is named`() {
        val changes = ValueDiff.changes("audio", AudioSettings.DEFAULT, AudioSettings.DEFAULT.copy(mixingFactorDb = -12f))
        assertEquals(listOf(Triple("audio.mixingFactorDb", "-10.0", "-12.0")), changes)
    }

    @Test
    fun `nested objects and list items are named by path`() {
        val after = AudioSettings.DEFAULT.copy(compressor = CompressorSettings(enabled = true))
            .let { it.withTone(AudioStream.MUSIC, it.musicTone.with(5, 3f)) }
        assertEquals(
            listOf(
                Triple("audio.musicTone.bandsDb[5]", "0.0", "3.0"),
                Triple("audio.compressor.enabled", "false", "true"),
            ).sortedBy { it.first },
            ValueDiff.changes("audio", AudioSettings.DEFAULT, after).sortedBy { it.first },
        )
    }

    @Test
    fun `a selected module and its parameter read as fields`() {
        val changes = ValueDiff.changes("sep", SeparationSettings.DEFAULT, SeparationSettings.DEFAULT.select("graphic"))
        assertEquals(listOf("sep.selected"), changes.map { it.first })
        assertEquals("graphic", changes.single().third)
    }

    @Test
    fun `a map entry added reads as from empty`() {
        val names = ChannelNames(mapOf("breeze" to "The Breeze"))
        val changes = ValueDiff.changes("names", names, names.renamed("breeze", "Dawn"))
        assertEquals(listOf(Triple("names.custom.breeze", "", "Dawn")), changes)
    }

    @Test
    fun `plain values and booleans work as holders`() {
        assertEquals(listOf(Triple("x", "3", "4")), ValueDiff.changes("x", 3, 4))
        assertEquals(listOf(Triple("x", "null", "5")), ValueDiff.changes("x", null, 5L))
        assertEquals(listOf(Triple("m.nightly", "false", "true")), ValueDiff.changes("m", mapOf("nightly" to false), mapOf("nightly" to true)))
    }

    @Test
    fun `text it can't read falls back to the whole value`() {
        val changes = ValueDiff.changes("x", "a, (b", "a, (c")
        assertEquals(listOf(Triple("x", "a, (b", "a, (c")), changes)
    }
}
