package io.ymusic.ui.playhistory

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import io.ymusic.dynamicengine.yt.YtFeedItem
import io.ymusic.dynamicengine.yt.YtThumb
import io.ymusic.mediastore.model.MediaStoreItem
import io.ymusic.player.repeat.RepeatEvent
import io.ymusic.ui.youtubeThumbUrl
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/**
 * Watch-time ranking for Library Recent play / Top tracks and Discover Top tracks.
 *
 * Local rows are keyed by [MediaStoreItem.playlistCode] so a move/rescan that keeps the file still
 * ranks. YouTube watch time is keyed by video id; display fields live in yt_video_metadata and are
 * filled only from a YouTube play (a tagged local file can rank without a card until then).
 */
class PlayHistoryStore(
    private val driver: SqlDriver,
    private val retain: Int = DEFAULT_RETAIN,
    private val metadataQuota: Int = METADATA_QUOTA,
) {
    private val io = playHistoryDispatcher()

    /** "Play again" saved queues — same database file. */
    val playAgain = PlayAgainStore(driver)

    /** Cooldown-based rotation for app-picked songs — same database file. */
    val rotation by lazy { RotationStore(driver) }

    private var historyCleaned = false
    private var metadataSaves = 0

    private val _changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val changes: Flow<Unit> = _changes.asSharedFlow()

    suspend fun trackLocal(code: String, watchTimeMs: Long) {
        require(watchTimeMs >= 0)
        if (watchTimeMs == 0L || code.isEmpty()) return
        withContext(io) {
            cleanupHistoryIfNeeded()
            upsertWatchTime("local_play_history", "code", code, watchTimeMs)
        }
        _changes.tryEmit(Unit)
    }

    suspend fun trackYoutube(videoId: String, watchTimeMs: Long) {
        require(watchTimeMs >= 0)
        if (watchTimeMs == 0L || videoId.isEmpty()) return
        withContext(io) {
            cleanupHistoryIfNeeded()
            upsertWatchTime("yt_play_history", "video_id", videoId, watchTimeMs)
        }
        _changes.tryEmit(Unit)
    }

    /** Snapshot for the Discover chart. Live streams are skipped; a thin card only inserts if missing. */
    suspend fun saveYoutubeMetadata(
        videoId: String,
        title: String,
        artist: String? = null,
        thumbnailUrl: String? = null,
        duration: String? = null,
        durationMs: Long? = null,
        live: Boolean = false,
    ) {
        if (live || videoId.isEmpty() || title.isEmpty()) return
        withContext(io) {
            val ts = now()
            val replace = durationMs != null && durationMs > 0
            if (replace) {
                // INSERT OR IGNORE + UPDATE, not an upsert: ON CONFLICT … DO UPDATE needs SQLite 3.24 (Android 11+).
                driver.execute(
                    null,
                    """
                    INSERT OR IGNORE INTO yt_video_metadata(
                        video_id, title, artist, thumbnail_url, duration, duration_ms, last_updated
                    ) VALUES (?, ?, ?, ?, ?, ?, ?)
                    """.trimIndent(),
                    7,
                ) {
                    bindString(0, videoId)
                    bindString(1, title)
                    bindString(2, artist)
                    bindString(3, thumbnailUrl)
                    bindString(4, duration)
                    bindLong(5, durationMs)
                    bindLong(6, ts)
                }
                driver.execute(
                    null,
                    """
                    UPDATE yt_video_metadata SET
                        title = ?, artist = ?, thumbnail_url = ?, duration = ?, duration_ms = ?, last_updated = ?
                    WHERE video_id = ?
                    """.trimIndent(),
                    7,
                ) {
                    bindString(0, title)
                    bindString(1, artist)
                    bindString(2, thumbnailUrl)
                    bindString(3, duration)
                    bindLong(4, durationMs)
                    bindLong(5, ts)
                    bindString(6, videoId)
                }
            } else {
                val updated = driver.execute(
                    null,
                    "UPDATE yt_video_metadata SET last_updated = ? WHERE video_id = ?",
                    2,
                ) {
                    bindLong(0, ts)
                    bindString(1, videoId)
                }.value
                if (updated == 0L) {
                    driver.execute(
                        null,
                        """
                        INSERT INTO yt_video_metadata(
                            video_id, title, artist, thumbnail_url, duration, duration_ms, last_updated
                        ) VALUES (?, ?, ?, ?, ?, ?, ?)
                        """.trimIndent(),
                        7,
                    ) {
                        bindString(0, videoId)
                        bindString(1, title)
                        bindString(2, artist)
                        bindString(3, thumbnailUrl)
                        bindString(4, duration)
                        bindLong(5, durationMs)
                        bindLong(6, ts)
                    }
                }
            }
            metadataSaves++
            if (metadataSaves == 1 || metadataSaves % METADATA_CLEANUP_EVERY == 0) {
                cleanupTable("yt_video_metadata", "video_id", "last_updated", metadataQuota)
            }
        }
        _changes.tryEmit(Unit)
    }

    suspend fun localTopChart(limit: Int = retain): List<String> = withContext(io) {
        queryIds(
            "SELECT code FROM local_play_history ORDER BY watch_time DESC, tracked_at DESC LIMIT ?",
            limit,
        )
    }

    suspend fun localRecent(limit: Int = retain): List<String> = withContext(io) {
        queryIds(
            "SELECT code FROM local_play_history ORDER BY tracked_at DESC LIMIT ?",
            limit,
        )
    }

    suspend fun deleteLocal(code: String) {
        if (code.isEmpty()) return
        withContext(io) {
            driver.execute(null, "DELETE FROM local_play_history WHERE code = ?", 1) {
                bindString(0, code)
            }
        }
        _changes.tryEmit(Unit)
    }

    suspend fun deleteYoutube(videoId: String) {
        if (videoId.isEmpty()) return
        withContext(io) {
            driver.execute(null, "DELETE FROM yt_play_history WHERE video_id = ?", 1) {
                bindString(0, videoId)
            }
        }
        _changes.tryEmit(Unit)
    }

    suspend fun youtubeTopChart(limit: Int = retain): List<YtFeedItem> = withContext(io) {
        val ids = queryIds(
            "SELECT video_id FROM yt_play_history ORDER BY watch_time DESC, tracked_at DESC LIMIT ?",
            limit,
        )
        if (ids.isEmpty()) return@withContext emptyList()
        val placeholders = ids.joinToString(",") { "?" }
        val byId = driver.executeQuery(
            null,
            """
            SELECT video_id, title, artist, thumbnail_url, duration, duration_ms
            FROM yt_video_metadata
            WHERE video_id IN ($placeholders)
            """.trimIndent(),
            { cursor ->
                val map = mutableMapOf<String, YtFeedItem>()
                while (cursor.next().value) {
                    val videoId = cursor.getString(0)!!
                    val thumb = cursor.getString(3)
                    map[videoId] = YtFeedItem(
                        kind = YtFeedItem.KIND_VIDEO,
                        id = videoId,
                        title = cursor.getString(1)!!,
                        subtitleLine1 = cursor.getString(2),
                        channelTitle = cursor.getString(2),
                        thumbs = listOf(YtThumb(thumb ?: youtubeThumbUrl(videoId))),
                        duration = cursor.getString(4),
                        durationMs = cursor.getLong(5),
                    )
                }
                QueryResult.Value(map)
            },
            ids.size,
        ) {
            ids.forEachIndexed { i, id -> bindString(i, id) }
        }.value
        ids.mapNotNull { byId[it] }
    }

    @OptIn(ExperimentalTime::class)
    private fun now(): Long = Clock.System.now().toEpochMilliseconds()

    private fun upsertWatchTime(table: String, idColumn: String, id: String, watchTimeMs: Long) {
        val ts = now()
        // INSERT OR IGNORE + UPDATE, not an upsert: ON CONFLICT … DO UPDATE needs SQLite 3.24 (Android 11+).
        driver.execute(null, "INSERT OR IGNORE INTO $table($idColumn, watch_time, tracked_at) VALUES (?, 0, ?)", 2) {
            bindString(0, id)
            bindLong(1, ts)
        }
        driver.execute(
            null,
            "UPDATE $table SET watch_time = watch_time + ?, tracked_at = ? WHERE $idColumn = ?",
            3,
        ) {
            bindLong(0, watchTimeMs)
            bindLong(1, ts)
            bindString(2, id)
        }
    }

    private fun queryIds(sql: String, limit: Int): List<String> =
        driver.executeQuery(
            null,
            sql,
            { cursor ->
                val out = mutableListOf<String>()
                while (cursor.next().value) {
                    out += cursor.getString(0)!!
                }
                QueryResult.Value(out)
            },
            1,
        ) { bindLong(0, limit.toLong()) }.value

    private fun cleanupHistoryIfNeeded() {
        if (historyCleaned) return
        historyCleaned = true
        cleanupTable("local_play_history", "code", "tracked_at", retain)
        cleanupTable("yt_play_history", "video_id", "tracked_at", retain)
    }

    private fun cleanupTable(table: String, idColumn: String, orderColumn: String, keep: Int) {
        driver.execute(
            null,
            """
            DELETE FROM $table
            WHERE $idColumn IN (
                SELECT $idColumn FROM $table ORDER BY $orderColumn DESC LIMIT 999 OFFSET ?
            )
            """.trimIndent(),
            1,
        ) { bindLong(0, keep.toLong()) }
    }

    suspend fun insertRepeatEvent(
        itemKey: String,
        canonicalKey: String? = null,
        playedAt: Long,
        weight: Double,
    ) {
        if (itemKey.isBlank()) return
        withContext(io) {
            driver.execute(
                null,
                "INSERT INTO repeat_events (item_key, played_at, weight, canonical_key) VALUES (?, ?, ?, ?)",
                4,
            ) {
                bindString(0, itemKey)
                bindLong(1, playedAt)
                bindDouble(2, weight)
                bindString(3, canonicalKey)
            }
        }
    }

    suspend fun insertRepeatRest(
        itemKey: String,
        canonicalKey: String? = null,
        playedAt: Long,
        restUntil: Long,
    ) {
        if (itemKey.isBlank()) return
        withContext(io) {
            driver.execute(
                null,
                "INSERT INTO repeat_events (item_key, played_at, weight, rest_until, canonical_key) VALUES (?, ?, 0.0, ?, ?)",
                4,
            ) {
                bindString(0, itemKey)
                bindLong(1, playedAt)
                bindLong(2, restUntil)
                bindString(3, canonicalKey)
            }
        }
    }

    suspend fun clearRepeatRest(itemKey: String, canonicalKey: String? = null) {
        if (itemKey.isBlank()) return
        withContext(io) {
            driver.execute(
                null,
                "DELETE FROM repeat_events WHERE (item_key = ? OR (canonical_key IS NOT NULL AND canonical_key = ?)) AND weight = 0.0",
                2,
            ) {
                bindString(0, itemKey)
                bindString(1, canonicalKey ?: itemKey)
            }
            driver.execute(
                null,
                "UPDATE repeat_events SET rest_until = NULL WHERE (item_key = ? OR (canonical_key IS NOT NULL AND canonical_key = ?)) AND weight > 0.0",
                2,
            ) {
                bindString(0, itemKey)
                bindString(1, canonicalKey ?: itemKey)
            }
        }
    }

    suspend fun loadRecentRepeatEvents(sinceMs: Long, nowMs: Long = now()): Map<String, List<RepeatEvent>> =
        withContext(io) {
            driver.executeQuery(
                null,
                "SELECT item_key, played_at, weight, rest_until, canonical_key FROM repeat_events WHERE played_at >= ? OR (rest_until IS NOT NULL AND rest_until > ?) ORDER BY played_at ASC",
                { cursor ->
                    val map = mutableMapOf<String, MutableList<RepeatEvent>>()
                    while (cursor.next().value) {
                        val key = cursor.getString(0)!!
                        val playedAt = cursor.getLong(1)!!
                        val weight = cursor.getDouble(2)!!
                        val restUntil = cursor.getLong(3)
                        val canonicalKey = cursor.getString(4)
                        val event = RepeatEvent(playedAt, weight, restUntil, canonicalKey)
                        map.getOrPut(key) { mutableListOf() }.add(event)
                        if (!canonicalKey.isNullOrBlank() && canonicalKey != key) {
                            map.getOrPut(canonicalKey) { mutableListOf() }.add(event)
                        }
                    }
                    QueryResult.Value(map)
                },
                2,
            ) {
                bindLong(0, sinceMs)
                bindLong(1, nowMs)
            }.value
        }

    suspend fun loadRecentPlayedKeys(limit: Int = 50): List<String> = withContext(io) {
        driver.executeQuery(
            null,
            "SELECT item_key, canonical_key FROM repeat_events WHERE weight > 0.0 ORDER BY played_at DESC LIMIT ?",
            { cursor ->
                val list = mutableListOf<String>()
                while (cursor.next().value) {
                    val key = cursor.getString(0)
                    val canonicalKey = cursor.getString(1)
                    if (!key.isNullOrBlank()) list.add(key)
                    if (!canonicalKey.isNullOrBlank()) list.add(canonicalKey)
                }
                QueryResult.Value(list)
            },
            1,
        ) {
            bindLong(0, limit.toLong())
        }.value
    }

    suspend fun pruneRepeatEvents(olderThanMs: Long, nowMs: Long = now()) {
        withContext(io) {
            driver.execute(
                null,
                "DELETE FROM repeat_events WHERE played_at < ? AND (rest_until IS NULL OR rest_until < ?)",
                2,
            ) {
                bindLong(0, olderThanMs)
                bindLong(1, nowMs)
            }
        }
    }

    suspend fun clearRepeatEvents() {
        withContext(io) {
            driver.execute(null, "DELETE FROM repeat_events", 0)
        }
    }

    suspend fun hasRepeatEvents(): Boolean = withContext(io) {
        driver.executeQuery(
            null,
            "SELECT 1 FROM repeat_events LIMIT 1",
            { cursor -> QueryResult.Value(cursor.next().value) },
            0,
        ).value
    }

    companion object {
        const val DEFAULT_RETAIN = 200
        const val METADATA_QUOTA = 100
        private const val METADATA_CLEANUP_EVERY = 10
    }
}

/** [codes] order (chart / recency) mapped onto the current library; missing files drop out. */
fun mediaItemsByPlayHistoryCodes(
    library: List<MediaStoreItem>,
    codes: List<String>,
): List<MediaStoreItem> {
    val map = library.associateBy { it.playlistCode }
    return codes.mapNotNull { map[it] }
}
