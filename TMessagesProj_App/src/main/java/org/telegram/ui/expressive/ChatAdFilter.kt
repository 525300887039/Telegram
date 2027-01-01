package org.telegram.ui.expressive

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.telegram.SQLite.SQLiteDatabase
import org.telegram.messenger.*
import org.telegram.tgnet.TLRPC

internal val HIDDEN_PAGE_NOTE: String get() = ExChat.messagesOnThisPageWereHidden

/** Goes up whenever other messages may be hidden than before. */
@Composable
internal fun rememberAdFilterRevision(accountSlot: Int): Int = rememberNotificationRevision(
    accountSlot, NotificationCenter.adFilterChanged, NotificationCenter.adFreeSettingsChanged
)

/** The same for a page that lists them, where it also matters what the rules have caught since. */
@Composable
internal fun rememberAdFilterLogRevision(accountSlot: Int): Int = rememberNotificationRevision(
    accountSlot, NotificationCenter.adFilterChanged, NotificationCenter.adFreeSettingsChanged, NotificationCenter.adFilterLogged
)

internal data class FilteredChatWindow(val visibleMessages: List<CachedMessage>, val hiddenCount: Int)

/** History is newest first. A gap precedes its carrier in reading order, including when that carrier disappears. */
internal fun filterVisibleChatMessages(
    messages: List<CachedMessage>, shouldHide: (List<CachedMessage>) -> Boolean
): FilteredChatWindow {
    val albums = messages.filter { (it.source?.grouped_id ?: 0L) != 0L }.groupBy { it.source!!.grouped_id }
    val hiddenAlbums = albums.filterValues(shouldHide).keys
    val visible = ArrayList<CachedMessage>(messages.size)
    for (message in messages) {
        val group = message.source?.grouped_id ?: 0L
        val hidden = if (group == 0L) shouldHide(listOf(message)) else group in hiddenAlbums
        if (!hidden) visible.add(message)
        else if (message.olderGap && visible.isNotEmpty()) visible[visible.lastIndex] = visible.last().copy(olderGap = true)
    }
    return FilteredChatWindow(if (visible.size == messages.size) messages else visible, messages.size - visible.size)
}

private fun CachedMessage.adSource(): TLRPC.Message = source ?: TLRPC.TL_message().also { it.id = id }

@Suppress("UNUSED_PARAMETER")
internal fun filterVisibleChatMessages(key: ChatKey, messages: List<CachedMessage>, filterRevision: Int): FilteredChatWindow {
    if (!SharedConfig.localAdFilterEnabled || messages.isEmpty()) return FilteredChatWindow(messages, 0)
    val filter = LocalAdFilter.getInstance(key.account.slot)
    val summary = filter.summary
    if (summary.enabledRuleCount == 0 && summary.hiddenCount == 0) return FilteredChatWindow(messages, 0)
    return filterVisibleChatMessages(messages) { group -> filter.shouldHide(key.dialogId, group.map { it.adSource() }) }
}

/** Whoever has seen the newest message in view is done with the hidden ones behind it as well. The one that was seen can be hidden by now. */
internal fun resolveEffectiveReadTarget(
    rawMessages: List<CachedMessage>, visibleMessages: List<CachedMessage>, seenVisible: CachedMessage?,
    hasNewer: Boolean, secret: Boolean
): CachedMessage? {
    if (hasNewer) return seenVisible
    val newest = visibleMessages.newestReadable(secret)
    val seenAll = newest == null || seenVisible != null && !isNewerMessage(newest.id, seenVisible.id, secret)
    return if (seenAll) rawMessages.newestReadable(secret) else seenVisible
}

internal fun adAwareAnchorIndex(id: Int, raw: List<CachedMessage>, items: List<ChatDisplayItem>): Int {
    if (id == 0) return -1
    val exact = items.indexOfFirst { it.containsMessage(id) }
    if (exact >= 0) return exact
    val anchor = raw.indexOfFirst { it.id == id }
    if (anchor < 0) return -1
    val indices = buildMap { items.forEachIndexed { i, item -> item.messages.forEach { put(it.id, i) } } }
    for (distance in 1 until raw.size) {
        indices[raw.getOrNull(anchor - distance)?.id]?.let { return it }
        indices[raw.getOrNull(anchor + distance)?.id]?.let { return it }
    }
    return 0
}

@Composable
internal fun rememberVisibleChatMessages(target: ChatKey, messages: List<CachedMessage>): List<CachedMessage> {
    val revision = rememberAdFilterRevision(target.account.slot)
    return remember(target, messages, revision) { filterVisibleChatMessages(target, messages, revision).visibleMessages }
}

/**
 * Counts the pages that brought nothing to show, because the filter hides all of their messages. The list goes on to the next
 * one at once, but not through thousands of them without being asked.
 */
internal class HiddenPages(private val most: Int = 10) {
    private var loaded = 0
    private var shown = 0
    private var inARow = 0

    /** Whether to go on from here. The same place counts once. */
    fun goOn(loadedNow: Int, shownNow: Int): Boolean {
        if (shownNow != shown) inARow = 0 else if (loadedNow != loaded) inARow++
        loaded = loadedNow
        shown = shownNow
        return inARow < most
    }

    fun askedForMore() { inARow = 0 }
}

/** The message [id] of [messages], if it is hidden as an ad. */
internal fun hiddenAd(key: ChatKey, messages: List<CachedMessage>, id: Int): TLRPC.Message? {
    val source = messages.firstOrNull { it.id == id && !it.gone }?.adSource() ?: return null
    val album = if (source.grouped_id == 0L) listOf(source) else messages.mapNotNull { it.source }.filter { it.grouped_id == source.grouped_id }
    return source.takeIf { LocalAdFilter.getInstance(key.account.slot).shouldHide(key.dialogId, album) }
}

/** The same for a message that is only in the cache. */
internal suspend fun storedHiddenAd(key: ChatKey, id: Int): TLRPC.Message? = readStorage(key, null) { database ->
    val spec = cachedMessagesSqlSpec(key)
    val cursor = database.queryFinalized("SELECT data FROM ${spec.replyTable} WHERE ${spec.replyScope} AND mid = ?", *(spec.replyArgsPrefix + id).toTypedArray())
    val source = try { if (cursor.next()) cursor.message(0) else null } finally { cursor.dispose() }
    source?.run {
        this.id = id
        dialog_id = key.dialogId
        takeIf { isHiddenAd(database, key, it) }
    }
}

/** Looks at the rest of an album as well: the caption can be on any part of it. Storage queue only. */
internal fun isHiddenAd(database: SQLiteDatabase, key: ChatKey, source: TLRPC.Message): Boolean {
    val filter = LocalAdFilter.getInstance(key.account.slot)
    val album = arrayListOf(source)
    if (source.grouped_id != 0L && filter.summary.enabledRuleCount > 0) {
        val others = database.queryFinalized("SELECT data FROM messages_v2 WHERE uid = ? AND group_id = ? AND mid != ? LIMIT 10", key.dialogId, source.grouped_id, source.id)
        try { while (others.next()) others.message(0)?.let(album::add) } finally { others.dispose() }
    }
    return filter.shouldHide(key.dialogId, album)
}

/** Somebody went to a message that is hidden: a tap brings it back. */
@Composable
internal fun HiddenAdNote(target: ChatKey, screen: ChatScreenState, onShown: (Int) -> Unit) {
    val scope = rememberCoroutineScope()
    val hidden = screen.hiddenAd ?: return
    ChatNote(ExChat.thisMessageWasHiddenAsAn, failed = false, action = ExChat.show, onAction = {
        screen.hiddenAd = null
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    check(target.account.isCurrent())
                    LocalAdFilter.getInstance(target.account.slot).allowBlockedMessage(target.dialogId, hidden.id, hidden.grouped_id)
                }
                onShown(hidden.id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                screen.actionError = failureText(failure, ExChat.couldnTRestore)
            }
        }
    }) { screen.hiddenAd = null }
}

internal fun adDialogTitle(slot: Int, dialogId: Long): String = when {
    dialogId == 0L -> ExChat.allChats
    isSecretDialog(dialogId) -> secretChatTitle(slot, dialogId)
    else -> DialogObject.getName(slot, dialogId).orEmpty().ifBlank { ExCommon.chat(dialogId) }
}

internal fun adRuleKind(kind: Int) = when (kind) {
    AdFilterMatcher.KIND_HASHTAG -> ExChat.tag
    AdFilterMatcher.KIND_LINK_TARGET -> ExChat.link
    AdFilterMatcher.KIND_MENTION -> ExChat.username
    AdFilterMatcher.KIND_FORWARD_FROM -> ExChat.forwardSource
    AdFilterMatcher.KIND_VIA_BOT -> ExChat.bot
    AdFilterMatcher.KIND_SENDER -> ExChat.sender
    AdFilterMatcher.KIND_TEXT_SIMILAR -> ExChat.similarText
    else -> ExSettings.keyword
}

/** What a rule goes by, in words that say it without a heading. A name or a part of a text does not say what about it counts. */
internal fun adRuleName(kind: Int, label: String): String = when (kind) {
    AdFilterMatcher.KIND_FORWARD_FROM, AdFilterMatcher.KIND_VIA_BOT, AdFilterMatcher.KIND_SENDER, AdFilterMatcher.KIND_TEXT_SIMILAR -> "${adRuleKind(kind)} ${label}"
    else -> label
}

private fun suggestedRules(key: ChatKey, rows: List<CachedMessage>, visible: List<CachedMessage>): List<AdFilterMatcher.Candidate> {
    val slot = key.account.slot
    val chat = if (key.dialogId < 0) MessagesController.getInstance(slot).getChat(-key.dialogId) else null
    val marked = rows.mapTo(HashSet()) { it.id }
    val others = visible.asSequence().filter { it.id !in marked }.mapNotNull { it.source?.message }.filter { it.isNotBlank() }
        .take(100).map(AdFilterMatcher::textRuns).toList()
    // A batch can contain several unrelated ads. A similar-text rule belongs to one post or album only.
    return rows.groupBy { row -> row.source?.grouped_id?.takeIf { it != 0L } ?: row.id }.values.flatMap { ad ->
        val caption = ad.caption()
        AdFilterMatcher.extractCandidates(key.dialogId, ad.map { it.adSource() }, chat, others).map { rule ->
            // The rule holds the number of somebody. The message can have a name for them where the app has none.
            fun named(shown: String) = rule.withLabel(DialogObject.getName(slot, rule.pattern.toLong()).orEmpty().ifBlank { shown }.ifBlank { ExDialogs.nameNotLoaded })
            when (rule.kind) {
                AdFilterMatcher.KIND_FORWARD_FROM -> named(caption.forwarded)
                AdFilterMatcher.KIND_VIA_BOT -> named("")
                AdFilterMatcher.KIND_SENDER -> named(caption.sender)
                AdFilterMatcher.KIND_TEXT_SIMILAR -> rule.withLabel(caption.preview.replace(BLANKS, " ").trim().take(16) + "…")
                else -> rule
            }
        }
    }.distinctBy { it.kind to it.pattern }
}

private val BLANKS = Regex("\\s+")

private fun List<CachedMessage>.caption(): CachedMessage = firstOrNull { !it.source?.message.isNullOrBlank() } ?: first()

@Composable
internal fun MarkAdDialog(target: ChatKey, screen: ChatScreenState, visible: List<CachedMessage>) {
    val rows = screen.markAdTarget ?: return
    val messages = remember(rows) { rows.map { it.adSource() } }
    val candidates = remember(target, rows) { suggestedRules(target, rows, visible) }
    var selected by remember(rows) { mutableStateOf(emptySet<AdFilterMatcher.Candidate>()) }
    var keyword by remember(rows) { mutableStateOf("") }
    var global by remember(rows) { mutableStateOf(false) }
    var busy by remember(rows) { mutableStateOf(false) }
    var error by remember(rows) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val secret = isSecretDialog(target.dialogId)
    val valid = keyword.isBlank() || AdFilterMatcher.foldForKeyword(keyword).trim().length >= 2
    val album = messages.first().grouped_id != 0L && messages.all { it.grouped_id == messages.first().grouped_id }
    fun submit() {
        if (busy || !valid) return
        busy = true
        val slot = target.account.slot
        val title = adDialogTitle(slot, target.dialogId)
        val dialog = if (global) 0L else target.dialogId
        val rules = selected.mapTo(ArrayList()) { it.toRuleDraft(dialog) }
        if (keyword.isNotBlank()) rules.add(AdFilterMatcher.RuleDraft(dialog, AdFilterMatcher.KIND_KEYWORD, keyword.trim(), keyword.trim()))
        scope.launch {
            try {
                val added = withContext(Dispatchers.IO) {
                    val filter = LocalAdFilter.getInstance(slot)
                    check(target.account.isCurrent())
                    filter.markAsAd(target.dialogId, title, secret, messages, rules)
                }
                screen.markAdTarget = null
                screen.actionError = null
                screen.feedback = when {
                    !SharedConfig.localAdFilterEnabled -> ExChat.markedWillBeHiddenOnceAd
                    added == 0 -> ExChat.hiddenAd
                    else -> ExChat.adHiddenAndFilterRulesAdded(added)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failureText(failure, ExChat.couldnTSaveMark)
                busy = false
            }
        }
    }
    AskDialog(
        if (rows.size == 1 || album) ExChat.markAsAdHide else ExChat.markMessagesAsAds(rows.size), ExChat.hide,
        onAction = ::submit, onDismiss = { if (!busy) screen.markAdTarget = null }, dangerous = true, enabled = !busy && valid, typing = true
    ) {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(if (secret) ExSettings.secretChatMessages else rows.caption().preview, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(ExChat.alsoAutoBlockSimilarAdsIn, style = MaterialTheme.typography.titleSmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                candidates.forEach { rule ->
                    FilterChip(rule in selected, { selected = if (rule in selected) selected - rule else selected + rule },
                        label = { Text(adRuleName(rule.kind, rule.displayLabel), maxLines = 2, overflow = TextOverflow.Ellipsis) })
                }
            }
            OutlinedTextField(keyword, { keyword = it }, Modifier.fillMaxWidth(), singleLine = true, isError = !valid,
                label = { Text(ExChat.customKeywordOptional) })
            if (!valid) Text(ExChat.enterAtLeast2Characters, color = MaterialTheme.colorScheme.error)
            if (selected.isNotEmpty() || keyword.isNotBlank()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ChoiceChip(ExChat.thisChatOnly, !global) { global = false }
                    ChoiceChip(ExChat.allChats, global) { global = true }
                }
                if (secret) Text(ExChat.selectedRulesAreSavedLocallyWithout, style = MaterialTheme.typography.bodySmall)
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
}

internal data class AdPreview(val text: String = ExChat.hiddenAd, val date: Int? = null, val senderPrefix: String = "")

/**
 * What the chat list says of a chat whose last message is an ad. Cache and pending requests are owned by the main thread.
 * A result cannot cross a login or a rule edit.
 */
internal object DialogPreviewFallbackStore {
    private data class Chat(val account: DialogAccount, val dialogId: Long)
    private data class Key(val chat: Chat, val mid: Int, val filterRevision: Int)
    private val cache = LinkedHashMap<Key, AdPreview>()
    private val pending = mutableSetOf<Key>()
    /** The message that the list showed last. It stays there while the one that follows it is looked for. */
    private val shown = HashMap<Chat, TLRPC.Message>()
    var revision by mutableIntStateOf(0)
        private set

    fun clear() {
        cache.clear()
        pending.clear()
        shown.clear()
        revision++
    }

    fun lookup(account: DialogAccount, dialogId: Long, rows: List<MessageObject>?, ignored: Set<String>): AdPreview? {
        if (!SharedConfig.localAdFilterEnabled || rows.isNullOrEmpty()) return null
        val filter = LocalAdFilter.getInstance(account.slot)
        val chat = Chat(account, dialogId)
        if (!filter.shouldHideGroup(dialogId, rows)) {
            shown[chat] = rows.first().messageOwner
            return null
        }
        val key = Key(chat, rows.first().id, filter.revision)
        cache[key]?.let { return it }
        if (pending.add(key)) {
            val storage = MessagesStorage.getInstance(account.slot)
            val topIds = rows.mapTo(HashSet()) { it.id }
            val topGroup = rows.first().messageOwner.grouped_id
            if (!storage.storageQueue.postRunnable({
                val latest = runCatching { if (account.isCurrent()) scan(storage, chat, topIds, topGroup, filter) else null }.onFailure { FileLog.e(it) }.getOrNull()
                val preview = latest?.let { preview(chat, it, ignored) } ?: AdPreview()
                AndroidUtilities.runOnUIThread {
                    if (pending.remove(key) && account.isCurrent() && key.filterRevision == filter.revision) {
                        cache[key] = preview
                        if (cache.size > 512) cache.remove(cache.keys.first())
                        if (latest == null) shown.remove(chat) else shown[chat] = latest
                        revision++
                    }
                }
            })) pending.remove(key)
        }
        return shown[chat]?.takeIf { !filter.shouldHide(dialogId, it) }?.let { preview(chat, it, ignored) } ?: AdPreview("")
    }

    private fun scan(storage: MessagesStorage, chat: Chat, topIds: Set<Int>, topGroup: Long, filter: LocalAdFilter): TLRPC.Message? {
        val order = if (isSecretDialog(chat.dialogId)) "ASC" else "DESC"
        val cursor = storage.database.queryFinalized("SELECT mid, data, date FROM messages_v2 WHERE uid = ? ORDER BY date DESC, mid ${order} LIMIT 30", chat.dialogId)
        val rows = ArrayList<TLRPC.Message>()
        try {
            while (cursor.next()) {
                val mid = cursor.intValue(0)
                if (mid in topIds) continue
                val row = cursor.message(1) ?: continue
                if (row is TLRPC.TL_messageEmpty || topGroup != 0L && row.grouped_id == topGroup) continue
                row.id = mid
                row.date = cursor.intValue(2)
                row.dialog_id = chat.dialogId
                rows.add(row)
            }
        } finally { cursor.dispose() }
        val hidden = filter.hiddenInBatch(chat.dialogId, rows, false)
        return rows.firstOrNull { it !in hidden }
    }

    private fun preview(from: Chat, latest: TLRPC.Message, ignored: Set<String>): AdPreview {
        val slot = from.account.slot
        val controller = MessagesController.getInstance(slot)
        val chat = if (from.dialogId < 0) controller.getChat(-from.dialogId) else null
        val prefix = when {
            chat == null || ChatObject.isChannelAndNotMegaGroup(chat) || latest.action != null -> ""
            latest.out -> Ex.you
            else -> controller.getUser(DialogObject.getPeerDialogId(latest.from_id))?.let { UserObject.getFirstName(it) }.orEmpty()
        }
        val text = if (latest is TLRPC.TL_messageService) serviceMessageText(slot, latest) else formatDialogPreview(latest, ignored)
        return AdPreview(text, latest.date, prefix)
    }
}
