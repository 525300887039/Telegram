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
import org.telegram.messenger.*
import org.telegram.tgnet.TLRPC

internal const val HIDDEN_JUMP_NOTE = "该消息已被广告过滤隐藏，可在「设置 › 外观与聊天 › 广告过滤管理」中恢复"
internal const val HIDDEN_PAGE_NOTE = "本页消息已作为广告隐藏，可在「设置 › 外观与聊天 › 广告过滤管理」中恢复"

@Composable
internal fun rememberAdFilterRevision(accountSlot: Int): Int = rememberNotificationRevision(
    accountSlot, NotificationCenter.adFilterChanged, NotificationCenter.adFreeSettingsChanged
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

internal fun resolveEffectiveReadTarget(
    rawMessages: List<CachedMessage>, visibleMessages: List<CachedMessage>, seenVisible: CachedMessage?,
    hasNewer: Boolean, secret: Boolean
): CachedMessage? {
    if (!hasNewer && (visibleMessages.isEmpty() || seenVisible != null && seenVisible.id == visibleMessages.newestReadable(secret)?.id)) {
        return rawMessages.newestReadable(secret)
    }
    return seenVisible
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

/** The ordinary edge prefetcher needs a visible row. Limit attempts here, even if a page never makes progress. */
@Composable
internal fun HiddenPageEffect(target: ChatKey, oldest: Int?, ready: Boolean, onOlder: () -> Unit) {
    var attempts by remember(target) { mutableIntStateOf(0) }
    val request by rememberUpdatedState(onOlder)
    LaunchedEffect(target, oldest, ready) {
        if (oldest == null) attempts = 0
        else if (ready && attempts < 3) {
            attempts++
            request()
        }
    }
}

internal fun adDialogTitle(slot: Int, dialogId: Long): String = when {
    dialogId == 0L -> "全局"
    isSecretDialog(dialogId) -> secretChatTitle(slot, dialogId)
    else -> DialogObject.getName(slot, dialogId).orEmpty().ifBlank { "会话 $dialogId" }
}

private fun suggestedRules(key: ChatKey, messages: List<TLRPC.Message>): List<AdFilterMatcher.Candidate> {
    val chat = if (key.dialogId < 0) MessagesController.getInstance(key.account.slot).getChat(-key.dialogId) else null
    // A batch can contain several unrelated ads. A similar-text rule belongs to one post or album only.
    return messages.groupBy { it.grouped_id.takeIf { id -> id != 0L } ?: it.id }.values
        .flatMap { AdFilterMatcher.extractCandidates(key.dialogId, it, chat) }
        .distinctBy { it.kind to it.pattern }
}

@Composable
internal fun MarkAdDialog(target: ChatKey, screen: ChatScreenState) {
    val rows = screen.markAdTarget ?: return
    val messages = remember(rows) { rows.map { it.adSource() } }
    val candidates = remember(target, rows) { suggestedRules(target, messages) }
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
                    !SharedConfig.localAdFilterEnabled -> "已标记，启用广告过滤后隐藏"
                    added == 0 -> "已隐藏广告"
                    else -> "已隐藏广告，并新增 $added 条拦截规则"
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failureText(failure, "未能保存标记")
                busy = false
            }
        }
    }
    AskDialog(
        if (rows.size == 1 || album) "标记为广告并隐藏" else "标记 ${rows.size} 条消息为广告", "隐藏",
        onAction = ::submit, onDismiss = { if (!busy) screen.markAdTarget = null }, dangerous = true, enabled = !busy && valid
    ) {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val caption = rows.firstOrNull { !it.source?.message.isNullOrBlank() } ?: rows.first()
            Text(if (secret) "私密聊天消息" else caption.preview, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text("同时自动拦截以后的同类广告（可选）", style = MaterialTheme.typography.titleSmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                candidates.forEach { rule ->
                    FilterChip(rule in selected, { selected = if (rule in selected) selected - rule else selected + rule },
                        label = { Text(rule.displayLabel, maxLines = 2, overflow = TextOverflow.Ellipsis) })
                }
            }
            OutlinedTextField(keyword, { keyword = it }, Modifier.fillMaxWidth(), singleLine = true, isError = !valid,
                label = { Text("自定义关键词（可选）") })
            if (!valid) Text("请输入至少两个字符", color = MaterialTheme.colorScheme.error)
            if (selected.isNotEmpty() || keyword.isNotBlank()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ChoiceChip("仅本会话", !global) { global = false }
                    ChoiceChip("所有会话", global) { global = true }
                }
                if (secret) Text("所选规则将保存在本机，不保存消息预览。", style = MaterialTheme.typography.bodySmall)
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
}

internal data class AdPreview(val text: String = "已隐藏广告", val date: Int? = null, val senderPrefix: String = "")

/** Cache and pending requests are owned by the main thread. A result cannot cross a login or a rule edit. */
internal object DialogPreviewFallbackStore {
    private data class Key(val account: DialogAccount, val dialogId: Long, val mid: Int, val filterRevision: Int)
    private val cache = LinkedHashMap<Key, AdPreview>()
    private val pending = mutableSetOf<Key>()
    var revision by mutableIntStateOf(0)
        private set

    fun clear() {
        cache.clear()
        pending.clear()
        revision++
    }

    fun lookup(account: DialogAccount, dialogId: Long, rows: List<MessageObject>?, ignored: Set<String>): AdPreview? {
        if (!SharedConfig.localAdFilterEnabled || rows.isNullOrEmpty()) return null
        val filter = LocalAdFilter.getInstance(account.slot)
        if (!filter.shouldHideGroup(dialogId, rows)) return null
        val key = Key(account, dialogId, rows.first().id, filter.revision)
        cache[key]?.let { return it }
        if (pending.add(key)) {
            val storage = MessagesStorage.getInstance(account.slot)
            val topIds = rows.mapTo(HashSet()) { it.id }
            val topGroup = rows.first().messageOwner.grouped_id
            if (!storage.storageQueue.postRunnable({
                val preview = runCatching {
                    if (account.isCurrent()) scan(storage, key, topIds, topGroup, ignored, filter) else null
                }.onFailure { FileLog.e(it) }.getOrNull() ?: AdPreview()
                AndroidUtilities.runOnUIThread {
                    if (pending.remove(key) && account.isCurrent() && key.filterRevision == filter.revision) {
                        cache[key] = preview
                        if (cache.size > 512) cache.remove(cache.keys.first())
                        revision++
                    }
                }
            })) pending.remove(key)
        }
        return AdPreview()
    }

    private fun scan(storage: MessagesStorage, key: Key, topIds: Set<Int>, topGroup: Long, ignored: Set<String>, filter: LocalAdFilter): AdPreview? {
        val order = if (isSecretDialog(key.dialogId)) "ASC" else "DESC"
        val cursor = storage.database.queryFinalized("SELECT mid, data, date FROM messages_v2 WHERE uid = ? ORDER BY date DESC, mid $order LIMIT 30", key.dialogId)
        val rows = ArrayList<TLRPC.Message>()
        try {
            while (cursor.next()) {
                val mid = cursor.intValue(0)
                if (mid in topIds) continue
                val row = cursor.message(1) ?: continue
                if (row is TLRPC.TL_messageEmpty || topGroup != 0L && row.grouped_id == topGroup) continue
                row.id = mid
                row.date = cursor.intValue(2)
                row.dialog_id = key.dialogId
                rows.add(row)
            }
        } finally { cursor.dispose() }
        val hidden = filter.hiddenInBatch(key.dialogId, rows, false)
        val latest = rows.firstOrNull { it !in hidden } ?: return null
        val slot = key.account.slot
        val controller = MessagesController.getInstance(slot)
        val chat = if (key.dialogId < 0) controller.getChat(-key.dialogId) else null
        val prefix = when {
            chat == null || ChatObject.isChannelAndNotMegaGroup(chat) || latest.action != null -> ""
            latest.out -> Ex.you
            else -> controller.getUser(DialogObject.getPeerDialogId(latest.from_id))?.let { UserObject.getFirstName(it) }.orEmpty()
        }
        val text = if (latest is TLRPC.TL_messageService) serviceMessageText(slot, latest) else formatDialogPreview(latest, ignored)
        return AdPreview(text, latest.date, prefix)
    }
}
