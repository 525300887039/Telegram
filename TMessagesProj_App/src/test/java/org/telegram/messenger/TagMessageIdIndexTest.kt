package org.telegram.messenger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class TagMessageIdIndexTest {

    @Test
    fun deferredIndexesIncludesTagMessageIdMidIndex() {
        val entry = MessagesStorage.DEFERRED_INDEXES.firstOrNull { it[0] == "mid_idx_tag_message_id" }
        assertNotNull("Expected mid_idx_tag_message_id in MessagesStorage.DEFERRED_INDEXES", entry)
        assertEquals(2, entry!!.size)
        assertEquals(
            "CREATE INDEX IF NOT EXISTS mid_idx_tag_message_id ON tag_message_id(mid);",
            entry[1]
        )
    }
}
