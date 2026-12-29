package com.wmods.wppenhacer.xposed.core.db.dao

import com.wmods.wppenhacer.xposed.core.db.entity.HideSeenEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for issue #928: loading the whole hide-seen table in one
 * cursor overflowed the 2 MB CursorWindow at ~4,200 rows. The DAO must page
 * through message ids in [HIDE_SEEN_PAGE_SIZE] chunks keyed by `_id`,
 * preserving the previous ordering (and duplicates; callers deduplicate).
 */
class HideSeenDaoTest {

    /** In-memory stand-in applying the same filtering as the @Query SQL. */
    private class FakeHideSeenDao(
        private val rows: List<HideSeenEntity>
    ) : HideSeenDao {
        val chunkSizes = mutableListOf<Int>()
        val requestedLimits = mutableListOf<Int>()

        private fun chunk(
            jids: List<String>,
            viewed: Int,
            afterId: Long,
            limit: Int,
            state: (HideSeenEntity) -> Int
        ): List<HideSeenMessageIdRow> {
            requestedLimits.add(limit)
            val result = rows
                .filter { (it.jid in jids || it.userjid in jids) && state(it) == viewed }
                .filter { (it.id ?: Long.MIN_VALUE) > afterId }
                .sortedBy { it.id }
                .take(limit)
                .map { HideSeenMessageIdRow(it.id!!, it.messageId) }
            chunkSizes.add(result.size)
            return result
        }

        override fun getMessageIdChunkByReadState(
            jids: List<String>,
            viewed: Int,
            afterId: Long,
            limit: Int
        ): List<HideSeenMessageIdRow> = chunk(jids, viewed, afterId, limit) { it.read }

        override fun getMessageIdChunkByPlayedState(
            jids: List<String>,
            viewed: Int,
            afterId: Long,
            limit: Int
        ): List<HideSeenMessageIdRow> = chunk(jids, viewed, afterId, limit) { it.played }

        override fun insertOrIgnore(entity: HideSeenEntity): Long = -1
        override fun updateRead(jids: List<String>, messageId: String, viewed: Int): Int = 0
        override fun updatePlayed(jids: List<String>, messageId: String, viewed: Int): Int = 0
        override fun updateReadBatch(jids: List<String>, messageIds: List<String>, viewed: Int): Int = 0
        override fun updatePlayedBatch(jids: List<String>, messageIds: List<String>, viewed: Int): Int = 0
        override fun getReadState(jids: List<String>, messageId: String): Int? = null
        override fun getPlayedState(jids: List<String>, messageId: String): Int? = null
        override fun updateUserJidIfNeeded(jid: String, userJid: String, messageId: String): Int = 0
    }

    private fun row(
        id: Long,
        messageId: String,
        jid: String = "chat@s.whatsapp.net",
        userjid: String? = null,
        read: Int = 1,
        played: Int = 0
    ) = HideSeenEntity(
        id = id,
        jid = jid,
        userjid = userjid,
        messageId = messageId,
        read = read,
        played = played
    )

    @Test
    fun readStatePagesThroughTenThousandRowsInOrder() {
        val rows = mutableListOf<HideSeenEntity>()
        var id = 0L
        // 10,000 matching rows with non-contiguous ids, interleaved with
        // rows that must be filtered out (other chat / other read state).
        for (i in 0 until 10_000) {
            rows.add(row(id = ++id, messageId = "other-$i", jid = "other@s.whatsapp.net"))
            rows.add(row(id = ++id, messageId = "unread-$i", read = 0))
            rows.add(row(id = ++id, messageId = "msg-$i"))
        }
        val dao = FakeHideSeenDao(rows)

        val messageIds = dao.getMessageIdsByReadState(listOf("chat@s.whatsapp.net"), viewed = 1)

        assertEquals((0 until 10_000).map { "msg-$it" }, messageIds)
        // 20 full pages plus one empty page to detect the end.
        assertEquals(21, dao.chunkSizes.size)
        assertTrue(dao.chunkSizes.all { it <= HIDE_SEEN_PAGE_SIZE })
        assertTrue(dao.requestedLimits.all { it == HIDE_SEEN_PAGE_SIZE })
    }

    @Test
    fun playedStatePagesAndMatchesUserJid() {
        val rows = (0 until 1_234).map { i ->
            row(
                id = (i + 1).toLong(),
                messageId = "played-$i",
                jid = "lid-$i@lid",
                userjid = "user@s.whatsapp.net",
                read = 0,
                played = 1
            )
        }
        val dao = FakeHideSeenDao(rows)

        val messageIds = dao.getMessageIdsByPlayedState(listOf("user@s.whatsapp.net"), viewed = 1)

        assertEquals((0 until 1_234).map { "played-$it" }, messageIds)
        assertEquals(listOf(500, 500, 234), dao.chunkSizes)
    }

    @Test
    fun duplicateMessageIdsAreKeptInOrder() {
        // Same message id stored under both the chat jid and the user jid:
        // the old whole-table query returned both rows and callers rely on
        // first-occurrence deduplication / map overwrite, so keep both.
        val dao = FakeHideSeenDao(
            listOf(
                row(id = 1, messageId = "dup"),
                row(id = 2, messageId = "solo"),
                row(id = 3, messageId = "dup", jid = "user@s.whatsapp.net")
            )
        )

        val messageIds = dao.getMessageIdsByReadState(
            listOf("chat@s.whatsapp.net", "user@s.whatsapp.net"),
            viewed = 1
        )

        assertEquals(listOf("dup", "solo", "dup"), messageIds)
        assertEquals(listOf("dup", "solo"), messageIds.distinct())
    }

    @Test
    fun emptyAndExactPageBoundaryTerminate() {
        val emptyDao = FakeHideSeenDao(emptyList())
        assertEquals(
            emptyList<String>(),
            emptyDao.getMessageIdsByReadState(listOf("chat@s.whatsapp.net"), viewed = 1)
        )
        assertEquals(listOf(0), emptyDao.chunkSizes)

        val exactDao = FakeHideSeenDao(
            (0 until HIDE_SEEN_PAGE_SIZE).map { i ->
                row(id = (i + 1).toLong(), messageId = "msg-$i")
            }
        )
        assertEquals(
            HIDE_SEEN_PAGE_SIZE,
            exactDao.getMessageIdsByReadState(listOf("chat@s.whatsapp.net"), viewed = 1).size
        )
        assertEquals(listOf(HIDE_SEEN_PAGE_SIZE, 0), exactDao.chunkSizes)
    }
}
