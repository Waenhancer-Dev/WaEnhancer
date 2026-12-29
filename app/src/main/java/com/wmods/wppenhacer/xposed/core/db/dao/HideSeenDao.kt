package com.wmods.wppenhacer.xposed.core.db.dao

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.wmods.wppenhacer.xposed.core.db.entity.HideSeenEntity

/**
 * The only columns the hide-seen status lookups need: [_id] is the keyset
 * cursor for paging and [messageId] is the payload. Loading every column of
 * every matching row in a single query overflowed Android's 2 MB
 * CursorWindow once a chat accumulated a few thousand hide-seen rows
 * (see issue #928).
 */
data class HideSeenMessageIdRow(
    @ColumnInfo(name = "_id") val id: Long,
    @ColumnInfo(name = "message_id") val messageId: String
)

@Dao
interface HideSeenDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertOrIgnore(entity: HideSeenEntity): Long

    @Query("UPDATE hide_seen_messages SET read = :viewed WHERE (jid IN (:jids) OR userjid IN (:jids)) AND message_id = :messageId")
    fun updateRead(jids: List<String>, messageId: String, viewed: Int): Int

    @Query("UPDATE hide_seen_messages SET played = :viewed WHERE (jid IN (:jids) OR userjid IN (:jids)) AND message_id = :messageId")
    fun updatePlayed(jids: List<String>, messageId: String, viewed: Int): Int

    @Query("UPDATE hide_seen_messages SET read = :viewed WHERE (jid IN (:jids) OR userjid IN (:jids)) AND message_id IN (:messageIds)")
    fun updateReadBatch(jids: List<String>, messageIds: List<String>, viewed: Int): Int

    @Query("UPDATE hide_seen_messages SET played = :viewed WHERE (jid IN (:jids) OR userjid IN (:jids)) AND message_id IN (:messageIds)")
    fun updatePlayedBatch(jids: List<String>, messageIds: List<String>, viewed: Int): Int

    @Query("SELECT read FROM hide_seen_messages WHERE (jid IN (:jids) OR userjid IN (:jids)) AND message_id = :messageId")
    fun getReadState(jids: List<String>, messageId: String): Int?

    @Query("SELECT played FROM hide_seen_messages WHERE (jid IN (:jids) OR userjid IN (:jids)) AND message_id = :messageId")
    fun getPlayedState(jids: List<String>, messageId: String): Int?

    @Query(
        "SELECT _id, message_id FROM hide_seen_messages " +
            "WHERE (jid IN (:jids) OR userjid IN (:jids)) AND read = :viewed AND _id > :afterId " +
            "ORDER BY _id ASC LIMIT :limit"
    )
    fun getMessageIdChunkByReadState(
        jids: List<String>,
        viewed: Int,
        afterId: Long,
        limit: Int
    ): List<HideSeenMessageIdRow>

    @Query(
        "SELECT _id, message_id FROM hide_seen_messages " +
            "WHERE (jid IN (:jids) OR userjid IN (:jids)) AND played = :viewed AND _id > :afterId " +
            "ORDER BY _id ASC LIMIT :limit"
    )
    fun getMessageIdChunkByPlayedState(
        jids: List<String>,
        viewed: Int,
        afterId: Long,
        limit: Int
    ): List<HideSeenMessageIdRow>

    @Query("UPDATE hide_seen_messages SET userjid = :userJid WHERE jid = :jid AND message_id = :messageId AND userjid IS NULL")
    fun updateUserJidIfNeeded(jid: String, userJid: String, messageId: String): Int
}

/** Rows per cursor; 500 short ids stay far below the CursorWindow limit. */
const val HIDE_SEEN_PAGE_SIZE = 500

/**
 * All message ids with the given read state, in `_id` order. Rows are
 * fetched in [HIDE_SEEN_PAGE_SIZE] chunks keyed by `_id` so no single cursor
 * ever holds the whole (ever-growing) table. Duplicate message ids are kept,
 * exactly as the previous whole-table query returned them; callers that
 * need uniqueness already deduplicate (`distinctBy` / map insertion).
 */
fun HideSeenDao.getMessageIdsByReadState(jids: List<String>, viewed: Int): List<String> =
    collectMessageIds { afterId ->
        getMessageIdChunkByReadState(jids, viewed, afterId, HIDE_SEEN_PAGE_SIZE)
    }

/** Played-state counterpart of [getMessageIdsByReadState]. */
fun HideSeenDao.getMessageIdsByPlayedState(jids: List<String>, viewed: Int): List<String> =
    collectMessageIds { afterId ->
        getMessageIdChunkByPlayedState(jids, viewed, afterId, HIDE_SEEN_PAGE_SIZE)
    }

private fun collectMessageIds(
    fetchChunk: (afterId: Long) -> List<HideSeenMessageIdRow>
): List<String> {
    val messageIds = ArrayList<String>()
    var afterId = Long.MIN_VALUE
    while (true) {
        val chunk = fetchChunk(afterId)
        if (chunk.isEmpty()) break
        for (row in chunk) {
            messageIds.add(row.messageId)
        }
        if (chunk.size < HIDE_SEEN_PAGE_SIZE) break
        afterId = chunk.last().id
    }
    return messageIds
}
