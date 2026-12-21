package org.telegram.ui.expressive

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.telegram.messenger.*
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.TLRPC
import java.util.Calendar
import java.util.TimeZone

// ---------------------------------------------------------------------------------------------
// P2-B5 pure helpers (unit-tested)
// ---------------------------------------------------------------------------------------------

/** A hit keeps its sender id so a name shared by several people can still be filtered precisely. */
internal data class CloudSearchHit(
    val id: Int, val date: Int, val preview: String, val sender: String = "", val senderId: Long = 0L
)

/** The match that a step from row [from] leads to, around the end if need be. [matches] are rows, newest first. */
internal fun nextSearchMatch(matches: List<Int>, from: Int, older: Boolean): Int =
    if (older) matches.firstOrNull { it > from } ?: matches.first() else matches.lastOrNull { it < from } ?: matches.last()

/** Steps a search cursor; results are newest-first, so "older" moves forward. Clamps instead of wrapping. */
internal fun stepCloudCursor(cursor: Int, size: Int, older: Boolean): Int {
    if (size <= 0) return 0
    val next = if (older) cursor + 1 else cursor - 1
    return next.coerceIn(0, size - 1)
}

/** Normalises a text selection into a quote range inside [text]; null when nothing usable is selected. */
internal fun normalizeQuoteRange(text: String, start: Int, end: Int): IntRange? {
    val s = minOf(start, end).coerceIn(0, text.length)
    val e = maxOf(start, end).coerceIn(0, text.length)
    if (e <= s) return null
    // Trim surrounding whitespace so the quote matches what the server stores.
    var a = s
    var b = e
    while (a < b && text[a].isWhitespace()) a++
    while (b > a && text[b - 1].isWhitespace()) b--
    if (b <= a) return null
    if (b - a > 1024) b = a + 1024
    return a until b
}

/** Combines a picked local date and time into an epoch second for scheduling. */
internal fun scheduleEpochFromLocal(year: Int, month0: Int, day: Int, hour: Int, minute: Int, tz: TimeZone = TimeZone.getDefault()): Int {
    val cal = Calendar.getInstance(tz).apply {
        clear()
        set(year, month0, day, hour, minute, 0)
    }
    return (cal.timeInMillis / 1000L).toInt()
}

private val VARIATION_SELECTOR = Char(0xFE0F).toString()

/** A selectable reaction: plain emoji, named as Telegram names it, or a custom-emoji document. */
internal data class ReactionOption(val emoji: String = "", val documentId: Long = 0L) {
    val isCustom: Boolean get() = documentId != 0L
    /** For plain text; where there is room for a picture, [ReactionText] draws it. A single symbol needs the selector to get its colors. */
    val label: String get() = if (isCustom) CUSTOM_EMOJI_FALLBACK else if (emoji.length == 1) emoji + VARIATION_SELECTOR else emoji
    fun toTl(): TLRPC.Reaction =
        if (isCustom) TLRPC.TL_reactionCustomEmoji().apply { document_id = documentId }
        else TLRPC.TL_reactionEmoji().apply { emoticon = emoji }

    companion object {
        fun fromTl(r: TLRPC.Reaction?): ReactionOption? = when (r) {
            is TLRPC.TL_reactionEmoji -> r.emoticon?.replace(VARIATION_SELECTOR, "")?.takeIf { it.isNotBlank() }?.let { ReactionOption(emoji = it) }
            is TLRPC.TL_reactionCustomEmoji -> ReactionOption(documentId = r.document_id)
            else -> null
        }
    }
}

/** Toggles [option] in [current], dropping the oldest pick when exceeding [max] (server keeps the newest). */
internal fun toggleReactionSelection(current: List<ReactionOption>, option: ReactionOption, max: Int): List<ReactionOption> {
    if (option in current) return current - option
    val limit = max.coerceAtLeast(1)
    val next = current + option
    return if (next.size > limit) next.takeLast(limit) else next
}

internal data class ForwardOptions(
    val hideSender: Boolean = false,
    val hideCaptions: Boolean = false,
    val silent: Boolean = false,
    val comment: String = ""
)

internal enum class PinScope { Self, Private, Group, Channel }

/** The sticker set a sticker message belongs to (from TL_documentAttributeSticker), if any. */
internal fun stickerSetOfMessage(source: TLRPC.Message?): TLRPC.InputStickerSet? {
    val doc = (source?.media as? TLRPC.TL_messageMediaDocument)?.document ?: return null
    val set = doc.attributes.orEmpty().firstNotNullOfOrNull { (it as? TLRPC.TL_documentAttributeSticker)?.stickerset } ?: return null
    return when (set) {
        is TLRPC.TL_inputStickerSetID, is TLRPC.TL_inputStickerSetShortName -> set
        else -> null
    }
}

/** The quoted fragment for a draft when its quote still belongs to the current reply target. */
internal fun draftQuoteText(draft: LocalChatDraft, sourceText: String?): String? {
    if (draft.replyId == 0 || draft.quoteReplyId != draft.replyId) return null
    val text = sourceText ?: return null
    if (draft.quoteStart < 0 || draft.quoteEnd > text.length || draft.quoteEnd <= draft.quoteStart) return null
    return text.substring(draft.quoteStart, draft.quoteEnd)
}

// ---------------------------------------------------------------------------------------------
// Native lookups
// ---------------------------------------------------------------------------------------------

/** Build the actual generated TL method. Both a forum topic and a discussion thread have a top message. */
internal fun chatSearchMethod(
    request: ChatSearchRequest,
    dialog: TLRPC.InputPeer,
    sender: TLRPC.InputPeer?
): TLRPC.TL_messages_search {
    val key = request.key
    check(!isSecretDialog(key.dialogId)) { "私密聊天仅支持本机搜索。" }
    check(key.topicId in 0L..Int.MAX_VALUE.toLong() && (!key.isCommentThread || key.topicId > 0)) { "话题地址无效。" }
    check(dialog !is TLRPC.TL_inputPeerEmpty) { "会话地址尚未加载。" }
    check((request.filters.sender == null) == (sender == null) && sender !is TLRPC.TL_inputPeerEmpty) { "发送人资料尚未加载。" }
    return TLRPC.TL_messages_search().apply {
        peer = dialog
        q = request.query.trim()
        filter = if (request.pinnedOnly) TLRPC.TL_inputMessagesFilterPinned() else TLRPC.TL_inputMessagesFilterEmpty()
        offset_id = request.offsetId
        limit = request.limit
        saved_reaction = null // The TL writer sets flag 3 for any non-null vector, even an empty one.
        if (sender != null) {
            from_id = sender
            flags = flags or 1
        }
        if (key.topicId != 0L) {
            top_msg_id = key.topicId.toInt()
            flags = flags or 2
        }
        request.filters.day?.let { day ->
            // messages.search uses strict bounds. Recheck the half-open local day when merging results.
            min_date = (day.start - 1).coerceAtLeast(0)
            max_date = day.endExclusive
        }
    }
}

internal fun inChatSearchScope(key: ChatKey, message: TLRPC.Message): Boolean {
    if (message.id <= 0 || message is TLRPC.TL_messageEmpty) return false
    val peer = DialogObject.getPeerDialogId(message.peer_id)
    val incoming = peer == key.account.userId && !message.out && key.dialogId > 0L &&
        DialogObject.getPeerDialogId(message.from_id) == key.dialogId
    if (peer != key.dialogId && !incoming) return false
    if (key.topicId == 0L) return !key.isCommentThread
    if (!key.isCommentThread) {
        return MessageObject.getTopicId(key.account.slot, message, MessagesStorage.FORUM_TYPE_CHAT) == key.topicId
    }
    val reply = message.reply_to ?: return false
    if (reply.reply_to_top_id != 0) return reply.reply_to_top_id.toLong() == key.topicId
    val rootPeer = DialogObject.getPeerDialogId(reply.reply_to_peer_id)
    return (rootPeer == 0L || rootPeer == key.dialogId) && reply.reply_to_msg_id.toLong() == key.topicId
}

private suspend fun fetchChatSearch(request: ChatSearchRequest): TLRPC.messages_Messages {
    val key = request.key
    check(!isSecretDialog(key.dialogId)) { "私密聊天仅支持本机搜索。" }
    fun checkCurrent() = check(permissionIdentityValid(key)) { "账号或锁定状态已变化，请重新打开会话。" }
    checkCurrent()
    val slot = key.account.slot
    check(ConnectionsManager.getInstance(slot).connectionState != ConnectionsManager.ConnectionStateWaitingForNetwork) {
        "当前没有网络，请联网后重试。"
    }
    val controller = MessagesController.getInstance(slot)
    val peer = controller.getInputPeer(key.dialogId) ?: error("会话地址尚未加载。")
    val sender = request.filters.sender?.let { controller.getInputPeer(it.id) }
    val method = chatSearchMethod(request, peer, sender)
    val res = sendTimedExpressiveRpc(slot, method, "网络超时，请重试。") as? TLRPC.messages_Messages
        ?: error("搜索结果格式异常。")
    currentCoroutineContext().ensureActive()
    checkCurrent()
    check(res !is TLRPC.TL_messages_messagesNotModified) { "未收到搜索结果，请重试。" }
    controller.putUsers(res.users, false)
    controller.putChats(ArrayList(res.chats.filter { it !is TLRPC.TL_community }), false)
    return res
}

internal suspend fun nativeChatSearchPage(request: ChatSearchRequest): ChatSearchPage {
    val result = fetchChatSearch(request)
    val key = request.key
    val controller = MessagesController.getInstance(key.account.slot)
    val ignored = ignoredRestrictionReasonsForAccount(key.account.slot)
    val hits = result.messages.mapNotNull { message ->
        if (!inChatSearchScope(key, message)) return@mapNotNull null
        val from = searchSenderId(key, DialogObject.getPeerDialogId(message.from_id), message.out, message.post)
        if (!request.filters.accepts(message.date, from)) return@mapNotNull null
        val name = when {
            from == key.account.userId -> "我"
            from > 0 -> DialogObject.getDialogTitle(controller.getUser(from))
            from < 0 -> DialogObject.getDialogTitle(controller.getChat(-from))
            else -> ""
        }
        val row = cachedMessage(message, message.id, message.date, message.out, message.ttl_period, ignored)
        CloudSearchHit(message.id, message.date, row.preview.replace('\n', ' ').take(160), name, from)
    }
    val total = when {
        result.inexact -> null
        result.count > 0 -> result.count
        result is TLRPC.TL_messages_messages -> result.messages.size
        else -> null
    }
    return ChatSearchPage(hits, result.messages.map { it.id }, total)
}

internal suspend fun nativeCloudSearch(key: ChatKey, query: String, pinnedOnly: Boolean = false, offsetId: Int = 0, limit: Int = 50): List<CloudSearchHit> =
    nativeChatSearchPage(ChatSearchRequest(key, query, pinnedOnly = pinnedOnly, offsetId = offsetId, limit = limit)).hits

/** The pin summary consumes TL messages directly, with the same scope as the full list. */
internal suspend fun nativeSearchMessages(key: ChatKey, query: String, pinnedOnly: Boolean, offsetId: Int = 0, limit: Int): TLRPC.messages_Messages {
    val answer = fetchChatSearch(ChatSearchRequest(key, query, pinnedOnly = pinnedOnly, offsetId = offsetId, limit = limit))
    answer.messages = ArrayList(answer.messages.filter { inChatSearchScope(key, it) })
    return answer
}

internal fun nativePinScope(key: ChatKey): PinScope {
    if (key.dialogId == key.account.userId) return PinScope.Self
    if (key.dialogId > 0) return PinScope.Private
    val chat = MessagesController.getInstance(key.account.slot).getChat(-key.dialogId)
    return if (chat != null && ChatObject.isChannelAndNotMegaGroup(chat)) PinScope.Channel else PinScope.Group
}

/** The reactions that this account can use in the chat: emoji, and custom emoji where those are allowed. */
internal fun nativeAvailableReactions(key: ChatKey): List<ReactionOption> {
    val slot = key.account.slot
    val controller = MessagesController.getInstance(slot)
    val media = MediaDataController.getInstance(slot)
    val premium = UserConfig.getInstance(slot).isPremium
    val (usable, refused) = media.reactionsList.orEmpty().filter { !it.reaction.isNullOrBlank() }.partition { !it.inactive && (premium || !it.premium) }
    val all = usable.map { ReactionOption(emoji = it.reaction) }.ifEmpty { DEFAULT_QUICK_REACTIONS } // Until the list is here.
    val chat = if (key.dialogId < 0) controller.getChat(-key.dialogId) else null
    val available = chat?.let { controller.getChatFull(it.id)?.available_reactions }
    val customAllowed = premium && (chat == null || (available as? TLRPC.TL_chatReactionsAll)?.allow_custom == true)
    val base = when (available) {
        is TLRPC.TL_chatReactionsNone -> emptyList()
        is TLRPC.TL_chatReactionsSome -> available.reactions.mapNotNull { ReactionOption.fromTl(it) } - refused.map { ReactionOption(emoji = it.reaction) }.toSet()
        else -> all
    }
    val custom = if (!customAllowed) emptyList() else
        (media.recentReactions.orEmpty() + media.topReactions.orEmpty())
            .filterIsInstance<TLRPC.TL_reactionCustomEmoji>()
            .map { ReactionOption(documentId = it.document_id) }
    return (base + custom).distinct()
}

internal fun nativeMaxReactions(slot: Int): Int =
    runCatching { MessagesController.getInstance(slot).maxUserReactionsCount }.getOrDefault(1).coerceAtLeast(1)

/** Extra forward targets: archived chats and contacts without an open dialog. */
internal fun nativeExtraForwardTargets(key: ChatKey, existing: Set<Long>): List<ForwardTarget> {
    if (!key.account.isCurrent()) return emptyList()
    val slot = key.account.slot
    val controller = MessagesController.getInstance(slot)
    val seen = existing.toMutableSet()
    val out = ArrayList<ForwardTarget>()
    controller.getDialogs(1).forEach { d ->
        if (d.id in seen || !(DialogObject.isUserDialog(d.id) || DialogObject.isChatDialog(d.id))) return@forEach
        val user = if (DialogObject.isUserDialog(d.id)) controller.getUser(d.id) else null
        val chat = if (user == null) controller.getChat(-d.id) else null
        if (chat != null && ChatObject.isForum(chat)) return@forEach
        val kind = when {
            chat != null && ChatObject.isChannelAndNotMegaGroup(chat) -> PeerKind.Channel
            chat != null -> PeerKind.Group
            else -> PeerKind.User
        }
        seen += d.id
        out += ForwardTarget(d.id, "${DialogObject.getDialogTitle(user ?: chat).ifBlank { "会话 ${d.id}" }} · 已归档", kind, localAvatarFile(slot, user ?: chat))
    }
    ContactsController.getInstance(slot).contacts.orEmpty().forEach { c ->
        if (c.user_id in seen) return@forEach
        val user = controller.getUser(c.user_id) ?: return@forEach
        if (user.self || user.deleted) return@forEach
        seen += c.user_id
        out += ForwardTarget(c.user_id, "${DialogObject.getDialogTitle(user)} · 联系人", PeerKind.User, localAvatarFile(slot, user))
    }
    return out
}

// ---------------------------------------------------------------------------------------------
// Dialogs
// ---------------------------------------------------------------------------------------------

/** P2-B5: quote-reply — select a fragment of the message text. Returns (start, end) in the source text. */
@Composable
internal fun QuoteSelectDialog(text: String, onConfirm: (Int, Int) -> Unit, onDismiss: () -> Unit) {
    var value by remember(text) { mutableStateOf(TextFieldValue(text, TextRange(0, text.length))) }
    val range = normalizeQuoteRange(text, value.selection.start, value.selection.end)
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(24.dp),
        title = { Text("选择要引用的文字") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("长按并拖动选择片段，回复时将引用所选文字。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.fillMaxWidth()) {
                    BasicTextField(
                        value = value,
                        onValueChange = { next -> value = value.copy(selection = next.selection) },
                        readOnly = true,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                        modifier = Modifier.fillMaxWidth().heightIn(max = 280.dp).verticalScroll(rememberScrollState()).padding(12.dp)
                    )
                }
                Text(
                    range?.let { "引用：「${text.substring(it.first, it.last + 1).take(80)}」" } ?: "尚未选择文字",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        },
        confirmButton = {
            TextButton(enabled = range != null, onClick = { range?.let { onConfirm(it.first, it.last + 1) } }) { Text("引用回复") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(Ex.cancel) } }
    )
}

/** P2-B5: silent pin / pin for both sides. */
@Composable
internal fun PinOptionsDialog(scope: PinScope, onConfirm: (oneSide: Boolean, notify: Boolean) -> Unit, onDismiss: () -> Unit) {
    var forBoth by remember { mutableStateOf(true) }
    var notify by remember { mutableStateOf(scope != PinScope.Channel) }
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(24.dp),
        title = { Text("置顶消息") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                when (scope) {
                    PinScope.Private -> Row(Modifier.fillMaxWidth().clickable { forBoth = !forBoth }, verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(forBoth, { forBoth = it })
                        Text("同时为对方置顶（取消则仅提醒自己）")
                    }
                    PinScope.Group, PinScope.Channel -> Row(Modifier.fillMaxWidth().clickable { notify = !notify }, verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(notify, { notify = it })
                        Text(if (scope == PinScope.Channel) "通知所有订阅者" else "通知所有成员（取消即静默置顶）")
                    }
                    PinScope.Self -> Text("置顶到收藏消息顶部。")
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val shouldNotify = when (scope) {
                    PinScope.Group, PinScope.Channel -> notify
                    PinScope.Private -> true
                    PinScope.Self -> false
                }
                onConfirm(scope == PinScope.Private && !forBoth, shouldNotify)
            }) { Text("置顶") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(Ex.cancel) } }
    )
}

/** Pin paging never moves the chat until a particular row is chosen. */
@Composable
internal fun PinnedMessagesDialog(key: ChatKey, onJump: (Int) -> Unit, onDismiss: () -> Unit) {
    val state = remember(key) { ChatSearchState().apply { request(key, "", pinnedOnly = true) } }
    val position = rememberLazyListState()
    ChatSearchLoadEffect(state)
    LaunchedEffect(state, state.cursor) {
        if (state.cursor > 0) position.scrollToItem(state.cursor)
    }
    fun close() { state.cancel(); onDismiss() }
    AlertDialog(
        onDismissRequest = ::close,
        shape = RoundedCornerShape(24.dp),
        title = { Text("全部置顶消息" + if (state.hits.isEmpty()) "" else " · ${state.hits.size}") },
        text = {
            Column(Modifier.heightIn(max = 420.dp)) {
                if (state.hits.isNotEmpty()) {
                    LazyColumn(Modifier.weight(1f, fill = false), state = position, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(state.hits, key = { it.id }) { hit ->
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                modifier = Modifier.fillMaxWidth().clickable { onJump(hit.id); close() }
                            ) {
                                Column(Modifier.padding(10.dp)) {
                                    Text(
                                        listOf(hit.sender, formatDialogTime(hit.date)).filter { it.isNotBlank() }.joinToString(" · "),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    Text(hit.preview, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
                when {
                    isSecretDialog(key.dialogId) -> Text("私密聊天仅支持本机搜索。")
                    state.pending != null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    state.error != null -> {
                        Text(state.error.orEmpty(), color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = { state.request(key, "", pinnedOnly = true) }) { Text("重试") }
                    }
                    state.hasMore -> TextButton(onClick = { state.request(key, "", pinnedOnly = true) }) { Text("加载更多") }
                    state.hits.isEmpty() -> Text("没有置顶消息。")
                }
            }
        },
        confirmButton = { TextButton(onClick = ::close) { Text(Ex.close) } }
    )
}

/** All reactions of the chat. An account that may leave several on a message picks them together; otherwise one tap is enough. */
@Composable
internal fun FullReactionPickerDialog(
    account: DialogAccount,
    options: List<ReactionOption>,
    initial: List<ReactionOption>,
    maxReactions: Int,
    onPick: (List<ReactionOption>) -> Unit,
    onDismiss: () -> Unit
) {
    var picked by remember(initial) { mutableStateOf(initial) }
    val several = maxReactions > 1
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(24.dp),
        title = { Text(if (several) "选择回应（最多 $maxReactions 个）" else "选择回应") },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                if (options.isEmpty()) Text("此会话未开放回应。")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    options.forEach { opt ->
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = if (opt in picked) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier.clickable {
                                val next = toggleReactionSelection(picked, opt, maxReactions)
                                if (several) picked = next else onPick(next)
                            }
                        ) {
                            ReactionText(account, listOf(opt to ""), Modifier.padding(horizontal = 10.dp, vertical = 6.dp), MaterialTheme.typography.titleMedium)
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (several) TextButton(enabled = picked != initial, onClick = { onPick(picked) }) { Text(Ex.apply) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(Ex.cancel) } }
    )
}

/** P2-B5: forward with search (incl. archived/contacts), multi-target, hide sender/captions, silent and a comment. */
@Composable
internal fun AdvancedForwardDialog(
    messages: List<CachedMessage>,
    actions: ChatMessageActions,
    onFeedback: (String) -> Unit,
    onDone: () -> Unit,
    onDismiss: () -> Unit
) {
    var loaded by remember(messages) { mutableIntStateOf(0) }
    val primary = remember(messages, loaded) { actions.forwardTargets() }
    val extra = remember(primary) { actions.extraForwardTargets(primary.map { it.dialogId }.toSet()) }
    val targets = remember(primary, extra) { primary + extra }
    var query by remember { mutableStateOf("") }
    val found = rememberFound(actions, query, actions.findForwardTargets)
    val picked = remember { mutableStateListOf<ForwardTarget>() }
    var options by remember { mutableStateOf(ForwardOptions()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val asCopy = remember(messages) { messages.any { actions.forwardAsCopy(it) } }
    // What was picked stays in sight, also when the list has not got to it yet.
    val filtered = (if (query.isBlank()) picked.filter { it !in targets } + targets
        else targets.filter { it.name.contains(query.trim(), ignoreCase = true) } + found).distinctBy { it.dialogId to it.topicId }
    val position = rememberLazyListState()
    LoadAtEnd(position, enabled = query.isBlank()) { actions.moreForwardTargets().also { more -> if (more) loaded++ } }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        shape = RoundedCornerShape(28.dp),
        title = { Text(if (messages.size > 1) "转发 ${messages.size} 条消息" else "转发消息") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(
                    query, { query = it }, singleLine = true, shape = RoundedCornerShape(24.dp),
                    leadingIcon = { Icon(ExpressiveIcons.Search, null, Modifier.size(18.dp)) },
                    placeholder = { Text("搜索会话、归档或联系人") }, modifier = Modifier.fillMaxWidth()
                )
                LazyColumn(Modifier.heightIn(max = 240.dp), position, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    items(filtered, key = { "${it.dialogId}:${it.topicId}" }) { target ->
                        val selected = picked.any { it.dialogId == target.dialogId && it.topicId == target.topicId }
                        Row(
                            Modifier.fillMaxWidth().clickable(enabled = !busy) {
                                if (selected) picked.removeAll { it.dialogId == target.dialogId && it.topicId == target.topicId } else picked.add(target)
                            }.padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Checkbox(selected, null)
                            ExpressiveAvatar(target.name, target.dialogId, target.kind, target.avatarFile, size = 30.dp)
                            Text(target.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
                HorizontalDivider()
                if (!asCopy) {
                    Row(Modifier.fillMaxWidth().clickable { options = options.copy(hideSender = !options.hideSender) }, verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(options.hideSender, null); Text("隐藏发送者姓名")
                    }
                    Row(Modifier.fillMaxWidth().clickable { options = options.copy(hideCaptions = !options.hideCaptions, hideSender = options.hideSender || !options.hideCaptions) }, verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(options.hideCaptions, null); Text("隐藏媒体说明")
                    }
                } else {
                    Text("受保护会话：将以无来源副本发送。", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Row(Modifier.fillMaxWidth().clickable { options = options.copy(silent = !options.silent) }, verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(options.silent, null); Text("静音发送")
                }
                OutlinedTextField(
                    options.comment, { options = options.copy(comment = it.take(4096)) },
                    placeholder = { Text("附加留言（可选）") }, maxLines = 3, modifier = Modifier.fillMaxWidth()
                )
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            Button(enabled = !busy && picked.isNotEmpty(), onClick = {
                busy = true; error = null
                val chosen = picked.toList()
                // Goes on to the last chat also when the app is left meanwhile, which closes this dialog.
                submissionScope.launch {
                    val failed = ArrayList<String>()
                    for (target in chosen) {
                        try {
                            actions.forwardWithOptions(messages, target, options)
                            // Trying again is for the others only.
                            picked.remove(target)
                        } catch (c: CancellationException) { throw c }
                        catch (e: Exception) { failed += "${target.name}：${e.message ?: "失败"}" }
                    }
                    busy = false
                    val done = chosen.size - failed.size
                    if (failed.isEmpty()) {
                        onFeedback(if (done == 1) "已转发到 ${chosen[0].name}" else "已转发到 $done 个会话")
                        onDone()
                    } else {
                        val result = (if (done > 0) "已转发到 $done 个会话，下面的没有成功：\n" else "转发没有成功：\n") + failed.joinToString("\n")
                        error = result
                        if (!scope.isActive) onFeedback(result)
                    }
                }
            }) { Text(if (busy) "转发中…" else "转发（${picked.size}）") }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text(Ex.cancel) } }
    )
}

/** P2-B5: custom date + time for scheduled sends (system pickers). */
internal fun showScheduleDateTimePicker(context: android.content.Context, initialEpoch: Int, onPicked: (Int) -> Unit) {
    val cal = Calendar.getInstance().apply {
        timeInMillis = if (initialEpoch > 0) initialEpoch * 1000L else System.currentTimeMillis() + 60 * 60 * 1000L
    }
    android.app.DatePickerDialog(context, { _, y, m, d ->
        android.app.TimePickerDialog(context, { _, h, min ->
            onPicked(scheduleEpochFromLocal(y, m, d, h, min))
        }, cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), android.text.format.DateFormat.is24HourFormat(context)).show()
    }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).apply {
        datePicker.minDate = System.currentTimeMillis() - 1000L
        datePicker.maxDate = System.currentTimeMillis() + 365L * 86_400_000L
    }.show()
}
