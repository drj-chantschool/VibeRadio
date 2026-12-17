package app.viberadio.diagnostics

import app.viberadio.channels.Channel
import app.viberadio.features.FeatureBlock
import app.viberadio.feedback.FeedbackEvent
import app.viberadio.feedback.PlayRecord
import app.viberadio.feedback.Thumb
import app.viberadio.learning.FeatureVector
import app.viberadio.learning.FeatureLayout
import app.viberadio.learning.FeatureVectors
import app.viberadio.library.FolderExclusions
import app.viberadio.library.Track
import app.viberadio.playback.ChannelAiring
import app.viberadio.playback.PodcastEvent
import app.viberadio.playback.PodcastGapSettings
import app.viberadio.playback.audio.AudioSettings
import app.viberadio.playback.audio.SeparationSettings
import app.viberadio.playback.audio.ToneBands
import app.viberadio.playback.flac.FlacStreamInfo
import app.viberadio.playback.audio.TrackLevel
import app.viberadio.podcasts.PodcastLibrary
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.log10

/** One named channel as the export records it: stable ID, default name, current name. */
data class ChannelNameRow(val id: String, val defaultName: String, val name: String)

/** Everything an export reads, gathered by [DiagnosticsExporter]. */
data class DiagnosticsSnapshot(
    val appVersion: String,
    val exportedAtMs: Long,
    /** The device's UTC offset at export, in minutes; names the bundle and shows local times. */
    val utcOffsetMinutes: Int,
    val audio: AudioSettings,
    /** Settings → Audio → Separation EQ: the chosen module and every module's parameters. */
    val separation: SeparationSettings = SeparationSettings.DEFAULT,
    /** Settings → Podcasts: the gap rule between episodes on song channels. */
    val podcastGap: PodcastGapSettings = PodcastGapSettings.DEFAULT,
    val resumeOnBluetooth: Boolean,
    /** Podcast download and feed-refresh settings, as [SettingsFlattener] keys and values. */
    val podcastSettings: Map<String, String> = emptyMap(),
    /** Settings → Audio → Library folders: what's left out. */
    val libraryFolders: FolderExclusions = FolderExclusions.NONE,
    /** Settings → Podcasts → Podcast folder: the folder played as a show, not songs; null for none. */
    val podcastFolder: String? = null,
    val channelNames: List<ChannelNameRow>,
    val lastChannelId: String?,
    /** False when the library couldn't be scanned (no permission), so [channels] is empty. */
    val libraryScanned: Boolean,
    /** The channels as placed right now, The Shuffle included. */
    val channels: List<Channel>,
    /** Track URI → content hash, for the tracks whose hash is already known. */
    val trackHashes: Map<String, String>,
    /** Track URI → STREAMINFO, for FLAC files (bit depth and sample rate; library.csv). */
    val flacFormats: Map<String, FlacStreamInfo> = emptyMap(),
    val feedback: List<FeedbackEvent>,
    val playHistory: Map<String, PlayRecord>,
    val listeningClockMs: Long,
    val airings: List<ChannelAiring>,
    /** Leveling results, keyed `song:<hash>` or the episode's media ID. */
    val levels: Map<String, TrackLevel>,
    /** Its playback state file (played, resume points, history), copied as-is; null if there is none yet. */
    val podcastStateJson: String? = null,
    /** The podcast library as loaded, for the readable podcast tables. */
    val podcasts: PodcastLibrary = PodcastLibrary(),
    /** IDs of the episodes on the device. */
    val downloadedEpisodes: Set<String> = emptySet(),
    /** The podcast scheduling log ([PodcastEvent]), oldest first. */
    val podcastEvents: List<PodcastEvent> = emptyList(),
    /** Settings changes ([SettingsChange]), oldest first. */
    val settingsChanges: List<SettingsChange> = emptyList(),
    /** Audio feature blocks in use, each with its stored values by content hash. */
    val audioFeatures: Map<FeatureBlock, Map<String, FloatArray>> = emptyMap(),
    /** The app's crash log ([CrashLog]) as stored; null if it hasn't crashed since keeping one. */
    val crashLog: String? = null,
    /** Why the app's processes ended, as Android keeps it (API 30+), newest first. */
    val exitReasons: List<ExitRecord> = emptyList(),
)

/** One file in a bundle. */
data class BundleFile(val name: String, val mimeType: String, val text: String)

/**
 * Turns a [DiagnosticsSnapshot] into the files of one export bundle (Features doc, Diagnostics).
 * Text only (CSV, JSON, Markdown), so the bundle reads without tools. Pure.
 */
object DiagnosticsBundle {

    /** The bundle's folder name: local date and time of the export, sorting oldest first. */
    fun folderName(exportedAtMs: Long, utcOffsetMinutes: Int): String =
        FOLDER_FORMAT.format(Instant.ofEpochMilli(exportedAtMs).atOffset(offset(utcOffsetMinutes)))

    fun build(s: DiagnosticsSnapshot): List<BundleFile> {
        val library = s.channels.flatMap { it.tracks }.distinctBy { it.uri }
        val features = FeatureVectors.from(s.feedback)
        val files = mutableListOf(
            BundleFile("README.md", MIME_MD, README),
            BundleFile("summary.json", MIME_JSON, summary(s, library, features.size)),
            BundleFile("settings.json", MIME_JSON, settings(s)),
            BundleFile("feedback.csv", MIME_CSV, feedback(s.feedback)),
            BundleFile("play_history.csv", MIME_CSV, playHistory(s.playHistory)),
            BundleFile("channel_airings.csv", MIME_CSV, airings(s.airings)),
            BundleFile("features.csv", MIME_CSV, features(features)),
            BundleFile("channels.csv", MIME_CSV, channels(s.channels, s.trackHashes)),
            BundleFile("library.csv", MIME_CSV, library(library, s.trackHashes, s.flacFormats)),
            BundleFile("levels.csv", MIME_CSV, levels(s.levels, s.audio.targetLufs)),
            BundleFile("podcast_shows.csv", MIME_CSV, podcastShows(s.podcasts, s.downloadedEpisodes)),
            BundleFile("podcast_queues.csv", MIME_CSV, podcastQueues(s.podcasts, s.downloadedEpisodes)),
            BundleFile("podcast_events.csv", MIME_CSV, podcastEvents(s.podcastEvents, s.podcasts, s.utcOffsetMinutes)),
            BundleFile("settings_changes.csv", MIME_CSV, settingsChanges(s.settingsChanges, s.podcasts, s.utcOffsetMinutes)),
            BundleFile("exit_reasons.csv", MIME_CSV, exitReasons(s.exitReasons, s.utcOffsetMinutes)),
        )
        s.crashLog?.let { files += BundleFile("crashes.txt", MIME_TEXT, it) }
        s.podcastStateJson?.let { files += BundleFile("podcast_state.json", MIME_JSON, it) }
        // Large embeddings stay on the phone: Phase 2 recomputes them from the files on a PC.
        s.audioFeatures.filterKeys { it.size <= MAX_EXPORTED_DIMS }.forEach { (block, values) ->
            files += BundleFile("audio_features_${block.id}.csv", MIME_CSV, audioFeatures(block, values))
        }
        return files
    }

    private fun summary(s: DiagnosticsSnapshot, library: List<Track>, songsWithFeedback: Int): String {
        val times = s.feedback.map { it.atMs }
        return Json.encode(
            linkedMapOf(
                "app_version" to s.appVersion,
                "exported_at" to local(s.exportedAtMs, s.utcOffsetMinutes),
                "exported_at_ms" to s.exportedAtMs,
                "utc_offset_minutes" to s.utcOffsetMinutes,
                "feature_layout_version" to FeatureLayout.VERSION,
                "library_scanned" to s.libraryScanned,
                "last_channel" to s.lastChannelId,
                "listening_clock_ms" to s.listeningClockMs,
                "counts" to linkedMapOf(
                    "feedback_events" to s.feedback.size,
                    "songs_with_feedback" to songsWithFeedback,
                    "thumbs_up" to s.feedback.count { it.thumb == Thumb.UP },
                    "thumbs_down" to s.feedback.count { it.thumb == Thumb.DOWN },
                    "play_history" to s.playHistory.size,
                    "library_songs" to library.size,
                    "library_songs_hashed" to library.count { it.uri in s.trackHashes },
                    "channel_airings" to s.airings.size,
                    "levels" to s.levels.size,
                    "podcast_shows" to s.podcasts.podcasts.size,
                    "podcast_episodes" to s.podcasts.episodes.size,
                    "podcast_episodes_played" to s.podcasts.played.size,
                    "podcast_episodes_downloaded" to s.downloadedEpisodes.size,
                    "podcast_events" to s.podcastEvents.size,
                    "settings_changes" to s.settingsChanges.size,
                    "crashes_logged" to CrashLog.entries(s.crashLog).size,
                    "exit_reasons" to s.exitReasons.size,
                ),
                "songs_per_channel" to s.channels.associate { it.id to it.tracks.size },
                "audio_feature_blocks" to s.audioFeatures.entries.map { (block, values) ->
                    linkedMapOf(
                        "id" to block.id,
                        "version" to block.version,
                        "dims" to block.size,
                        "similarity_weight" to block.similarityWeight,
                        "songs" to values.size,
                        "exported" to (block.size <= MAX_EXPORTED_DIMS),
                    )
                },
                "feedback_range" to if (times.isEmpty()) {
                    null
                } else {
                    linkedMapOf("first" to iso(times.min()), "last" to iso(times.max()))
                },
            ),
        )
    }

    private fun settings(s: DiagnosticsSnapshot): String = Json.encode(
        linkedMapOf(
            "audio" to linkedMapOf(
                "target_lufs" to s.audio.targetLufs,
                "mixing_factor_db" to s.audio.mixingFactorDb,
                "ramp_ms" to s.audio.rampMs,
                "tone_bands_hz" to ToneBands.HZ.toList(),
                "music_tone_db" to s.audio.musicTone.bandsDb,
                "podcast_tone_db" to s.audio.podcastTone.bandsDb,
                "compressor" to linkedMapOf(
                    "enabled" to s.audio.compressor.enabled,
                    "threshold_db" to s.audio.compressor.thresholdDb,
                    "ratio" to s.audio.compressor.ratio,
                    "attack_ms" to s.audio.compressor.attackMs,
                    "release_ms" to s.audio.compressor.releaseMs,
                    "knee_db" to s.audio.compressor.kneeDb,
                    "makeup_db" to s.audio.compressor.makeupDb,
                ),
                "is_default" to (s.audio == AudioSettings.DEFAULT),
            ),
            "separation_eq" to linkedMapOf(
                "module" to s.separation.selected,
                "modules" to s.separation.modules.associate { module -> module.id to module.params.associate { it.key to module[it.key] } },
                "is_default" to (s.separation == SeparationSettings.DEFAULT),
            ),
            "podcast_gap" to linkedMapOf(
                "rule" to s.podcastGap.selected,
                "rules" to s.podcastGap.rules.associate { rule -> rule.id to rule.params.associate { it.key to rule[it.key] } },
                "is_default" to (s.podcastGap == PodcastGapSettings.DEFAULT),
            ),
            "bluetooth" to linkedMapOf("resume_on_connect" to s.resumeOnBluetooth),
            "podcast_settings" to s.podcastSettings,
            "library_folders" to linkedMapOf(
                "excluded" to s.libraryFolders.subtrees.sorted(),
                "excluded_files_only" to s.libraryFolders.filesOnly.sorted(),
                "podcast_folder" to s.podcastFolder,
            ),
            "channels" to s.channelNames.map {
                linkedMapOf("id" to it.id, "default_name" to it.defaultName, "name" to it.name)
            },
            "podcasts" to "see podcast_shows.csv, podcast_queues.csv and podcast_state.json",
        ),
    )

    private fun feedback(events: List<FeedbackEvent>) = Csv.table(
        listOf("track_hash", "thumb", "at_ms", "at_local", "utc_offset_minutes", "channel_id", "separation_eq"),
        events.map {
            listOf(it.trackHash, it.thumb.name, it.atMs, local(it.atMs, it.utcOffsetMinutes), it.utcOffsetMinutes, it.channelId, it.separationEq)
        },
    )

    private fun playHistory(history: Map<String, PlayRecord>) = Csv.table(
        listOf("track_hash", "last_played_ms", "last_played_utc", "listened_at_ms", "play_count"),
        history.entries.sortedBy { it.value.wallClockMs }.map { (hash, r) ->
            listOf(hash, r.wallClockMs, iso(r.wallClockMs), r.listeningMs, r.plays)
        },
    )

    private fun airings(airings: List<ChannelAiring>) = Csv.table(
        listOf("channel_id", "track_hash", "duration_ms", "started_at_ms", "started_at_utc"),
        airings.sortedBy { it.channelId }.map { listOf(it.channelId, it.trackHash, it.durationMs, it.startedAtMs, iso(it.startedAtMs)) },
    )

    private fun features(vectors: Map<String, FeatureVector>): String {
        val columns = FeatureLayout.channels.flatMap { listOf("${it}_up", "${it}_down") }
        return Csv.table(
            listOf("track_hash") + columns,
            vectors.entries.sortedBy { it.key }.map { (hash, v) -> listOf<Any?>(hash) + v.toFloatArray().toList() },
        )
    }

    private fun audioFeatures(block: FeatureBlock, values: Map<String, FloatArray>) = Csv.table(
        listOf("track_hash") + block.names,
        values.entries.sortedBy { it.key }.map { (hash, v) -> listOf<Any?>(hash) + v.toList() },
    )

    private fun channels(channels: List<Channel>, hashes: Map<String, String>) = Csv.table(
        listOf("channel_id", "track_hash", "track_id"),
        channels.flatMap { channel -> channel.tracks.map { listOf(channel.id, hashes[it.uri], it.id) } },
    )

    private fun library(tracks: List<Track>, hashes: Map<String, String>, flac: Map<String, FlacStreamInfo>) = Csv.table(
        listOf("track_id", "track_hash", "title", "artist", "album", "genre", "duration_ms", "kind", "size_bytes", "modified_sec", "folder", "file_name", "uri", "bits_per_sample", "sample_rate_hz"),
        tracks.sortedBy { it.id }.map {
            val format = flac[it.uri]
            listOf(it.id, hashes[it.uri], it.title, it.artist, it.album, it.genre, it.durationMs, it.kind.name, it.sizeBytes, it.modifiedSec, it.folder, it.fileName, it.uri, format?.bitsPerSample, format?.sampleRate)
        },
    )

    private fun levels(levels: Map<String, TrackLevel>, targetLufs: Float) = Csv.table(
        listOf("key", "loudness_lufs", "peak", "peak_dbfs", "gain_db_at_target"),
        levels.entries.sortedBy { it.key }.map { (key, l) ->
            listOf(key, l.loudnessLufs, l.peak, if (l.peak > 0f) 20f * log10(l.peak) else null, l.gainDb(targetLufs))
        },
    )

    private fun podcastShows(library: PodcastLibrary, downloaded: Set<String>) = Csv.table(
        listOf("feed_url", "title", "channels", "pause_music", "speed", "priority", "skip_intro_s", "sync_with_feed", "episodes", "unplayed", "off_feed", "downloaded", "last_refreshed_utc"),
        library.podcasts.map { show ->
            val episodes = library.episodes.filter { it.feedUrl == show.feedUrl }
            listOf(
                show.feedUrl,
                show.title,
                show.channels.sorted().joinToString(" "),
                show.pauseMusic,
                show.speed,
                show.priority,
                show.skipIntroSeconds,
                show.syncWithFeed,
                episodes.size,
                episodes.count { !library.isPlayed(it.id) },
                episodes.count { it.offFeed },
                episodes.count { it.id in downloaded },
                if (show.lastRefreshedMs > 0) iso(show.lastRefreshedMs) else null,
            )
        },
    )

    /** What each channel with a show on it plays next, as the app would queue it right now. */
    private fun podcastQueues(library: PodcastLibrary, downloaded: Set<String>) = Csv.table(
        listOf("channel_id", "position", "episode_id", "show", "title", "published_utc", "duration_ms", "resume_ms", "downloaded", "pause_music"),
        library.channelIds.sorted().flatMap { channelId ->
            library.queue(channelId).take(QUEUE_ROWS).mapIndexed { i, e ->
                listOf(
                    channelId,
                    i,
                    e.id,
                    library.podcast(e.feedUrl)?.title,
                    e.title,
                    if (e.publishedMs > 0) iso(e.publishedMs) else null,
                    e.durationMs,
                    library.positions[e.id],
                    e.id in downloaded,
                    library.pausesMusic(e.id),
                )
            }
        },
    )

    private fun podcastEvents(events: List<PodcastEvent>, library: PodcastLibrary, utcOffsetMinutes: Int) = Csv.table(
        listOf("at_ms", "at_local", "on_air_ms", "channel_id", "event", "episode_id", "show", "episode_title", "detail"),
        events.map { e ->
            val episode = e.episodeId?.let(library::episode)
            listOf(
                e.atMs,
                local(e.atMs, utcOffsetMinutes),
                e.onAirMs,
                e.channelId,
                e.kind,
                e.episodeId,
                episode?.let { library.podcast(it.feedUrl)?.title },
                episode?.title,
                e.detail,
            )
        },
    )

    private fun settingsChanges(changes: List<SettingsChange>, library: PodcastLibrary, utcOffsetMinutes: Int) = Csv.table(
        listOf(
            "at_ms", "at_local", "setting", "from", "to",
            "playing", "channel_id", "media_id", "title", "track_hash",
            "level_lufs", "peak", "gain_db", "target_lufs", "compressor_on",
            "overlay_episode_id", "overlay_show", "overlay_episode_title", "overlay_level_lufs", "overlay_gain_db",
            "mix_db", "separation_eq",
        ),
        changes.map { c ->
            val n = c.now
            val episode = n.overlayEpisodeId?.let(library::episode)
            listOf(
                c.atMs, local(c.atMs, utcOffsetMinutes), c.key, c.from, c.to,
                n.playing, n.channelId, n.mediaId, n.title, n.songHash,
                n.levelLufs, n.peak, n.gainDb, n.targetLufs, n.compressor,
                n.overlayEpisodeId, episode?.let { library.podcast(it.feedUrl)?.title }, episode?.title, n.overlayLufs, n.overlayGainDb,
                n.mixDb, n.separation,
            )
        },
    )

    private fun exitReasons(records: List<ExitRecord>, utcOffsetMinutes: Int) = Csv.table(
        listOf("at_ms", "at_local", "reason", "reason_code", "status", "importance", "pss_kb", "rss_kb", "description"),
        records.map {
            listOf(it.atMs, local(it.atMs, utcOffsetMinutes), ExitReasons.name(it.reason), it.reason, it.status, it.importance, it.pssKb, it.rssKb, it.description)
        },
    )

    private fun offset(minutes: Int): ZoneOffset = ZoneOffset.ofTotalSeconds(minutes.coerceIn(-18 * 60, 18 * 60) * 60)

    private fun local(ms: Long, utcOffsetMinutes: Int): String =
        DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(Instant.ofEpochMilli(ms).atOffset(offset(utcOffsetMinutes)))

    private fun iso(ms: Long): String = DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(ms))

    private val FOLDER_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd_HHmmss")

    /** Episodes listed per channel in podcast_queues.csv. */
    private const val QUEUE_ROWS = 10

    const val MIME_CSV = "text/csv"
    const val MIME_JSON = "application/json"
    const val MIME_MD = "text/markdown"
    const val MIME_TEXT = "text/plain"

    /** Audio feature blocks up to this size are exported; larger ones (embeddings) aren't. */
    const val MAX_EXPORTED_DIMS = 256

    private val README = """
        # VibeRadio diagnostics bundle

        One export, written by Settings → Debug. Songs are keyed on `track_hash` (SHA-256 of the
        file's bytes), channels on stable IDs (`breeze`, `buzz`, `zone`, `breath`, `hall`,
        `all-songs`, `podcasts`); display names are in settings.json. Empty cells are unknown.

        - summary.json: app version, export time, feature layout version, counts
        - settings.json: audio settings (both tone curves), the separation EQ module and every module's parameters, the podcast gap rule and its parameters, Bluetooth setting, folders left out of the library and the podcast folder, channel names
        - feedback.csv: every thumbs press, oldest first (the append-only log; source of truth for learning); `separation_eq` is the separation module in effect at the press, empty when no podcast played over the music
        - play_history.csv: per song, its last play (wall clock and listening-clock reading) and how many times it has started (plays before this count existed show as 1)
        - channel_airings.csv: what each song channel last aired (live-radio resume)
        - features.csv: per song, the feature vector rebuilt from feedback.csv (layout in summary.json)
        - channels.csv: current placement, one row per (channel, song)
        - library.csv: every song on a channel, with its file name (FLAC files also their bit depth and sample rate); track_hash is empty until the song has played once
        - levels.csv: measured loudness per song (`song:<hash>`) and downloaded episode, with the gain at the current target
        - audio_features_<id>.csv: per song, one audio feature block (`dsp`: built-in signal features; others: installed models, e.g. mood or genre probabilities). Blocks over 256 dimensions (embeddings) aren't exported; summary.json lists every block in use and how many songs have it
        - podcast_state.json: the podcast playback state as the app stores it (played, resume positions, when each episode was last on air in the last 24 hours)
        - podcast_shows.csv: per show, its channels, Pause music, speed, priority, skip intro (seconds), Keep in sync with the feed, and episode counts (all, unplayed, kept though gone from the feed, on the device)
        - podcast_queues.csv: per channel with a show on it, the next 10 episodes as the app would queue them now
        - crashes.txt: the app's own crash log, newest 10 kept: per uncaught exception, its local time, app version, thread and full stack trace. Absent if the app hasn't crashed since it started keeping one
        - exit_reasons.csv: why the app's processes ended, newest first, as Android keeps it (Android 11 and later; empty before): reason (`CRASH`, `CRASH_NATIVE`, `ANR`, `LOW_MEMORY`, `SIGNALED`, `USER_REQUESTED`, ...), exit status or signal, importance when it ended (100 foreground, 125 foreground service, 400 cached), memory (kB) and the platform's description. It also shows what crashes.txt can't: low-memory kills and native crashes
        - podcast_events.csv: the podcast scheduling log on song channels, oldest first (the last six months, at most 100,000 events): tunes, the wait after each tune or episode (`detail`, times relative to the event), each song boundary and whether an episode was due, episode starts (`mode=overlay` over the music or `solo` for a music podcast), ends and failures, and why a due episode didn't start. `on_air_ms` is the clock the schedule runs on; it restarts with the service (`service_start`). `at_local` uses the export's UTC offset
        - settings_changes.csv: every settings change, oldest first (the last six months, at most 100,000 rows; a slider drag is one row, logged once the value has stayed put for a second; the first run after an update has no history). `setting` is a dotted key (`audio.mixing_factor_db`, `audio.music_tone_db.1k`, `separation_eq.module`, `podcast_gap.rule`, `channel_name.<id>`, ...), `from` and `to` the old and new value. The rest says what was on air at that moment: `playing`, the channel, the item (`media_id`, `title`, `track_hash` for songs) and what leveling did to it (`level_lufs` and `peak` as measured, `gain_db` the fixed gain at the target in effect, empty if not measured yet, when 0 dB is applied; `compressor_on`, its figures being `audio.compressor.*` rows), the `overlay_*` columns for a podcast over the music, `mix_db` the mixing factor being applied to the music (0 with no podcast over it) and `separation_eq` the module in effect. Join on `track_hash` or line up `at_ms` with feedback.csv and podcast_events.csv
    """.trimIndent() + "\n"
}

/** CSV per RFC 4180: comma-separated, CRLF-free (LF), fields quoted when they need it. Null is an empty cell. */
internal object Csv {
    fun table(header: List<String>, rows: List<List<Any?>>): String = buildString {
        append(header.joinToString(",") { field(it) }).append('\n')
        rows.forEach { row -> append(row.joinToString(",") { field(it) }).append('\n') }
    }

    fun field(value: Any?): String {
        val text = when (value) {
            null -> ""
            is Float -> if (value.isFinite()) value.toString() else ""
            is Double -> if (value.isFinite()) value.toString() else ""
            else -> value.toString()
        }
        return if (text.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) {
            "\"" + text.replace("\"", "\"\"") + "\""
        } else {
            text
        }
    }
}

/** A small JSON writer for maps, lists, strings, numbers, booleans and null; pretty-printed. Non-finite numbers are null. */
internal object Json {
    fun encode(value: Any?): String = buildString { write(value, 0) }.plus("\n")

    private fun StringBuilder.write(value: Any?, depth: Int) {
        when (value) {
            null -> append("null")
            is String -> string(value)
            is Boolean -> append(value)
            is Float -> if (value.isFinite()) append(value) else append("null")
            is Double -> if (value.isFinite()) append(value) else append("null")
            is Number -> append(value)
            is Map<*, *> -> container('{', '}', value.entries.toList(), depth) { entry ->
                string(entry.key.toString())
                append(": ")
                write(entry.value, depth + 1)
            }
            is Iterable<*> -> container('[', ']', value.toList(), depth) { write(it, depth + 1) }
            else -> string(value.toString())
        }
    }

    private fun <T> StringBuilder.container(open: Char, close: Char, items: List<T>, depth: Int, item: StringBuilder.(T) -> Unit) {
        if (items.isEmpty()) {
            append(open).append(close)
            return
        }
        append(open).append('\n')
        items.forEachIndexed { i, it ->
            append("  ".repeat(depth + 1))
            item(it)
            if (i < items.lastIndex) append(',')
            append('\n')
        }
        append("  ".repeat(depth)).append(close)
    }

    private fun StringBuilder.string(s: String) {
        append('"')
        for (c in s) {
            when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c < ' ') append(String.format(Locale.ROOT, "\\u%04x", c.code)) else append(c)
            }
        }
        append('"')
    }
}
