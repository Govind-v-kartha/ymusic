package io.ymusic.ui.playhistory

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import kotlinx.coroutines.withContext
import kotlin.math.ln
import kotlin.math.max
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/**
 * Cooldown-based rotation for app-picked songs (radio, autoplay, shuffle). Songs the user played
 * recently stay out of automatic picks for a while; more plays = longer cooldown. Different
 * versions of the same song (official video, audio, lyric video) share one [songKey] and one
 * cooldown. A quick skip (<10 s) counts as a skip and lengthens the cooldown.
 *
 * User-chosen plays (search, tap, play-next, previous, repeat-one) are NEVER blocked but still
 * count toward cooldown.
 */
class RotationStore(
    private val driver: SqlDriver,
    private val retain: Int = MAX_ENTRIES,
) {
    private val io = playHistoryDispatcher()
    private var seeded = false

    /** Record a play (not a skip). Called by PlaybackCoordinator when watch time is credited. */
    suspend fun recordPlay(videoId: String, title: String?, artist: String?, watchMs: Long) {
        if (videoId.isEmpty()) return
        val key = songKey(title, artist)
        val lang = detectLanguage(title)
        withContext(io) {
            upsert(videoId, key, lang, playIncrement = 1, skipIncrement = 0, watchMs = watchMs)
        }
    }

    /** Record a skip (<10 s listened then moved on). */
    suspend fun recordSkip(videoId: String, title: String?, artist: String?) {
        if (videoId.isEmpty()) return
        val key = songKey(title, artist)
        val lang = detectLanguage(title)
        withContext(io) {
            upsert(videoId, key, lang, playIncrement = 0, skipIncrement = 1, watchMs = 0)
        }
    }

    /**
     * Filter [candidates] by cooldown. Returns items not in cooldown, ordered: same language first,
     * neutral second, different last. If ALL candidates are in cooldown, returns a single-element
     * list with the item whose song_key was heard longest ago — never an empty list when input is
     * non-empty.
     */
    suspend fun filterCandidates(
        candidates: List<CandidateVideo>,
        currentLanguage: String?,
    ): List<CandidateVideo> = withContext(io) {
        if (candidates.isEmpty()) return@withContext candidates
        seedIfNeeded()
        val now = now()
        val cooldowns = loadCooldowns()
        val passed = candidates.filter { candidate ->
            val key = songKey(candidate.title, candidate.artist)
            val info = cooldowns[key] ?: return@filter true
            now >= info.cooldownUntil
        }
        if (passed.isEmpty()) {
            val oldest = candidates.minByOrNull { candidate ->
                val key = songKey(candidate.title, candidate.artist)
                cooldowns[key]?.lastPlayedAt ?: 0L
            }!!
            return@withContext listOf(oldest)
        }
        passed.sortedWith(
            compareBy<CandidateVideo> { candidate ->
                val plays = cooldowns[songKey(candidate.title, candidate.artist)]?.totalPlays ?: 0L
                if (plays == 0L) 0 else 1
            }.thenBy { candidate ->
                cooldowns[songKey(candidate.title, candidate.artist)]?.totalPlays ?: 0L
            }.thenBy { candidate ->
                if (currentLanguage == null) {
                    0
                } else {
                    val lang = detectLanguage(candidate.title)
                    when {
                        lang == currentLanguage -> 0
                        lang == null || lang == LANG_NEUTRAL -> 1
                        else -> 2
                    }
                }
            },
        )
    }

    /** Seed rotation_log from existing yt_play_history + yt_video_metadata on first access. */
    private fun seedIfNeeded() {
        if (seeded) return
        val count = driver.executeQuery(
            null, "SELECT COUNT(*) FROM yt_rotation_log", { c -> c.next(); QueryResult.Value(c.getLong(0)!!) }, 0,
        ).value
        if (count > 0) {
            seeded = true
            return
        }
        val rows = driver.executeQuery(
            null,
            """
            SELECT h.video_id, m.title, m.artist, h.watch_time, h.tracked_at
            FROM yt_play_history h
            INNER JOIN yt_video_metadata m ON h.video_id = m.video_id
            ORDER BY h.tracked_at DESC
            LIMIT 500
            """.trimIndent(),
            { cursor ->
                val list = mutableListOf<SeedRow>()
                while (cursor.next().value) {
                    val videoId = cursor.getString(0) ?: continue
                    val title = cursor.getString(1) ?: continue
                    val artist = cursor.getString(2)
                    val watchTime = cursor.getLong(3) ?: 0L
                    val trackedAt = cursor.getLong(4) ?: 0L
                    list.add(SeedRow(videoId, title, artist, watchTime, trackedAt))
                }
                QueryResult.Value(list)
            },
            0,
        ).value
        for (row in rows) {
            val key = songKey(row.title, row.artist).take(MAX_KEY_LENGTH)
            val lang = detectLanguage(row.title)?.take(10)
            val plays = if (row.watchTime > 0L) 1L else 0L
            driver.execute(
                null,
                "INSERT OR IGNORE INTO yt_rotation_log(video_id, song_key, language, play_count, skip_count, last_played_at, total_watch_ms) VALUES (?, ?, ?, ?, 0, ?, ?)",
                6,
            ) {
                bindString(0, row.videoId)
                bindString(1, key)
                bindString(2, lang)
                bindLong(3, plays)
                bindLong(4, row.trackedAt)
                bindLong(5, row.watchTime)
            }
        }
        seeded = true
    }

    private fun loadCooldowns(): Map<String, CooldownInfo> {
        return driver.executeQuery(
            null,
            """
            SELECT song_key, SUM(play_count), SUM(skip_count), MAX(last_played_at), SUM(total_watch_ms)
            FROM yt_rotation_log
            GROUP BY song_key
            """.trimIndent(),
            { cursor ->
                val map = mutableMapOf<String, CooldownInfo>()
                while (cursor.next().value) {
                    val key = cursor.getString(0) ?: continue
                    val plays = cursor.getLong(1) ?: 0
                    val skips = cursor.getLong(2) ?: 0
                    val lastPlayed = cursor.getLong(3) ?: 0
                    val baseHours = if (skips > 0) SKIP_BASE_HOURS else PLAY_BASE_HOURS
                    val totalPlays = plays + skips
                    val cooldownMs = (baseHours * (1.0 + ln(max(1.0, totalPlays.toDouble()))) * 3_600_000).toLong()
                    map[key] = CooldownInfo(
                        lastPlayedAt = lastPlayed,
                        cooldownUntil = lastPlayed + cooldownMs,
                        totalPlays = totalPlays,
                    )
                }
                QueryResult.Value(map)
            },
            0,
        ).value
    }

    private fun upsert(videoId: String, key: String, lang: String?, playIncrement: Int, skipIncrement: Int, watchMs: Long) {
        seedIfNeeded()
        val ts = now()
        val truncatedKey = key.take(MAX_KEY_LENGTH)
        val truncatedLang = lang?.take(10)
        driver.execute(
            null,
            "INSERT OR IGNORE INTO yt_rotation_log(video_id, song_key, language, play_count, skip_count, last_played_at, total_watch_ms) VALUES (?, ?, ?, 0, 0, 0, 0)",
            3,
        ) {
            bindString(0, videoId)
            bindString(1, truncatedKey)
            bindString(2, truncatedLang)
        }
        driver.execute(
            null,
            """
            UPDATE yt_rotation_log SET
                song_key = ?,
                language = COALESCE(?, language),
                play_count = play_count + ?,
                skip_count = skip_count + ?,
                last_played_at = ?,
                total_watch_ms = total_watch_ms + ?
            WHERE video_id = ?
            """.trimIndent(),
            7,
        ) {
            bindString(0, truncatedKey)
            bindString(1, truncatedLang)
            bindLong(2, playIncrement.toLong())
            bindLong(3, skipIncrement.toLong())
            bindLong(4, ts)
            bindLong(5, watchMs)
            bindString(6, videoId)
        }
        cleanup()
    }

    private class SeedRow(
        val videoId: String,
        val title: String,
        val artist: String?,
        val watchTime: Long,
        val trackedAt: Long,
    )

    private fun cleanup() {
        driver.execute(
            null,
            """
            DELETE FROM yt_rotation_log
            WHERE video_id NOT IN (
                SELECT video_id FROM yt_rotation_log ORDER BY last_played_at DESC LIMIT ?
            )
            """.trimIndent(),
            1,
        ) { bindLong(0, retain.toLong()) }
    }

    @OptIn(ExperimentalTime::class)
    private fun now(): Long = Clock.System.now().toEpochMilliseconds()

    companion object {
        private const val MAX_ENTRIES = 500
        private const val MAX_KEY_LENGTH = 512
        private const val PLAY_BASE_HOURS = 24.0
        private const val SKIP_BASE_HOURS = 48.0
        internal const val LANG_NEUTRAL = "neutral"

        private val TITLE_SUFFIXES = listOf(
            "(official video)", "(official music video)", "(official audio)",
            "(audio)", "(lyric video)", "(lyrics)", "(official lyric video)",
            "(hd)", "(4k)", "(live)", "(visualizer)", "(visualiser)",
            "(music video)", "(video)", "(clip officiel)", "(offizielles video)",
            "[official video]", "[official music video]", "[official audio]",
            "[audio]", "[lyric video]", "[lyrics]", "[official lyric video]",
            "[hd]", "[4k]", "[live]", "[visualizer]", "[music video]", "[video]",
        )

        /** Normalize title + artist into a stable key that groups versions of the same song. */
        fun songKey(title: String?, artist: String?): String {
            var t = (title ?: "").lowercase().trim()
            for (suffix in TITLE_SUFFIXES) {
                if (t.endsWith(suffix)) {
                    t = t.removeSuffix(suffix).trim()
                }
            }
            val a = (artist ?: "").lowercase().trim()
            return "$t::$a".take(MAX_KEY_LENGTH)
        }

        /**
         * Detect language from title by checking Unicode script blocks. Returns an ISO-like tag
         * or [LANG_NEUTRAL] for Latin script. Null if title is empty.
         */
        fun detectLanguage(title: String?): String? {
            if (title.isNullOrBlank()) return null
            val counts = mutableMapOf<String, Int>()
            for (c in title) {
                val code = c.code
                val script = when {
                    code in 0x0D00..0x0D7F -> "ml"
                    code in 0x0900..0x097F -> "hi"
                    code in 0x0B80..0x0BFF -> "ta"
                    code in 0x0C00..0x0C7F -> "te"
                    code in 0x0C80..0x0CFF -> "kn"
                    code in 0x0980..0x09FF -> "bn"
                    code in 0x0600..0x06FF -> "ar"
                    code in 0xAC00..0xD7AF -> "ko"
                    code in 0x4E00..0x9FFF -> "zh"
                    code in 0x3040..0x309F || code in 0x30A0..0x30FF -> "ja"
                    code in 0x0041..0x024F -> LANG_NEUTRAL
                    else -> null
                }
                if (script != null) counts[script] = (counts[script] ?: 0) + 1
            }
            if (counts.isEmpty()) return null
            return counts.maxByOrNull { it.value }?.key
        }
    }
}

/** A candidate video from YouTube's radio/autoplay for rotation filtering. */
data class CandidateVideo(
    val videoId: String,
    val title: String?,
    val artist: String?,
)

private data class CooldownInfo(
    val lastPlayedAt: Long,
    val cooldownUntil: Long,
    val totalPlays: Long,
)
