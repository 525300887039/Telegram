package org.telegram.ui.expressive

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import org.telegram.SQLite.SQLiteCursor
import org.telegram.SQLite.SQLiteDatabase
import org.telegram.messenger.*
import org.telegram.tgnet.TLRPC

private const val OFFLINE_PAGE_SIZE = 60

internal data class OfflineDialogCursor(val date: Int, val id: Long)
internal data class OfflineDialogPage(val rows: List<DialogRow>, val next: OfflineDialogCursor? = null)

/** Same exclusions as the native dialog loader, also refusing an explicit ban on reading messages. */
internal fun offlineChatReadable(chat: TLRPC.Chat?): Boolean = chat != null && chat.migrated_to == null &&
    !ChatObject.isNotInChat(chat) && !ChatObject.isKickedFromChat(chat) && !ChatObject.isCommunity(chat) &&
    !(ChatObject.isChannelAndNotMegaGroup(chat) && chat.in_news)

private fun offlineUsernames(primary: String?, entries: List<TLRPC.TL_username>?): List<String> = buildList {
    primary?.takeIf { it.isNotEmpty() }?.let { add(it) }
    for (entry in entries.orEmpty()) {
        if (entry.active && !entry.username.isNullOrEmpty()) add(entry.username)
    }
}

internal fun offlineChatUsernames(chat: TLRPC.Chat): List<String> = offlineUsernames(chat.username, chat.usernames)
internal fun offlineUsernames(user: TLRPC.User): List<String> = offlineUsernames(user.username, user.usernames)

/** A stored name index or a previous row is only a candidate. Match the current peer and, for a live row, its safe preview. */
internal fun offlinePeerMatches(
    query: String, title: String, aliases: List<String>, user: TLRPC.User? = null, preview: String? = null
): Boolean {
    val text = query.trim()
    if (text.isEmpty()) return false
    if (preview?.contains(text, ignoreCase = true) == true || title.contains(text, ignoreCase = true)) return true
    val needle = text.removePrefix("@")
    if (needle.isEmpty()) return false
    if (title.contains(needle, ignoreCase = true) || aliases.any { it.contains(needle, ignoreCase = true) }) return true
    // The SQLite name index uses first name then last name regardless of the locale's display order.
    return user != null && listOfNotNull(user.first_name, user.last_name).filter { it.isNotEmpty() }
        .joinToString(" ").contains(needle, ignoreCase = true)
}

/** The encrypted dialog ID selects the conversation. Its verified partner selects the user record. */
internal fun offlineSecretUserId(current: Long?, stored: Long?, loaded: Boolean): Long? =
    current?.takeIf { DialogObject.isUserDialog(it) && (it == stored || loaded && stored == null) }

/** Storage queue only, owned by one account and search revision. Keep names, never peer blobs. */
internal class OfflineChatNames {
    private var prefix: String? = null
    private var candidates = emptyMap<Long, List<String>>()

    fun matchingIds(database: SQLiteDatabase, query: String, active: () -> Boolean): List<Long> {
        val name = query.trim().removePrefix("@").lowercase()
        if (name.isEmpty() || name.any { it !in 'a'..'z' && it !in '0'..'9' && it != '_' }) return emptyList()
        if (prefix?.let { name.startsWith(it) } != true) {
            // chats.name contains only the title. Use a literal ASCII byte match across embedded NULs
            // to narrow the candidates, then verify the actual active usernames in the TL object.
            val cursor = database.queryFinalized(
                """SELECT d.did, c.data FROM dialogs AS d INNER JOIN chats AS c ON c.uid = -d.did
                   WHERE d.did < 0 AND instr(CAST(lower(c.data) AS BLOB), CAST(? AS BLOB)) > 0""", name
            )
            val found = HashMap<Long, List<String>>()
            try {
                while (cursor.next()) {
                    if (!active()) return emptyList()
                    val did = cursor.longValue(0)
                    val data = cursor.byteBufferValue(1) ?: continue
                    val chat = try {
                        TLRPC.Chat.TLdeserialize(data, data.readInt32(true), true)
                    } catch (_: Exception) {
                        continue // A damaged cached peer must not hide other results.
                    } finally { data.reuse() }
                    if (chat == null || chat.id != -did || !offlineChatReadable(chat)) continue
                    val matches = offlineChatUsernames(chat).filter { it.contains(name, ignoreCase = true) }
                    if (matches.isNotEmpty()) found[did] = matches
                }
            } finally { cursor.dispose() }
            candidates = found
            prefix = name
        }
        return candidates.mapNotNull { (did, names) -> did.takeIf { names.any { it.contains(name, ignoreCase = true) } } }
    }
}

private const val DIALOG_COLUMNS = "d.did, COALESCE(d.date, 0), d.folder_id, d.unread_count, d.flags, d.unread_count_i, d.unread_reactions"

/** Storage queue only. Only actual dialogs qualify. A contact may have several distinct secret chats. */
internal fun storedHomeDialogsByName(
    database: SQLiteDatabase,
    query: String,
    before: OfflineDialogCursor? = null,
    limit: Int = OFFLINE_PAGE_SIZE + 1,
    chatNames: OfflineChatNames = OfflineChatNames(),
    active: () -> Boolean = { true }
): List<TLRPC.Dialog> {
    val pattern = likePattern(query)
    if (pattern == "%%" || limit <= 0) return emptyList()
    val date = before?.date?.toLong() ?: Long.MAX_VALUE
    val aliases = chatNames.matchingIds(database, query, active)
    if (!active()) return emptyList()
    // Only Long IDs from SQLite enter this clause. Merge before sorting and limiting, even for title + alias duplicates.
    val byAlias = if (aliases.isEmpty()) "" else "UNION ALL SELECT did FROM dialogs WHERE did IN (${aliases.joinToString(",")})"
    val cursor = database.queryFinalized(
        """SELECT $DIALOG_COLUMNS
           FROM dialogs AS d WHERE d.did IN (
               SELECT d.did $STORED_USER_DIALOGS
               UNION ALL SELECT d.did $STORED_CHAT_DIALOGS
               $byAlias
               UNION ALL SELECT (? | (e.uid & 4294967295)) FROM enc_chats AS e
                   LEFT JOIN users AS u ON u.uid = e.user WHERE COALESCE(NULLIF(u.name, ''), e.name) LIKE ? ESCAPE '\'
           ) AND (COALESCE(d.date, 0) < ? OR (COALESCE(d.date, 0) = ? AND d.did < ?))
           ORDER BY COALESCE(d.date, 0) DESC, d.did DESC LIMIT ?""",
        pattern, pattern, DialogObject.makeEncryptedDialogId(0L), pattern, date, date, before?.id ?: 0L, limit
    )
    return cursor.readOfflineDialogs()
}

private fun SQLiteCursor.readOfflineDialogs(): List<TLRPC.Dialog> {
    val cursor = this
    return try {
        buildList {
            while (cursor.next()) add(TLRPC.TL_dialog().apply {
                id = cursor.longValue(0)
                last_message_date = cursor.intValue(1)
                folder_id = cursor.intValue(2)
                unread_count = cursor.intValue(3)
                unread_mark = cursor.intValue(4) and 1 != 0
                unread_mentions_count = cursor.intValue(5)
                unread_reactions_count = cursor.intValue(6)
            })
        }
    } finally { cursor.dispose() }
}



internal data class OfflineDialogBatch(
    val dialogs: List<TLRPC.Dialog>,
    val next: OfflineDialogCursor? = null,
    val users: Map<Long, TLRPC.User> = emptyMap(),
    val chats: Map<Long, TLRPC.Chat> = emptyMap(),
    val encrypted: ArrayList<TLRPC.EncryptedChat> = ArrayList(),
    val secretUsers: Map<Int, Long> = emptyMap(),
    val storedEvidence: Map<Long, DialogBadges> = emptyMap()
)

/** Read peers and topic evidence in batches. A click checks just the selected dialog again, including deletion. */
private suspend fun readOfflineDialogs(
    request: OfflineDialogQuery, before: OfflineDialogCursor?, chatNames: OfflineChatNames, opening: Long?
): OfflineDialogBatch? {
    val account = request.account
    val context = currentCoroutineContext()
    return readStorage<OfflineDialogBatch?>(ChatKey(account, account.userId), null) { database ->
        if (!context.isActive) return@readStorage null
        val found = if (opening == null) {
            storedHomeDialogsByName(database, request.text, before, chatNames = chatNames) { context.isActive }
        } else {
            database.queryFinalized("SELECT $DIALOG_COLUMNS FROM dialogs AS d WHERE d.did = ?", opening).readOfflineDialogs()
        }
        if (!context.isActive || !account.isCurrent()) return@readStorage null
        val dialogs = found.take(OFFLINE_PAGE_SIZE)
        val next = if (found.size == dialogs.size) null else dialogs.last().let { OfflineDialogCursor(it.last_message_date, it.id) }
        val controller = MessagesController.getInstance(account.slot)
        val storage = MessagesStorage.getInstance(account.slot)
        // A live dialog may not have reached the dialogs table yet. Still check any persisted peer by ID.
        val ids = if (opening == null) dialogs.map { it.id } else listOf(opening)
        val users = ArrayList<Long>()
        val chats = ArrayList<Long>()
        val secrets = ArrayList<Int>()
        for (id in ids) when {
            DialogObject.isUserDialog(id) -> users.add(id)
            DialogObject.isChatDialog(id) -> chats.add(-id)
            isSecretDialog(id) -> secrets.add(DialogObject.getEncryptedChatId(id))
        }
        val encrypted = ArrayList<TLRPC.EncryptedChat>()
        val partners = HashMap<Int, Long>()
        if (secrets.isNotEmpty()) {
            // Compare partner IDs without reloading key material for already cached secret chats.
            val cursor = database.queryFinalized("SELECT uid, user FROM enc_chats WHERE uid IN (${secrets.joinToString(",")})")
            try {
                while (cursor.next()) partners[cursor.intValue(0)] = cursor.longValue(1)
            } finally { cursor.dispose() }
            val missing = secrets.filter { controller.getEncryptedChat(it) == null }
            if (missing.isNotEmpty()) storage.getEncryptedChatsInternal(missing.joinToString(","), encrypted, users)
            for (id in secrets) controller.getEncryptedChat(id)?.let { users.add(it.user_id) }
        }
        val savedUsers = ArrayList<TLRPC.User>()
        // Above 50 IDs getUsersInternal substitutes controller entries, hiding newer restrictions on disk.
        for (chunk in users.distinct().chunked(50)) storage.getUsersInternal(ArrayList(chunk), savedUsers)
        val groups = ArrayList<TLRPC.Chat>()
        if (chats.isNotEmpty()) storage.getChatsInternal(chats.joinToString(","), groups)
        val evidence = storedForumEvidence(database, ids)
        OfflineDialogBatch(dialogs, next, savedUsers.associateBy { it.id }, groups.associateBy { it.id }, encrypted, partners, evidence)
    }
}

/** Resolve on the main thread after checking the search revision. Never replace a live peer with a cached copy. */
internal fun resolveOfflineDialogs(
    request: OfflineDialogQuery, batch: OfflineDialogBatch, loaded: DialogRow? = null
): OfflineDialogPage {
    val account = request.account
    val instance = AccountInstance.getInstance(account.slot)
    val controller = instance.messagesController
    val dialogs = if (loaded == null) batch.dialogs else listOfNotNull(controller.dialogs_dict.get(loaded.id))
    if (dialogs.isEmpty()) return OfflineDialogPage(emptyList(), batch.next)
    fun permittedUser(user: TLRPC.User) = controller.getRestrictionReason(user.restriction_reason) == null
    fun permittedChat(chat: TLRPC.Chat) = offlineChatReadable(chat) &&
        controller.getRestrictionReason(chat.restriction_reason) == null && !(chat.scam && AdFreeController.isEnabled()) &&
        !ChatObject.isChatCollapsedInCommunity(account.slot, chat) && batch.chats[chat.linked_community_id]?.collapsed_in_dialogs != true
    controller.putUsers(batch.users.values.filterTo(ArrayList()) { controller.getUser(it.id) == null && permittedUser(it) }, true)
    controller.putChats(batch.chats.values.filterTo(ArrayList()) { controller.getChat(it.id) == null && permittedChat(it) }, true)
    controller.putEncryptedChats(batch.encrypted, true)
    val listBadges = DialogListBadges(instance, batch.storedEvidence)
    val filter = if (request.folderId > 0) controller.dialogFilters.firstOrNull { it.id == request.folderId } else null
    val allUnreadOnly = request.folderId == 0 && controller.isAllChatsUnreadOnly()
    val needle = request.text.trim().removePrefix("@")
    val rows = dialogs.mapNotNull { stored ->
        val id = stored.id
        if (!isSupportedDialogId(id) || controller.isNewsOnlyDialog(id)) return@mapNotNull null
        val dialog = controller.dialogs_dict.get(id) ?: stored
        val secret = isSecretDialog(id)
        val peerId = if (secret) {
            val encryptedId = DialogObject.getEncryptedChatId(id)
            offlineSecretUserId(controller.getEncryptedChat(encryptedId)?.user_id,
                batch.secretUsers[encryptedId], loaded != null) ?: return@mapNotNull null
        } else id
        val user = if (peerId > 0) controller.getUser(peerId) else null
        val chat = if (peerId < 0) controller.getChat(-peerId) else null
        val peer = user ?: chat ?: return@mapNotNull null
        val diskChat = chat?.let { batch.chats[it.id] }
        val diskUser = user?.let { batch.users[it.id] }
        if (chat != null && (!permittedChat(chat) || diskChat != null && !permittedChat(diskChat))) return@mapNotNull null
        if (user != null && (!permittedUser(user) || diskUser != null && !permittedUser(diskUser))) return@mapNotNull null
        val badges = listBadges.badges(dialog, chat)
        if (allUnreadOnly && !listBadges.isUnread(dialog)) return@mapNotNull null
        if (!offlineDialogInFolder(request.folderId, dialog.folder_id) {
            filter != null && listBadges.includes(filter, dialog)
        }) return@mapNotNull null
        val kind = when {
            id == account.userId -> PeerKind.Self
            chat == null -> PeerKind.User
            ChatObject.isChannelAndNotMegaGroup(chat) -> PeerKind.Channel
            else -> PeerKind.Group
        }
        val name = when {
            secret -> secretChatTitle(account.slot, id)
            kind == PeerKind.Self -> "收藏消息"
            else -> DialogObject.getDialogTitle(peer).orEmpty().ifBlank { return@mapNotNull null }
        }
        val aliases = if (chat != null) offlineChatUsernames(chat) else offlineUsernames(user ?: return@mapNotNull null)
        val preview = if (loaded == null) null else currentDialogPreview(account.slot,
            controller.dialogMessage.get(id)?.firstOrNull(), ignoredRestrictionReasonsForAccount(account.slot))
        if (!offlinePeerMatches(request.text, name, aliases, user, preview)) return@mapNotNull null
        // A disk-only click must survive a rename since the lookup, even if the old peer is still cached.
        if (loaded == null) {
            if (chat != null && (diskChat == null || diskChat !== chat &&
                !offlinePeerMatches(request.text, diskChat.title.orEmpty(), offlineChatUsernames(diskChat)))) return@mapNotNull null
            // A secret chat can be indexed by enc_chats.name before its partner has a users row.
            if (user != null && !secret && diskUser == null) return@mapNotNull null
            if (diskUser != null && diskUser !== user && !offlinePeerMatches(request.text,
                DialogObject.getDialogTitle(diskUser).orEmpty(), offlineUsernames(diskUser), diskUser)) return@mapNotNull null
        }
        val username = aliases.firstOrNull { it.contains(needle, ignoreCase = true) } ?: aliases.firstOrNull()
        val row = (loaded ?: DialogRow(id, name, 0, false)).copy(
            name = name, count = badges.unread, marked = dialog.unread_mark,
            preview = preview ?: if (secret) "私密聊天" else username?.let { "@$it" } ?: "本机会话",
            time = formatDialogTime(dialog.last_message_date), kind = kind, archived = dialog.folder_id == 1,
            mentions = badges.mentions, unreadReactions = badges.reactions, badgeUnit = badges.unit
        )
        row.takeIf { !request.unread || it.hasUnread }
    }
    return OfflineDialogPage(rows, batch.next)
}

internal fun nativeOfflineDialogSearch(account: DialogAccount, validRevision: () -> Boolean = { true }): OfflineDialogSearch {
    val chatNames = OfflineChatNames()
    fun current() = validRevision() && activeDialogSearchAccount(account)
    suspend fun load(
        request: OfflineDialogQuery, before: OfflineDialogCursor?, opening: Long? = null, loaded: DialogRow? = null
    ): OfflineDialogPage {
        check(request.account == account && current())
        val batch = readOfflineDialogs(request, before, chatNames, opening)
        currentCoroutineContext().ensureActive()
        check(current())
        return resolveOfflineDialogs(request, checkNotNull(batch), loaded)
    }
    return OfflineDialogSearch(account, ::current, recheck = { request, row ->
        load(request, null, row.id).rows.singleOrNull()
    }, recheckLoaded = { request, row ->
        load(request, null, row.id, row).rows.singleOrNull()
    }) { request, before -> load(request, before) }
}
