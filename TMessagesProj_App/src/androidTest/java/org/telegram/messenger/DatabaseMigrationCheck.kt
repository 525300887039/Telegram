package org.telegram.messenger

import org.telegram.SQLite.SQLiteDatabase
import org.telegram.SQLite.SQLiteException
import java.io.File

internal fun checkDatabaseMigration(cache: File) {
    // Reconstruct the 12.10.1 schema (ed2ae15ae) by removing the tables and indexes added through v186.
    val tables = listOf("widget_state", "widget_heights", "onchain_offer_intents", "news_feed_messages", "news_feed_state", "dialog_filter_cache")
    val indexes = listOf("folder_pinned_date_idx_dialogs", "stickersets2_short_name", "folder_users_date_idx_dialogs")
    val deferred = listOf("unread_idx_messages_v2", "unread_idx_messages_topics", "unsent_idx_messages_v2", "uid_type_date_mid_idx_media_topics_v2", "mid_idx_tag_message_id")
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
            if (created == 0) {
                sql("PRAGMA journal_mode = WAL")
                checkDeferredIndexes(file, db, deferred)
                db.close()
                db = SQLiteDatabase(file.path)
                check(deferred.all { db.executeInt("SELECT 1 FROM sqlite_master WHERE type='index' AND name=?", it) == 1 })
            }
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

private fun checkDeferredIndexes(file: File, db: SQLiteDatabase, names: List<String>) {
    fun sql(statement: String) = db.executeFast(statement).stepThis().dispose()
    fun exists(name: String) = db.executeInt("SELECT 1 FROM sqlite_master WHERE type='index' AND name=?", name) == 1
    check(names.none(::exists))
    val legacy = "uid_type_date_mid_idx_media_topics"
    sql("CREATE INDEX $legacy ON media_topics(uid,topic_id,type,date DESC,mid DESC)")
    val mediaTopicsIndex = names.indexOf("uid_type_date_mid_idx_media_topics_v2")
    val mediaTopicsName = names[mediaTopicsIndex]
    // Fail CREATE after DROP, then prove reopening or retrying never needs a database reset.
    sql("CREATE TABLE $mediaTopicsName(dummy INTEGER)")
    val error = runCatching { MessagesStorage.buildDeferredIndex(db, mediaTopicsIndex, null) }.exceptionOrNull()
    check(error is SQLiteException && exists(legacy)) { "Failed replacement lost the previous media index: $error" }
    check(db.tryTransactionState() == 0)
    sql("DROP TABLE $mediaTopicsName")
    sql("WITH RECURSIVE n(i) AS (VALUES(1) UNION ALL SELECT i+1 FROM n WHERE i<50000) " +
        "INSERT INTO messages_v2(mid,uid,read_state,date,out,data) SELECT i,-77,i%4,i,0,zeroblob(128) FROM n")
    sql("INSERT INTO messages_topics(mid,uid,topic_id,date,out,read_state) SELECT mid,uid,7,date,out,read_state FROM messages_v2 WHERE mid%5=0 AND mid>0")
    sql("INSERT INTO media_topics(mid,uid,topic_id,date,type) SELECT mid,uid,topic_id,date,1 FROM messages_topics")
    sql("INSERT INTO tag_message_id(mid,topic_id,tag,text) VALUES(42, 7, 100, 'alpha'), (42, 7, 200, 'alpha')")
    val builder = SQLiteDatabase(file.path)
    try {
        sql("BEGIN IMMEDIATE")
        try {
            val busy = runCatching { MessagesStorage.buildDeferredIndex(builder, 0, db) }.exceptionOrNull()
            check(busy is SQLiteException && busy.message?.contains("locked") == true)
            check(db.tryTransactionState() == 2 && builder.tryTransactionState() == 0)
        } finally { sql("ROLLBACK") }
        val cursor = db.queryFinalized("SELECT mid FROM messages_v2")
        try {
            check(cursor.next() && db.tryTransactionState() == 1)
            val aborted = runCatching { MessagesStorage.buildDeferredIndex(builder, 0, db) }.exceptionOrNull()
            check(aborted is SQLiteException && aborted.message?.contains("interrupt") == true)
            check(builder.tryTransactionState() == 0)
        } finally { cursor.dispose() }
        check(!exists(names.first()))
        for (i in names.indices) MessagesStorage.buildDeferredIndex(builder, i, db)
    } finally { builder.close() }
    check(names.all(::exists) && !exists(legacy))
    check(db.executeInt("SELECT COUNT(*) FROM messages_v2 INDEXED BY unread_idx_messages_v2 WHERE out=0 AND read_state IN(0,2)") == 25000)
    check(db.executeInt("SELECT COUNT(*) FROM messages_topics INDEXED BY unread_idx_messages_topics WHERE topic_id=7 AND out=0 AND read_state IN(0,2)") == 5000)
    check(db.executeInt("SELECT COUNT(*) FROM messages_v2 INDEXED BY unsent_idx_messages_v2 WHERE send_state IN(1,3)") == 1)
    check(db.executeInt("SELECT COUNT(*) FROM media_topics INDEXED BY uid_type_date_mid_idx_media_topics_v2 WHERE type IS NOT NULL") == 10000)
    check(db.executeInt("SELECT COUNT(*) FROM tag_message_id INDEXED BY mid_idx_tag_message_id WHERE mid = 42") == 2)
}
