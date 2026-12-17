package app.viberadio.diagnostics

import app.viberadio.playback.RollingLogFile
import java.io.File

/**
 * What the player was doing, and what the loudness compensator (#1, #2) was doing to it, at the
 * moment the settings panel was opened or something in it changed. Lets that be lined up with the song or episode on air.
 */
data class NowPlaying(
    /** The session player was playing (not paused, stopped or not running). */
    val playing: Boolean = false,
    val channelId: String? = null,
    /** Media ID of the item in the session player (`track:<id>` or `episode:<id>`). */
    val mediaId: String? = null,
    val title: String? = null,
    /** Content hash of the song, when it's a song with a known hash. */
    val songHash: String? = null,
    /** Measured integrated loudness of the session player's item, if measured. */
    val levelLufs: Float? = null,
    /** Its sample peak, 1.0 = full scale. */
    val peak: Float? = null,
    /** The fixed gain leveling applies to it at the current target; null when not measured (0 dB is applied). */
    val gainDb: Float? = null,
    /** The episode on the overlay player, if any. */
    val overlayEpisodeId: String? = null,
    val overlayLufs: Float? = null,
    val overlayGainDb: Float? = null,
    /** The mixing factor being applied to the music (0 unless a podcast plays over it). */
    val mixDb: Float = 0f,
    /** The separation module in effect (only with a podcast over the music). */
    val separation: String? = null,
    /** The leveling target in effect, LUFS. */
    val targetLufs: Float? = null,
    /** The optional compressor was switched on (its figures are `audio.compressor.*` in the settings). */
    val compressor: Boolean = false,
)

/** What a [app.viberadio.playback.PlaybackService] player holds at an instant, before [NowPlaying] adds the leveling figures. */
data class PlayerSnapshot(
    val playing: Boolean,
    val mediaId: String?,
    val channelId: String?,
    val title: String?,
)

/**
 * The user used the settings panel: [KIND_OPENED] when it opened, [KIND_CHANGED] for each setting
 * that changed in it (a drag or a burst of edits counts once, as its first and last value).
 */
data class SettingsEvent(
    /** Wall clock. */
    val atMs: Long,
    val kind: String,
    /** For a change: the setting as a dotted path (`audio.compressor.enabled`), see [ValueDiff]; empty for an opening. */
    val setting: String = "",
    val from: String = "",
    val to: String = "",
    val now: NowPlaying = NowPlaying(),
) {
    companion object {
        const val KIND_OPENED = "opened"
        const val KIND_CHANGED = "changed"
        private const val COLUMNS = 20

        /** One tab-separated line, without the newline; tabs and newlines in text become spaces. */
        fun encode(e: SettingsEvent): String {
            val n = e.now
            return listOf(
                e.atMs.toString(), e.kind, e.setting, e.from, e.to,
                n.playing.toString(), n.channelId.orEmpty(), n.mediaId.orEmpty(), n.title.orEmpty(), n.songHash.orEmpty(),
                n.levelLufs.text(), n.peak.text(), n.gainDb.text(),
                n.overlayEpisodeId.orEmpty(), n.overlayLufs.text(), n.overlayGainDb.text(),
                n.mixDb.toString(), n.separation.orEmpty(), n.targetLufs.text(), n.compressor.toString(),
            ).joinToString("\t") { it.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ') }
        }

        /** The event on [line], or null if it isn't one. */
        fun decode(line: String): SettingsEvent? {
            val p = line.split('\t')
            if (p.size != COLUMNS) return null
            return SettingsEvent(
                atMs = p[0].toLongOrNull() ?: return null,
                kind = p[1].ifEmpty { return null },
                setting = p[2],
                from = p[3],
                to = p[4],
                now = NowPlaying(
                    playing = p[5] == "true",
                    channelId = p[6].ifEmpty { null },
                    mediaId = p[7].ifEmpty { null },
                    title = p[8].ifEmpty { null },
                    songHash = p[9].ifEmpty { null },
                    levelLufs = p[10].toFloatOrNull(),
                    peak = p[11].toFloatOrNull(),
                    gainDb = p[12].toFloatOrNull(),
                    overlayEpisodeId = p[13].ifEmpty { null },
                    overlayLufs = p[14].toFloatOrNull(),
                    overlayGainDb = p[15].toFloatOrNull(),
                    mixDb = p[16].toFloatOrNull() ?: 0f,
                    separation = p[17].ifEmpty { null },
                    targetLufs = p[18].toFloatOrNull(),
                    compressor = p[19] == "true",
                ),
            )
        }

        private fun Float?.text(): String = if (this != null && isFinite()) toString() else ""
    }
}

/**
 * The settings-event log on disk: one [SettingsEvent.encode] line per event, kept for about six
 * months (at most [maxLines]), see [RollingLogFile].
 */
class FileSettingsEventStore(
    file: File,
    maxLines: Int = RollingLogFile.DEFAULT_MAX_LINES,
    maxAgeMs: Long = RollingLogFile.SIX_MONTHS_MS,
    clock: () -> Long = System::currentTimeMillis,
) {
    private val log = RollingLogFile(file, maxLines, maxAgeMs, clock)

    fun readAll(): List<SettingsEvent> = log.readLines().mapNotNull(SettingsEvent::decode)

    fun append(event: SettingsEvent) = log.append(listOf(SettingsEvent.encode(event)))
}
