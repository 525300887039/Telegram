package org.telegram.ui.expressive

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import kotlinx.coroutines.launch
import org.telegram.messenger.*
import org.telegram.tgnet.TLRPC
import java.util.Calendar
import java.util.TimeZone

// ---------------------------------------------------------------------------------------------
// P2-B5 pure helpers (unit-tested)
// ---------------------------------------------------------------------------------------------

/** One cloud search / pinned-list hit. */
internal data class CloudSearchHit(val id: Int, val date: Int, val preview: String, val sender: String = "")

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

/** A selectable reaction: plain emoji or a custom-emoji document. */
internal data class ReactionOption(val emoji: String = "", val documentId: Long = 0L) {
    val isCustom: Boolean get() = documentId != 0L
    /** For plain text; where there is room for a picture, [ReactionText] draws it. */
    val label: String get() = if (isCustom) CUSTOM_EMOJI_FALLBACK else emoji
    fun toTl(): TLRPC.Reaction =
        if (isCustom) TLRPC.TL_reactionCustomEmoji().apply { document_id = documentId }
        else TLRPC.TL_reactionEmoji().apply { emoticon = emoji }

    companion object {
        fun fromTl(r: TLRPC.Reaction?): ReactionOption? = when (r) {
            is TLRPC.TL_reactionEmoji -> r.emoticon?.takeIf { it.isNotBlank() }?.let { ReactionOption(emoji = it) }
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

private fun hitFromMessage(slot: Int, m: TLRPC.Message): CloudSearchHit {
    val controller = MessagesController.getInstance(slot)
    val fromId = MessageObject.getPeerId(m.from_id)
    val sender = when {
        fromId > 0 -> DialogObject.getDialogTitle(controller.getUser(fromId))
        fromId < 0 -> DialogObject.getDialogTitle(controller.getChat(-fromId))
        else -> ""
    }
    val body = m.message?.takeIf { it.isNotBlank() }?.replace('\n', ' ')
        ?: when (m.media) {
            null, is TLRPC.TL_messageMediaEmpty -> "消息"
            is TLRPC.TL_messageMediaPhoto -> "[图片]"
            is TLRPC.TL_messageMediaPoll -> "[投票]"
            is TLRPC.TL_messageMediaGeo, is TLRPC.TL_messageMediaVenue -> "[位置]"
            is TLRPC.TL_messageMediaContact -> "[联系人]"
            else -> "[媒体]"
        }
    return CloudSearchHit(m.id, m.date, body.take(160), sender)
}

/** P2-B5: messages.search across the whole cloud history of this chat (topic-aware). */
internal suspend fun nativeCloudSearch(key: ChatKey, query: String, pinnedOnly: Boolean = false, offsetId: Int = 0, limit: Int = 50): List<CloudSearchHit> {
    val slot = key.account.slot
    val controller = MessagesController.getInstance(slot)
    val peer = controller.getInputPeer(key.dialogId)
    check(peer != null && peer !is TLRPC.TL_inputPeerEmpty) { "会话地址尚未加载。" }
    val req = TLRPC.TL_messages_search().apply {
        this.peer = peer
        q = query.trim()
        filter = if (pinnedOnly) TLRPC.TL_inputMessagesFilterPinned() else TLRPC.TL_inputMessagesFilterEmpty()
        offset_id = offsetId
        this.limit = limit
        if (key.topicId > 0 && !key.isCommentThread) {
            top_msg_id = key.topicId.toInt()
            flags = flags or 2
        }
    }
    val res = sendExpressiveRpc(slot, req) as? TLRPC.messages_Messages ?: error("搜索结果格式异常。")
    controller.putUsers(res.users, false)
    controller.putChats(res.chats, false)
    return res.messages.filter { it.id > 0 && it !is TLRPC.TL_messageEmpty }.map { hitFromMessage(slot, it) }
}

internal fun nativePinScope(key: ChatKey): PinScope {
    if (key.dialogId == key.account.userId) return PinScope.Self
    if (key.dialogId > 0) return PinScope.Private
    val chat = MessagesController.getInstance(key.account.slot).getChat(-key.dialogId)
    return if (chat != null && ChatObject.isChannelAndNotMegaGroup(chat)) PinScope.Channel else PinScope.Group
}

/** All reactions the chat allows for the current user (emoji + premium custom emoji when allowed). */
internal fun nativeAvailableReactions(key: ChatKey): List<ReactionOption> {
    val slot = key.account.slot
    val controller = MessagesController.getInstance(slot)
    val media = MediaDataController.getInstance(slot)
    val premium = UserConfig.getInstance(slot).isPremium
    val all = media.reactionsList.orEmpty()
        .filter { !it.inactive && (premium || !it.premium) }
        .mapNotNull { it.reaction?.takeIf { e -> e.isNotBlank() }?.let { e -> ReactionOption(emoji = e) } }
    val chat = if (key.dialogId < 0) controller.getChat(-key.dialogId) else null
    val available = chat?.let { controller.getChatFull(it.id)?.available_reactions }
    val customAllowed = premium && (chat == null || (available as? TLRPC.TL_chatReactionsAll)?.allow_custom == true)
    val base = when (available) {
        is TLRPC.TL_chatReactionsNone -> emptyList()
        is TLRPC.TL_chatReactionsSome -> available.reactions.mapNotNull { ReactionOption.fromTl(it) }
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

internal fun nativeChosenReactions(message: CachedMessage): List<ReactionOption> =
    message.source?.reactions?.results.orEmpty()
        .filter { it.chosen }
        .sortedBy { it.chosen_order }
        .mapNotNull { ReactionOption.fromTl(it.reaction) }

/** Sends the complete reaction set for a message (empty = remove all). */
internal suspend fun nativeSetReactions(key: ChatKey, messageId: Int, reactions: List<ReactionOption>) {
    val slot = key.account.slot
    val controller = MessagesController.getInstance(slot)
    val peer = controller.getInputPeer(key.dialogId)
    check(peer != null && peer !is TLRPC.TL_inputPeerEmpty) { "会话地址尚未加载。" }
    val res = sendExpressiveRpc(slot, TLRPC.TL_messages_sendReaction().apply {
        this.peer = peer
        msg_id = messageId
        flags = flags or 1
        if (reactions.isNotEmpty()) {
            add_to_recent = true
            reactions.forEach { reaction.add(it.toTl()) }
        }
    })
    if (res is TLRPC.Updates) controller.processUpdates(res, false)
}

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

/** P2-B5: list every pinned message of the chat (messages.search + inputMessagesFilterPinned). */
@Composable
internal fun PinnedMessagesDialog(key: ChatKey, onJump: (Int) -> Unit, onDismiss: () -> Unit) {
    var hits by remember(key) { mutableStateOf<List<CloudSearchHit>?>(null) }
    var error by remember(key) { mutableStateOf<String?>(null) }
    LaunchedEffect(key) {
        try { hits = nativeCloudSearch(key, "", pinnedOnly = true, limit = 100) }
        catch (c: CancellationException) { throw c }
        catch (e: Exception) { error = formatExpressiveRpcError(e, "置顶列表加载失败") }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(24.dp),
        title = { Text("全部置顶消息${hits?.let { " · ${it.size}" }.orEmpty()}") },
        text = {
            Column(Modifier.heightIn(max = 420.dp)) {
                when {
                    error != null -> Text(error!!, color = MaterialTheme.colorScheme.error)
                    hits == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    hits!!.isEmpty() -> Text("没有置顶消息。")
                    else -> LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(hits!!, key = { it.id }) { hit ->
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                modifier = Modifier.fillMaxWidth().clickable { onJump(hit.id); onDismiss() }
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
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(Ex.close) } }
    )
}

/** P2-B5: full reaction picker with multi-select (premium users may pick several). */
@Composable
internal fun FullReactionPickerDialog(
    account: DialogAccount,
    options: List<ReactionOption>,
    initial: List<ReactionOption>,
    maxReactions: Int,
    onApply: suspend (List<ReactionOption>) -> Unit,
    onDone: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var picked by remember(initial) { mutableStateOf(initial) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        shape = RoundedCornerShape(24.dp),
        title = { Text(if (maxReactions > 1) "选择回应（最多 $maxReactions 个）" else "选择回应") },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (options.isEmpty()) Text("此会话未开放回应。")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    options.forEach { opt ->
                        val selected = opt in picked
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier.clickable(enabled = !busy) { picked = toggleReactionSelection(picked, opt, maxReactions) }
                        ) {
                            ReactionText(account, listOf(opt to ""), Modifier.padding(horizontal = 10.dp, vertical = 6.dp), MaterialTheme.typography.titleMedium)
                        }
                    }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy && picked != initial, onClick = {
                busy = true
                scope.launch {
                    try {
                        onApply(picked)
                        onDone(if (picked.isEmpty()) "已移除回应" else "已更新回应：${picked.joinToString(" ") { it.label }}")
                    } catch (c: CancellationException) { throw c }
                    catch (e: Exception) { error = formatExpressiveRpcError(e, "回应失败") }
                    finally { busy = false }
                }
            }) { Text(Ex.apply) }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text(Ex.cancel) } }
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
    val primary = remember(messages) { actions.forwardTargets() }
    val extra = remember(messages) { actions.extraForwardTargets(primary.map { it.dialogId }.toSet()) }
    val targets = remember(primary, extra) { primary + extra }
    var query by remember { mutableStateOf("") }
    val picked = remember { mutableStateListOf<ForwardTarget>() }
    var options by remember { mutableStateOf(ForwardOptions()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val asCopy = remember(messages) { messages.any { actions.forwardAsCopy(it) } }
    val filtered = targets.filter { query.isBlank() || it.name.contains(query.trim(), ignoreCase = true) }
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
                LazyColumn(Modifier.heightIn(max = 240.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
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
                scope.launch {
                    val failed = ArrayList<String>()
                    for (target in chosen) {
                        try { actions.forwardWithOptions(messages, target, options) }
                        catch (c: CancellationException) { throw c }
                        catch (e: Exception) { failed += "${target.name}：${e.message ?: "失败"}" }
                    }
                    busy = false
                    if (failed.isEmpty()) {
                        onFeedback(if (chosen.size == 1) "已转发到 ${chosen[0].name}" else "已转发到 ${chosen.size} 个会话")
                        onDone()
                    } else {
                        error = failed.joinToString("\n")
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
