package org.telegram.messenger

import org.telegram.SQLite.SQLiteDatabase
import java.io.File

internal fun checkDatabaseMigration(cache: File) {
    // Reconstruct the 12.10.1 schema (ed2ae15ae) by removing the tables and indexes added through v186.
    val tables = listOf("widget_state", "widget_heights", "onchain_offer_intents", "news_feed_messages", "news_feed_state", "dialog_filter_cache")
    val indexes = listOf("folder_pinned_date_idx_dialogs", "stickersets2_short_name", "folder_users_date_idx_dialogs")
    val deferred = listOf("unread_idx_messages_v2", "unread_idx_messages_topics", "unsent_idx_messages_v2", "uid_type_date_mid_idx_media_topics_v2")
    for (created in 0..2) {
        val file = File.createTempFile("expressive-migration-", ".db", cache)
        var db = SQLiteDatabase(file.path)
        try {
            fun sql(statement: String) = db.executeFast(statement).stepThis().dispose()
            MessagesStorage.createTables(db)
            for (table in tables) sql("DROP TABLE $table")
            for (index in deferred + indexes) sql("DROP INDEX $index")
            sql("INSERT INTO messages_v2(uid, mid, out, send_state, data) VALUES(-77, -10, 1, 1, x'04bf')")
            sql("INSERT INTO randoms_v2 VALUES(123456789012, -10, -77)")
            sql("INSERT INTO unread_push_messages(uid, mid, random, topicId) VALUES(-77, 0, 456, 7)")
            if (created == 0) {
                sql("DROP INDEX media_v4_music_browse_idx")
                sql("INSERT INTO downloading_documents(hash, id) VALUES(3, 13)")
                sql("PRAGMA user_version = 177")
            } else {
                // Simulate a restart after either CREATE but before writing user_version = 180.
                sql("PRAGMA user_version = 179")
                sql("CREATE TABLE widget_state(uid INTEGER, mid INTEGER, local TEXT, PRIMARY KEY(uid, mid))")
                sql("INSERT INTO widget_state VALUES(-77, 19, 'fixture')")
                if (created == 2) {
                    sql("CREATE TABLE widget_heights(uid INTEGER, mid INTEGER, width INTEGER, height INTEGER, date INTEGER, PRIMARY KEY(uid, mid, width))")
                    sql("INSERT INTO widget_heights VALUES(-77, 19, 360, 240, 1)")
                }
            }
            db.close()
            db = SQLiteDatabase(file.path)
            val version = if (created == 0) 177 else 179
            check(db.executeInt("PRAGMA user_version") == version)
            check(DatabaseMigrationHelper.migrate(null, db, version) == MessagesStorage.LAST_DB_VERSION)
            check(db.executeInt("PRAGMA user_version") == MessagesStorage.LAST_DB_VERSION)
            check(tables.all { db.tableExists(it) })
            for (index in indexes + "media_v4_music_browse_idx" + "dialog_filter_cache_idx") {
                check(db.executeInt("SELECT 1 FROM sqlite_master WHERE type = 'index' AND name = ?", index) == 1) { index }
            }
            check(db.executeInt("SELECT COUNT(*) FROM downloading_documents") == 0)
            check(db.executeInt("SELECT COUNT(*) FROM messages_v2 m JOIN randoms_v2 r USING(uid, mid) " +
                "WHERE m.uid = -77 AND m.mid = -10 AND m.send_state = 1 AND m.data = x'04bf' AND r.random_id = 123456789012") == 1)
            check(db.executeInt("SELECT COUNT(*) FROM unread_push_messages WHERE uid = -77 AND mid = 0 AND random = 456 AND topicId = 7") == 1)
            if (created > 0) check(db.executeInt("SELECT COUNT(*) FROM widget_state WHERE local = 'fixture'") == 1)
            if (created == 2) check(db.executeInt("SELECT COUNT(*) FROM widget_heights WHERE height = 240 AND anchor = 0") == 1)
        } finally {
            db.close()
            file.delete()
        }
    }
}
