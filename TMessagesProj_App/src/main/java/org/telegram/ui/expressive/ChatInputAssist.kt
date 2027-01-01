package org.telegram.ui.expressive

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.telegram.messenger.*
import org.telegram.tgnet.TLRPC

internal sealed interface InputAssistTrigger {
    data class Mention(val query: String, val replaceStart: Int, val replaceEnd: Int) : InputAssistTrigger
    data class BotCommand(val query: String, val replaceStart: Int, val replaceEnd: Int) : InputAssistTrigger
    data class InlineBot(val botUsername: String, val query: String) : InputAssistTrigger
}

private val INLINE_BOT_USERNAME_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]{2,31}$")

internal fun parseInputAssistTrigger(text: String, cursor: Int): InputAssistTrigger? {
    if (text.isEmpty()) return null
    val c = cursor.coerceIn(0, text.length)
    if (c == 0) return null

    if (text.startsWith('/')) {
        val prefix = text.substring(0, c)
        if (!prefix.any { it.isWhitespace() }) {
            return InputAssistTrigger.BotCommand(
                query = text.substring(1, c),
                replaceStart = 0,
                replaceEnd = c
            )
        }
    }

    if (text.startsWith('@')) {
        val firstSpace = text.indexOf(' ')
        if (firstSpace in 2..33 && c > firstSpace) {
            val botName = text.substring(1, firstSpace)
            val tail = text.substring(firstSpace + 1, c)
            if (INLINE_BOT_USERNAME_REGEX.matches(botName) && !tail.contains('\n')) {
                return InputAssistTrigger.InlineBot(botUsername = botName, query = tail)
            }
        }
    }

    var tokenStart = c
    while (tokenStart > 0 && !text[tokenStart - 1].isWhitespace()) {
        tokenStart--
    }
    if (tokenStart < c && text[tokenStart] == '@') {
        val query = text.substring(tokenStart + 1, c)
        if (!query.contains('@') && query.all { it.isLetterOrDigit() || it == '_' }) {
            return InputAssistTrigger.Mention(
                query = query,
                replaceStart = tokenStart,
                replaceEnd = c
            )
        }
    }
    return null
}

internal enum class ComposerFormatStyle(val label: String) {
    Bold("加粗"),
    Italic("斜体"),
    Underline("下划线"),
    Strike("删除线"),
    Code("代码"),
    Spoiler("剧透"),
    Quote("引用"),
    Link("链接"),
    MentionName("提及用户")
}

internal data class ComposerEntitySpan(
    val start: Int,
    val end: Int,
    val style: ComposerFormatStyle,
    val url: String = "",
    val userId: Long = 0L
) {
    fun toJson(): JSONObject = JSONObject()
        .put("start", start)
        .put("end", end)
        .put("style", style.name)
        .put("url", url)
        .put("userId", userId)

    companion object {
        fun fromJson(json: JSONObject): ComposerEntitySpan? {
            val style = ComposerFormatStyle.entries.firstOrNull { it.name == json.optString("style") } ?: return null
            val s = json.optInt("start", -1)
            val e = json.optInt("end", -1)
            if (s < 0 || e <= s) return null
            return ComposerEntitySpan(
                start = s,
                end = e,
                style = style,
                url = json.optString("url"),
                userId = json.optLong("userId", 0L)
            )
        }

        fun listToJsonArray(spans: List<ComposerEntitySpan>): JSONArray =
            JSONArray().apply { spans.forEach { put(it.toJson()) } }

        fun listFromJsonArray(arr: JSONArray?): List<ComposerEntitySpan> =
            if (arr == null) emptyList()
            else (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(::fromJson) }
    }
}

private fun cloneMessageEntity(entity: TLRPC.MessageEntity): TLRPC.MessageEntity? = runCatching {
    val out = org.telegram.tgnet.SerializedData()
    entity.serializeToStream(out)
    val input = org.telegram.tgnet.SerializedData(out.toByteArray())
    TLRPC.MessageEntity.TLdeserialize(input, input.readInt32(false), false)
}.getOrNull()

/**
 * P1-2: maps message entities from [oldText] onto [newText] using the common prefix / suffix of both
 * strings. Entities fully before the edit keep their offsets, entities after it shift, entities that
 * overlap the edited region are stretched or clipped; entities that collapse to nothing are dropped.
 */
internal fun adjustMessageEntitiesForEdit(oldText: String, newText: String, entities: List<TLRPC.MessageEntity>): List<TLRPC.MessageEntity> {
    if (entities.isEmpty()) return emptyList()
    var prefix = 0
    val minLen = minOf(oldText.length, newText.length)
    while (prefix < minLen && oldText[prefix] == newText[prefix]) prefix++
    var suffix = 0
    while (suffix < minLen - prefix && oldText[oldText.length - 1 - suffix] == newText[newText.length - 1 - suffix]) suffix++
    val oldEditEnd = oldText.length - suffix
    val delta = newText.length - oldText.length
    // Text inserted exactly at an entity boundary never inherits that entity's formatting.
    fun map(pos: Int, isEnd: Boolean): Int = when {
        pos < prefix -> pos
        pos == prefix && isEnd -> pos
        pos == prefix && oldEditEnd > prefix -> pos
        pos >= oldEditEnd -> pos + delta
        else -> if (isEnd) oldEditEnd + delta else prefix
    }
    return entities.mapNotNull { entity ->
        val start = entity.offset
        val end = entity.offset + entity.length
        val newStart = map(start, false).coerceIn(0, newText.length)
        val newEnd = map(end, true).coerceIn(0, newText.length)
        if (newEnd <= newStart) return@mapNotNull null
        cloneMessageEntity(entity)?.apply { offset = newStart; length = newEnd - newStart }
    }
}

internal fun adjustEntitySpansForTextEdit(
    oldText: String,
    newText: String,
    spans: List<ComposerEntitySpan>
): List<ComposerEntitySpan> {
    if (spans.isEmpty() || oldText == newText) return spans
    if (newText.isEmpty()) return emptyList()
    var prefix = 0
    val minLen = minOf(oldText.length, newText.length)
    while (prefix < minLen && oldText[prefix] == newText[prefix]) {
        prefix++
    }
    var suffix = 0
    while (
        suffix < minLen - prefix &&
        oldText[oldText.length - 1 - suffix] == newText[newText.length - 1 - suffix]
    ) {
        suffix++
    }
    val oldEnd = oldText.length - suffix
    val newEnd = newText.length - suffix
    val delta = newEnd - oldEnd

    return spans.mapNotNull { span ->
        val nextStart = when {
            span.start < prefix -> span.start
            span.start < oldEnd -> prefix
            else -> span.start + delta
        }.coerceIn(0, newText.length)
        val nextEnd = when {
            span.end <= prefix -> span.end
            span.end <= oldEnd -> prefix
            else -> span.end + delta
        }.coerceIn(0, newText.length)
        if (nextEnd <= nextStart) null else span.copy(start = nextStart, end = nextEnd)
    }
}

internal fun toggleEntitySpan(
    spans: List<ComposerEntitySpan>,
    start: Int,
    end: Int,
    style: ComposerFormatStyle,
    url: String = "",
    userId: Long = 0L
): List<ComposerEntitySpan> {
    val s = minOf(start, end)
    val e = maxOf(start, end)
    if (s < 0 || e <= s) return spans
    val exact = spans.firstOrNull {
        it.start == s && it.end == e && it.style == style && (style != ComposerFormatStyle.Link || it.url == url)
    }
    val cleaned = spans.filterNot {
        it.style == style && it.start < e && it.end > s
    }
    return if (exact != null && style != ComposerFormatStyle.Link && style != ComposerFormatStyle.MentionName) {
        cleaned
    } else {
        cleaned + ComposerEntitySpan(start = s, end = e, style = style, url = url, userId = userId)
    }
}

internal fun buildTlMessageEntities(
    text: String,
    spans: List<ComposerEntitySpan>,
    resolveInputUser: ((Long) -> TLRPC.InputUser?)? = null
): ArrayList<TLRPC.MessageEntity> {
    val out = ArrayList<TLRPC.MessageEntity>()
    if (text.isEmpty() || spans.isEmpty()) return out
    spans.forEach { span ->
        val s = span.start.coerceIn(0, text.length)
        val e = span.end.coerceIn(0, text.length)
        if (e <= s) return@forEach
        val entity: TLRPC.MessageEntity? = when (span.style) {
            ComposerFormatStyle.Bold -> TLRPC.TL_messageEntityBold()
            ComposerFormatStyle.Italic -> TLRPC.TL_messageEntityItalic()
            ComposerFormatStyle.Underline -> TLRPC.TL_messageEntityUnderline()
            ComposerFormatStyle.Strike -> TLRPC.TL_messageEntityStrike()
            ComposerFormatStyle.Code -> TLRPC.TL_messageEntityCode()
            ComposerFormatStyle.Spoiler -> TLRPC.TL_messageEntitySpoiler()
            ComposerFormatStyle.Quote -> TLRPC.TL_messageEntityBlockquote()
            ComposerFormatStyle.Link -> span.url.trim().takeIf { it.isNotEmpty() }?.let { urlVal ->
                TLRPC.TL_messageEntityTextUrl().apply { url = urlVal }
            }
            ComposerFormatStyle.MentionName -> if (span.userId > 0L) {
                val inputUser = resolveInputUser?.invoke(span.userId)
                if (inputUser != null) {
                    TLRPC.TL_inputMessageEntityMentionName().apply { user_id = inputUser }
                } else {
                    TLRPC.TL_messageEntityMentionName().apply { user_id = span.userId }
                }
            } else null
        }
        if (entity != null) {
            entity.offset = s
            entity.length = e - s
            out.add(entity)
        }
    }
    return out
}

internal fun tlEntitiesToComposerSpans(entities: List<TLRPC.MessageEntity>): List<ComposerEntitySpan> =
    entities.mapNotNull { entity ->
        if (entity.offset < 0 || entity.length <= 0) return@mapNotNull null
        val start = entity.offset
        val end = entity.offset + entity.length
        when (entity) {
            is TLRPC.TL_messageEntityBold -> ComposerEntitySpan(start, end, ComposerFormatStyle.Bold)
            is TLRPC.TL_messageEntityItalic -> ComposerEntitySpan(start, end, ComposerFormatStyle.Italic)
            is TLRPC.TL_messageEntityUnderline -> ComposerEntitySpan(start, end, ComposerFormatStyle.Underline)
            is TLRPC.TL_messageEntityStrike -> ComposerEntitySpan(start, end, ComposerFormatStyle.Strike)
            is TLRPC.TL_messageEntityCode -> ComposerEntitySpan(start, end, ComposerFormatStyle.Code)
            is TLRPC.TL_messageEntitySpoiler -> ComposerEntitySpan(start, end, ComposerFormatStyle.Spoiler)
            is TLRPC.TL_messageEntityBlockquote -> ComposerEntitySpan(start, end, ComposerFormatStyle.Quote)
            is TLRPC.TL_messageEntityTextUrl -> entity.url?.takeIf { it.isNotBlank() }?.let {
                ComposerEntitySpan(start, end, ComposerFormatStyle.Link, url = it)
            }
            is TLRPC.TL_messageEntityMentionName -> if (entity.user_id > 0L) {
                ComposerEntitySpan(start, end, ComposerFormatStyle.MentionName, userId = entity.user_id)
            } else null
            is TLRPC.TL_inputMessageEntityMentionName -> entity.user_id?.user_id?.takeIf { it > 0L }?.let {
                ComposerEntitySpan(start, end, ComposerFormatStyle.MentionName, userId = it)
            }
            else -> null
        }
    }

internal fun shiftComposerEntitySpans(
    spans: List<ComposerEntitySpan>,
    delta: Int,
    maxLength: Int
): List<ComposerEntitySpan> {
    if (spans.isEmpty() || maxLength <= 0) return emptyList()
    return spans.mapNotNull { span ->
        val s = (span.start + delta).coerceIn(0, maxLength)
        val e = (span.end + delta).coerceIn(0, maxLength)
        if (e <= s) null else span.copy(start = s, end = e)
    }
}

internal fun resolveEditEntities(
    originalText: String,
    newText: String,
    originalEntities: List<TLRPC.MessageEntity>,
    editedSpans: List<ComposerEntitySpan>?,
    resolveInputUser: ((Long) -> TLRPC.InputUser?)? = null
): List<TLRPC.MessageEntity> {
    val trimmed = newText.trim()
    if (editedSpans == null) {
        return adjustMessageEntitiesForEdit(originalText, trimmed, originalEntities)
    }
    val trimLeading = newText.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
    val shifted = shiftComposerEntitySpans(editedSpans, -trimLeading, trimmed.length)
    return buildTlMessageEntities(trimmed, shifted, resolveInputUser)
}

internal fun messageEntitiesEqual(a: List<TLRPC.MessageEntity>, b: List<TLRPC.MessageEntity>): Boolean {
    if (a.size != b.size) return false
    fun key(e: TLRPC.MessageEntity): String = buildString {
        append(e.javaClass.name).append(':').append(e.offset).append(':').append(e.length)
        when (e) {
            is TLRPC.TL_messageEntityTextUrl -> append(':').append(e.url.orEmpty())
            is TLRPC.TL_messageEntityMentionName -> append(':').append(e.user_id)
            is TLRPC.TL_inputMessageEntityMentionName -> append(':').append(e.user_id?.user_id ?: 0L)
            is TLRPC.TL_messageEntityPre -> append(':').append(e.language.orEmpty())
            is TLRPC.TL_messageEntityCustomEmoji -> append(':').append(e.document_id)
        }
    }
    return a.map(::key).sorted() == b.map(::key).sorted()
}

internal fun buildComposerAnnotatedString(
    text: String,
    spans: List<ComposerEntitySpan>,
    accent: Color,
    spoilerHighlight: Color
): AnnotatedString = buildAnnotatedString {
    append(text)
    spans.forEach { span ->
        val s = span.start.coerceIn(0, text.length)
        val e = span.end.coerceIn(0, text.length)
        if (e <= s) return@forEach
        val style = when (span.style) {
            ComposerFormatStyle.Bold -> SpanStyle(fontWeight = FontWeight.Bold)
            ComposerFormatStyle.Italic -> SpanStyle(fontStyle = FontStyle.Italic)
            ComposerFormatStyle.Underline -> SpanStyle(textDecoration = TextDecoration.Underline)
            ComposerFormatStyle.Strike -> SpanStyle(textDecoration = TextDecoration.LineThrough)
            ComposerFormatStyle.Code -> SpanStyle(fontFamily = FontFamily.Monospace, background = accent.copy(alpha = 0.12f))
            ComposerFormatStyle.Spoiler -> SpanStyle(background = spoilerHighlight)
            ComposerFormatStyle.Quote -> SpanStyle(fontStyle = FontStyle.Italic, background = accent.copy(alpha = 0.08f))
            ComposerFormatStyle.Link, ComposerFormatStyle.MentionName -> SpanStyle(color = accent, textDecoration = TextDecoration.Underline)
        }
        addStyle(style, s, e)
    }
}

internal data class MentionCandidate(
    val userId: Long,
    val displayName: String,
    val username: String
)

internal data class BotCommandCandidate(
    val command: String,
    val description: String
)

internal data class InlineAssistResultItem(
    val queryId: Long,
    val kind: MediaKind?,
    val id: String,
    val title: String,
    val description: String
)

internal suspend fun loadMentionCandidates(key: ChatKey, query: String): List<MentionCandidate> {
    if (!key.account.isCurrent() || key.dialogId >= 0L) return emptyList()
    val controller = MessagesController.getInstance(key.account.slot)
    val chatId = -key.dialogId
    val chat = controller.getChat(chatId) ?: return emptyList()
    if (ChatObject.isChannelAndNotMegaGroup(chat)) return emptyList()

    val collected = LinkedHashMap<Long, MentionCandidate>()
    fun addUser(u: TLRPC.User?) {
        if (u == null || UserObject.isDeleted(u) || u is TLRPC.TL_userEmpty || u.self) return
        val username = UserObject.getPublicUsername(u)
        val name = ContactsController.formatName(u.first_name, u.last_name).trim().ifBlank { username?.let { "@$it" } ?: return }
        collected.putIfAbsent(u.id, MentionCandidate(u.id, name, username.orEmpty()))
    }

    controller.getChatFull(chatId)?.participants?.participants.orEmpty().forEach { part ->
        addUser(controller.getUser(part.user_id))
    }

    val needle = query.trim().lowercase()
    var matched = collected.values.filter { cand ->
        needle.isEmpty() ||
            cand.displayName.lowercase().contains(needle) ||
            cand.username.lowercase().contains(needle)
    }

    if (matched.size < 6 && ChatObject.isChannel(chat) && UserConfig.selectedAccount == key.account.slot) {
        runCatching {
            val req = TLRPC.TL_channels_getParticipants().apply {
                channel = controller.getInputChannel(chatId)
                filter = TLRPC.TL_channelParticipantsSearch().apply { q = query.trim() }
                offset = 0
                limit = 20
                hash = 0
            }
            sendExpressiveRpc(key.account.slot, req) as? TLRPC.channels_ChannelParticipants
        }.getOrNull()?.let { res ->
            controller.putUsers(res.users, false)
            res.users.forEach { addUser(it) }
            matched = collected.values.filter { cand ->
                needle.isEmpty() ||
                    cand.displayName.lowercase().contains(needle) ||
                    cand.username.lowercase().contains(needle)
            }
        }
    }

    return matched.take(15)
}

internal fun loadBotCommandCandidates(key: ChatKey, query: String): List<BotCommandCandidate> {
    if (!key.account.isCurrent()) return emptyList()
    val controller = MessagesController.getInstance(key.account.slot)
    val commands = LinkedHashMap<String, BotCommandCandidate>()
    if (key.dialogId > 0L) {
        controller.getUserFull(key.dialogId)?.bot_info?.commands.orEmpty().forEach { cmd ->
            val name = cmd.command.orEmpty().removePrefix("/")
            if (name.isNotBlank()) commands.putIfAbsent(name, BotCommandCandidate(name, cmd.description.orEmpty()))
        }
    } else {
        controller.getChatFull(-key.dialogId)?.bot_info.orEmpty().forEach { info ->
            info.commands.orEmpty().forEach { cmd ->
                val name = cmd.command.orEmpty().removePrefix("/")
                if (name.isNotBlank()) commands.putIfAbsent(name, BotCommandCandidate(name, cmd.description.orEmpty()))
            }
        }
    }
    val needle = query.trim().lowercase()
    return commands.values.filter {
        needle.isEmpty() || it.command.lowercase().startsWith(needle) || it.command.lowercase().contains(needle)
    }.take(20)
}

/**
 * P1-6: `@word ` only queries inline results when the user is (or turns out to be) a bot.
 * Returns the debounce before querying, or null when the local cache says it is not a bot.
 */
internal fun inlineBotQueryDelayMs(localIsBot: Boolean?): Long? = when (localIsBot) {
    true -> 350L
    null -> 600L
    false -> null
}

internal fun localInlineBotState(key: ChatKey, botUsername: String): Boolean? {
    if (isSecretDialog(key.dialogId) || !key.account.isCurrent()) return false
    val user = runCatching { MessagesController.getInstance(key.account.slot).getUser(botUsername) }.getOrNull() ?: return null
    return user.bot
}

/** P1-6 / P1-7 / P0-6: reply_to for inline results honours forum topics and comment threads; General (1) gets none. */
internal fun buildAssistReplyTo(replyToId: Int, topicId: Long, isCommentThread: Boolean): TLRPC.TL_inputReplyToMessage? {
    val top = if (topicId > 1L || (isCommentThread && topicId > 0L)) topicId.toInt() else 0
    if (replyToId <= 0 && top <= 0) return null
    return TLRPC.TL_inputReplyToMessage().apply {
        reply_to_msg_id = if (replyToId > 0) replyToId else top
        if (top > 0 && (!isCommentThread || replyToId > 0)) {
            top_msg_id = top
            flags = flags or 1
        }
    }
}

internal suspend fun loadInlineBotResults(
    key: ChatKey,
    botUsername: String,
    query: String
): List<InlineAssistResultItem> {
    if (isSecretDialog(key.dialogId) || !key.account.isActive()) return emptyList()
    val controller = MessagesController.getInstance(key.account.slot)
    var botUser = controller.getUser(botUsername)
    if (botUser == null) {
        val resolved = runCatching {
            sendExpressiveRpc(
                key.account.slot,
                TLRPC.TL_contacts_resolveUsername().apply { username = botUsername }
            ) as? TLRPC.TL_contacts_resolvedPeer
        }.getOrNull() ?: return emptyList()
        controller.putUsers(resolved.users, false)
        controller.putChats(resolved.chats, false)
        botUser = resolved.users.firstOrNull()
    }
    if (botUser == null || !botUser.bot) return emptyList()
    val res = runCatching {
        sendExpressiveRpc(
            key.account.slot,
            TLRPC.TL_messages_getInlineBotResults().apply {
                bot = controller.getInputUser(botUser)
                peer = controller.getInputPeer(key.dialogId) ?: TLRPC.TL_inputPeerEmpty()
                this.query = query
                offset = ""
            }
        ) as? TLRPC.messages_BotResults
    }.getOrNull() ?: return emptyList()
    return res.results.orEmpty().take(15).map { r ->
        InlineAssistResultItem(
            queryId = res.query_id,
            kind = inlineResultSendKind(r),
            id = r.id.orEmpty(),
            title = r.title.orEmpty().ifBlank { r.type.orEmpty().ifBlank { "行内结果" } },
            description = r.description.orEmpty()
        )
    }
}

internal fun LocalChatDraft.mayClearInlineQuery(original: LocalChatDraft, cursor: Int): Boolean =
    cursor == text.length && sameContent(original) && !hasAttachments && replyId == 0 && entitySpans.isEmpty() &&
        submission.isEmpty() && nextText.isEmpty() && parseInputAssistTrigger(text, cursor) is InputAssistTrigger.InlineBot

internal suspend fun sendInlineAssistResult(
    key: ChatKey,
    item: InlineAssistResultItem,
    business: ChatBusiness,
    replyToId: Int
) {
    check(!isSecretDialog(key.dialogId)) { "私密聊天不支持在线行内查询。" }
    check(key.account.isActive()) {
        "当前账号已切换或锁定，请重新打开会话。"
    }
    val controller = MessagesController.getInstance(key.account.slot)
    val peer = controller.getInputPeer(key.dialogId) ?: error("会话地址尚未加载。")
    val req = TLRPC.TL_messages_sendInlineBotResult().apply {
        this.peer = peer
        random_id = Utilities.random.nextLong()
        query_id = item.queryId
        id = item.id
        key.outgoingIdentity()?.let { sender ->
            send_as = sender
            flags = flags or 8192
        }
        buildAssistReplyTo(replyToId, key.topicId, key.isCommentThread)?.let {
            flags = flags or 1
            reply_to = it
        }
    }
    business.requireSendPermission(item.kind)
    val updates = sendExpressiveRpc(key.account.slot, req) as? TLRPC.Updates
    if (updates != null && key.account.isActive()) {
        controller.processUpdates(updates, false)
    }
}

@Composable
internal fun ChatInputAssistStrip(
    key: ChatKey,
    business: ChatBusiness,
    text: String,
    cursor: Int,
    replyToId: Int,
    onApplyMention: (MentionCandidate, InputAssistTrigger.Mention) -> Unit,
    onApplyCommand: (BotCommandCandidate, InputAssistTrigger.BotCommand) -> Unit,
    confirmTarget: (() -> String)?,
    onInlineSent: () -> Unit,
    onError: (String) -> Unit
) {
    if (isSecretDialog(key.dialogId)) return
    val trigger = remember(text, cursor) { parseInputAssistTrigger(text, cursor) } ?: return
    val scope = rememberCoroutineScope()
    var mentions by remember { mutableStateOf<List<MentionCandidate>>(emptyList()) }
    var commands by remember { mutableStateOf<List<BotCommandCandidate>>(emptyList()) }
    var inlineResults by remember(key, trigger) { mutableStateOf<List<InlineAssistResultItem>>(emptyList()) }
    var inlineBusy by remember { mutableStateOf(false) }
    var inlineSending by remember { mutableStateOf(false) }
    var review by remember(key, trigger, replyToId) { mutableStateOf<Pair<InlineAssistResultItem, String>?>(null) }
    fun submitInline(item: InlineAssistResultItem) {
        if (inlineSending) return
        inlineSending = true
        scope.launch {
            try {
                sendInlineAssistResult(key, item, business, replyToId)
                onInlineSent()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                onError(failureText(failure, "这个结果没有发送"))
            } finally {
                inlineSending = false
            }
        }
    }
    review?.let { (item, destination) ->
        AskDialog("发送这个结果？", Ex.send, onAction = {
            review = null
            if (destination == confirmTarget?.invoke()) submitInline(item) else onError("发言身份已变化，请重新核对。")
        }, onDismiss = { review = null }) { Text("$destination\n${item.title}") }
    }

    LaunchedEffect(trigger, key) {
        mentions = emptyList()
        commands = emptyList()
        inlineResults = emptyList()
        when (trigger) {
            is InputAssistTrigger.Mention -> {
                delay(120)
                mentions = loadMentionCandidates(key, trigger.query)
            }
            is InputAssistTrigger.BotCommand -> {
                commands = loadBotCommandCandidates(key, trigger.query)
            }
            is InputAssistTrigger.InlineBot -> {
                val wait = inlineBotQueryDelayMs(localInlineBotState(key, trigger.botUsername)) ?: return@LaunchedEffect
                delay(wait)
                // Resolve silently first so a plain "@friend " never flashes the inline spinner.
                if (localInlineBotState(key, trigger.botUsername) != true) {
                    val resolved = runCatching {
                        sendExpressiveRpc(key.account.slot, TLRPC.TL_contacts_resolveUsername().apply { username = trigger.botUsername })
                            as? TLRPC.TL_contacts_resolvedPeer
                    }.getOrNull() ?: return@LaunchedEffect
                    if (!key.account.isCurrent()) return@LaunchedEffect
                    MessagesController.getInstance(key.account.slot).putUsers(resolved.users, false)
                    MessagesController.getInstance(key.account.slot).putChats(resolved.chats, false)
                    if (resolved.users.orEmpty().none { it.bot && UserObject.hasPublicUsername(it, trigger.botUsername) }) return@LaunchedEffect
                }
                inlineBusy = true
                try {
                    inlineResults = loadInlineBotResults(key, trigger.botUsername, trigger.query)
                } finally {
                    inlineBusy = false
                }
            }
        }
    }

    val hasAny = mentions.isNotEmpty() || commands.isNotEmpty() || inlineResults.isNotEmpty() || inlineBusy
    if (!hasAny) return

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(16.dp),
        tonalElevation = 2.dp,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
    ) {
        if (inlineBusy && inlineResults.isEmpty()) {
            Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                Text("正在查询行内机器人…", style = MaterialTheme.typography.labelMedium)
            }
        } else {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (trigger is InputAssistTrigger.Mention) {
                    mentions.forEach { m ->
                        AssistChip(
                            onClick = { onApplyMention(m, trigger) },
                            label = {
                                Text(
                                    if (m.username.isNotBlank()) "${m.displayName} (@${m.username})" else m.displayName,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            },
                            shape = RoundedCornerShape(14.dp)
                        )
                    }
                }
                if (trigger is InputAssistTrigger.BotCommand) {
                    commands.forEach { cmd ->
                        AssistChip(
                            onClick = { onApplyCommand(cmd, trigger) },
                            label = {
                                Text(
                                    if (cmd.description.isNotBlank()) "/${cmd.command} · ${cmd.description}" else "/${cmd.command}",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            },
                            shape = RoundedCornerShape(14.dp)
                        )
                    }
                }
                if (trigger is InputAssistTrigger.InlineBot) {
                    inlineResults.forEach { res ->
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surface,
                            modifier = Modifier.widthIn(min = 120.dp, max = 220.dp).clickable(enabled = !inlineSending) {
                                val destination = confirmTarget?.invoke()
                                if (destination == null) submitInline(res) else review = res to destination
                            }
                        ) {
                            Column(Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
                                Text(res.title, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (res.description.isNotBlank()) {
                                    Text(res.description, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** What can be done with the look of the words that are selected, as long as some are. */
@Composable
internal fun ComposerFormatBar(
    selection: TextRange,
    spans: List<ComposerEntitySpan>,
    onToggleStyle: (TextRange, ComposerFormatStyle, String) -> Unit,
    onClearAll: () -> Unit
) {
    // Where the link goes. The words can lose their selection while its address is typed.
    var linked by rememberSaveable { mutableStateOf<Pair<Int, Int>?>(null) }
    if (!selection.collapsed) Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        listOf(
            ComposerFormatStyle.Bold,
            ComposerFormatStyle.Italic,
            ComposerFormatStyle.Underline,
            ComposerFormatStyle.Strike,
            ComposerFormatStyle.Code,
            ComposerFormatStyle.Spoiler,
            ComposerFormatStyle.Quote
        ).forEach { style ->
            FilterChip(
                selected = spans.any { it.style == style && it.start <= selection.min && it.end >= selection.max },
                onClick = { onToggleStyle(selection, style, "") },
                label = { Text(style.label) }
            )
        }
        AssistChip(onClick = { linked = selection.min to selection.max }, label = { Text("链接") })
        if (spans.isNotEmpty()) TextButton(onClick = onClearAll) { Text("清除格式") }
    }
    linked?.let { (from, to) ->
        LinkDialog(onLink = { linked = null; onToggleStyle(TextRange(from, to), ComposerFormatStyle.Link, it) }, onDismiss = { linked = null })
    }
}

@Composable
private fun LinkDialog(onLink: (String) -> Unit, onDismiss: () -> Unit) {
    var address by rememberSaveable { mutableStateOf("https://") }
    AskDialog(
        "添加链接", "添加", onAction = { onLink(address) }, onDismiss = askingToLeave(address != "https://", onDismiss),
        enabled = listOf("http://", "https://", "tg://").any { address.startsWith(it) && address.length > it.length }
    ) {
        OutlinedTextField(
            value = address, onValueChange = { address = it.trim() }, label = { Text("网址") }, singleLine = true,
            shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()
        )
    }
}
