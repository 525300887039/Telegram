package org.telegram.ui.expressive

import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.telegram.messenger.*
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import kotlin.math.abs

internal sealed interface ExpressiveIncomingAction {
    val token: Long

    data class OpenChatById(
        val accountSlot: Int,
        val dialogId: Long,
        val anchorMessageId: Int = 0,
        val topicId: Long = 0L,
        override val token: Long = System.nanoTime()
    ) : ExpressiveIncomingAction

    data class OpenUsername(
        val username: String,
        val anchorMessageId: Int = 0,
        val botStartParam: String? = null,
        override val token: Long = System.nanoTime()
    ) : ExpressiveIncomingAction

    data class OpenPrivateChannelPost(
        val channelId: Long,
        val anchorMessageId: Int = 0,
        override val token: Long = System.nanoTime()
    ) : ExpressiveIncomingAction

    data class JoinInviteHash(
        val hash: String,
        override val token: Long = System.nanoTime()
    ) : ExpressiveIncomingAction

    data class OpenShare(
        val pending: ExpressivePendingShare,
        override val token: Long = System.nanoTime()
    ) : ExpressiveIncomingAction

    data class OpenSettings(
        val subSection: SettingsSubSection? = null,
        val proxyUri: Uri? = null,
        override val token: Long = System.nanoTime()
    ) : ExpressiveIncomingAction

    data class OpenContacts(
        override val token: Long = System.nanoTime()
    ) : ExpressiveIncomingAction

    data class VoipCall(
        val autoAnswer: Boolean,
        override val token: Long = System.nanoTime()
    ) : ExpressiveIncomingAction

    data class UnsupportedNotice(
        val message: String,
        override val token: Long = System.nanoTime()
    ) : ExpressiveIncomingAction
}

internal data class ExpressiveInvitePreview(
    val hash: String,
    val title: String,
    val about: String,
    val participantsCount: Int,
    val isChannel: Boolean,
    val isBroadcast: Boolean,
    val requestNeeded: Boolean
)

private val TELEGRAM_HOSTS = setOf(
    "t.me", "telegram.me", "telegram.dog",
    "www.t.me", "www.telegram.me", "www.telegram.dog"
)

private val RESERVED_TME_PATHS = setOf(
    "addstickers", "addemoji", "addtheme", "addlist",
    "iv", "login", "confirmphone", "bg", "setlanguage",
    "boost", "invoice", "giftcode", "m"
)

private val USERNAME_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]{3,63}$")

internal fun parseExpressiveAction(action: String?): ExpressiveIncomingAction? = when (action) {
    "voip" -> ExpressiveIncomingAction.VoipCall(autoAnswer = false)
    "voip_answer" -> ExpressiveIncomingAction.VoipCall(autoAnswer = true)
    "new_dialog" -> ExpressiveIncomingAction.OpenContacts()
    else -> null
}

internal fun parseExpressiveIntent(intent: Intent?): ExpressiveIncomingAction? {
    if (intent == null) return null
    if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return null
    val action = intent.action

    if (action == Intent.ACTION_SEND || action == Intent.ACTION_SEND_MULTIPLE) {
        return extractPendingShare(intent)?.let { ExpressiveIncomingAction.OpenShare(it) }
    }

    if (action != null && action.startsWith("com.tmessages.openchat")) {
        val rawSlot = intent.getIntExtra("currentAccount", UserConfig.selectedAccount)
        val slot = if (UserConfig.isValidAccount(rawSlot)) rawSlot else UserConfig.selectedAccount
        val userId = intent.getLongExtra("userId", intent.getIntExtra("userId", 0).toLong())
        val chatId = intent.getLongExtra("chatId", intent.getIntExtra("chatId", 0).toLong())
        val encId = intent.getIntExtra("encId", 0)
        val topicId = intent.getLongExtra("topicId", 0L)
        val messageId = intent.getIntExtra("messageId", intent.getIntExtra("message_id", 0))
        if (encId != 0) {
            return ExpressiveIncomingAction.UnsupportedNotice("当前独立版暂不支持加密私密对话")
        }
        if (userId != 0L) {
            return ExpressiveIncomingAction.OpenChatById(slot, userId, messageId, topicId)
        }
        if (chatId != 0L) {
            return ExpressiveIncomingAction.OpenChatById(slot, -abs(chatId), messageId, topicId)
        }
        return null
    }

    parseExpressiveAction(action)?.let { return it }

    if (action == Intent.ACTION_VIEW) {
        return parseExpressiveUri(intent.data)
    }

    return null
}

internal fun parseExpressiveTelegramUrl(rawUrl: String?): ExpressiveIncomingAction? {
    val clean = rawUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val parsed = runCatching { java.net.URI(clean) }.getOrNull() ?: return null
    val scheme = parsed.scheme?.lowercase().orEmpty()
    val host = parsed.host?.lowercase().orEmpty()
    val queryParams = parseQueryParams(parsed.rawQuery)

    if (scheme == "tg") {
        return when (host) {
            "resolve" -> {
                val domain = queryParams["domain"]?.trim()?.removePrefix("@").orEmpty()
                val post = queryParams["post"]?.toIntOrNull() ?: 0
                val start = queryParams["start"]?.trim()?.takeIf { it.isNotEmpty() }
                if (domain.isNotEmpty()) ExpressiveIncomingAction.OpenUsername(domain, post, start) else null
            }
            "openmessage" -> {
                val userId = queryParams["user_id"]?.toLongOrNull() ?: 0L
                val chatId = queryParams["chat_id"]?.toLongOrNull() ?: 0L
                val messageId = queryParams["message_id"]?.toIntOrNull() ?: 0
                val dialogId = when {
                    userId > 0L -> userId
                    chatId > 0L -> -chatId
                    else -> 0L
                }
                if (dialogId != 0L) ExpressiveIncomingAction.OpenChatById(0, dialogId, messageId) else null
            }
            "join" -> {
                val invite = queryParams["invite"]?.trim().orEmpty()
                if (invite.isNotEmpty()) ExpressiveIncomingAction.JoinInviteHash(invite) else null
            }
            "settings" -> ExpressiveIncomingAction.OpenSettings(null)
            "user" -> {
                val id = queryParams["id"]?.toLongOrNull() ?: 0L
                if (id > 0L) ExpressiveIncomingAction.OpenChatById(0, id) else null
            }
            "privatepost" -> {
                val channel = queryParams["channel"]?.toLongOrNull() ?: 0L
                val post = queryParams["post"]?.toIntOrNull() ?: 0
                if (channel > 0L) ExpressiveIncomingAction.OpenPrivateChannelPost(channel, post) else null
            }
            else -> null
        }
    }

    if ((scheme == "http" || scheme == "https") && host in TELEGRAM_HOSTS) {
        val seg = parsed.path?.split('/')?.filter { it.isNotEmpty() }.orEmpty()
        if (seg.isEmpty()) return null
        val first = seg[0]
        val firstLower = first.lowercase()
        val start = queryParams["start"]?.trim()?.takeIf { it.isNotEmpty() }
        return when {
            firstLower == "joinchat" && seg.size >= 2 && seg[1].isNotBlank() ->
                ExpressiveIncomingAction.JoinInviteHash(seg[1].trim())
            first.startsWith("+") && first.length > 1 ->
                ExpressiveIncomingAction.JoinInviteHash(first.substring(1).trim())
            firstLower == "c" && seg.size >= 2 -> {
                val cid = seg[1].toLongOrNull() ?: return null
                val postId = seg.drop(2).lastOrNull()?.toIntOrNull() ?: 0
                if (cid > 0L) ExpressiveIncomingAction.OpenPrivateChannelPost(cid, postId) else null
            }
            firstLower == "s" && seg.size >= 2 -> {
                val username = seg[1].trim().removePrefix("@")
                val postId = seg.getOrNull(2)?.toIntOrNull() ?: 0
                if (username.isNotEmpty()) ExpressiveIncomingAction.OpenUsername(username, postId, start) else null
            }
            firstLower !in RESERVED_TME_PATHS && USERNAME_REGEX.matches(first) -> {
                val postId = seg.getOrNull(1)?.toIntOrNull() ?: 0
                ExpressiveIncomingAction.OpenUsername(first, postId, start)
            }
            else -> null
        }
    }
    return null
}

private fun parseQueryParams(rawQuery: String?): Map<String, String> {
    if (rawQuery.isNullOrBlank()) return emptyMap()
    val result = LinkedHashMap<String, String>()
    for (pair in rawQuery.split('&')) {
        if (pair.isEmpty()) continue
        val idx = pair.indexOf('=')
        val key = if (idx >= 0) pair.substring(0, idx) else pair
        val value = if (idx >= 0 && idx + 1 < pair.length) pair.substring(idx + 1) else ""
        val decodedKey = runCatching { java.net.URLDecoder.decode(key, "UTF-8") }.getOrDefault(key)
        val decodedValue = runCatching { java.net.URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)
        if (decodedKey.isNotEmpty()) result[decodedKey] = decodedValue
    }
    return result
}

internal fun parseExpressiveUri(uri: Uri?): ExpressiveIncomingAction? {
    if (uri == null) return null
    val scheme = uri.scheme?.lowercase().orEmpty()
    val host = uri.host?.lowercase().orEmpty()

    if (scheme == "tg") {
        return when (host) {
            "resolve" -> {
                val domain = uri.getQueryParameter("domain")?.trim()?.removePrefix("@").orEmpty()
                val post = uri.getQueryParameter("post")?.toIntOrNull() ?: 0
                val start = uri.getQueryParameter("start")?.trim()?.takeIf { it.isNotEmpty() }
                if (domain.isNotEmpty()) ExpressiveIncomingAction.OpenUsername(domain, post, start) else null
            }
            "openmessage" -> {
                val userId = uri.getQueryParameter("user_id")?.toLongOrNull() ?: 0L
                val chatId = uri.getQueryParameter("chat_id")?.toLongOrNull() ?: 0L
                val messageId = uri.getQueryParameter("message_id")?.toIntOrNull() ?: 0
                val dialogId = when {
                    userId > 0L -> userId
                    chatId > 0L -> -chatId
                    else -> 0L
                }
                if (dialogId != 0L) {
                    ExpressiveIncomingAction.OpenChatById(UserConfig.selectedAccount, dialogId, messageId)
                } else null
            }
            "join" -> {
                val invite = uri.getQueryParameter("invite")?.trim().orEmpty()
                if (invite.isNotEmpty()) ExpressiveIncomingAction.JoinInviteHash(invite) else null
            }
            "proxy", "socks" -> ExpressiveIncomingAction.OpenSettings(SettingsSubSection.Proxy, uri)
            "settings" -> ExpressiveIncomingAction.OpenSettings(null)
            "user" -> {
                val id = uri.getQueryParameter("id")?.toLongOrNull() ?: 0L
                if (id > 0L) ExpressiveIncomingAction.OpenChatById(UserConfig.selectedAccount, id) else null
            }
            "privatepost" -> {
                val channel = uri.getQueryParameter("channel")?.toLongOrNull() ?: 0L
                val post = uri.getQueryParameter("post")?.toIntOrNull() ?: 0
                if (channel > 0L) ExpressiveIncomingAction.OpenPrivateChannelPost(channel, post) else null
            }
            else -> null
        }
    }

    if ((scheme == "http" || scheme == "https") && host in TELEGRAM_HOSTS) {
        val seg = uri.pathSegments.orEmpty()
        if (seg.isEmpty()) return null
        val first = seg[0]
        val firstLower = first.lowercase()
        return when {
            firstLower == "proxy" || firstLower == "socks" ->
                ExpressiveIncomingAction.OpenSettings(SettingsSubSection.Proxy, uri)
            firstLower == "joinchat" && seg.size >= 2 && seg[1].isNotBlank() ->
                ExpressiveIncomingAction.JoinInviteHash(seg[1].trim())
            first.startsWith("+") && first.length > 1 ->
                ExpressiveIncomingAction.JoinInviteHash(first.substring(1).trim())
            firstLower == "c" && seg.size >= 2 -> {
                val cid = seg[1].toLongOrNull() ?: return null
                val postId = seg.drop(2).lastOrNull()?.toIntOrNull() ?: 0
                if (cid > 0L) ExpressiveIncomingAction.OpenPrivateChannelPost(cid, postId) else null
            }
            firstLower == "s" && seg.size >= 2 -> {
                val username = seg[1].trim().removePrefix("@")
                val postId = seg.getOrNull(2)?.toIntOrNull() ?: 0
                val start = uri.getQueryParameter("start")?.trim()?.takeIf { it.isNotEmpty() }
                if (username.isNotEmpty()) ExpressiveIncomingAction.OpenUsername(username, postId, start) else null
            }
            firstLower == "share" -> {
                val url = uri.getQueryParameter("url")?.trim().orEmpty()
                val text = uri.getQueryParameter("text")?.trim().orEmpty()
                val combined = listOf(url, text).filter { it.isNotEmpty() }.joinToString("\n")
                if (combined.isNotEmpty()) {
                    ExpressiveIncomingAction.OpenShare(
                        ExpressivePendingShare(text = combined, uris = emptyList(), mimeType = "text/plain")
                    )
                } else null
            }
            firstLower !in RESERVED_TME_PATHS && USERNAME_REGEX.matches(first) -> {
                val postId = seg.getOrNull(1)?.toIntOrNull() ?: 0
                val start = uri.getQueryParameter("start")?.trim()?.takeIf { it.isNotEmpty() }
                ExpressiveIncomingAction.OpenUsername(first, postId, start)
            }
            else -> null
        }
    }

    return null
}

private fun buildSelectionFromPeer(
    account: DialogAccount,
    dialogId: Long,
    peer: TLObject?,
    fallbackTitle: String,
    anchorMessageId: Int = 0
): ChatSelection {
    val chat = peer as? TLRPC.Chat
    val kind = when {
        dialogId == account.userId -> PeerKind.Self
        dialogId > 0L -> PeerKind.User
        chat != null && ChatObject.isChannelAndNotMegaGroup(chat) -> PeerKind.Channel
        else -> PeerKind.Group
    }
    val title = if (kind == PeerKind.Self) {
        "收藏消息"
    } else {
        DialogObject.getDialogTitle(peer).ifBlank { fallbackTitle }
    }
    val avatar = if (kind == PeerKind.Self) null else localAvatarFile(account.slot, peer)
    return ChatSelection(account, dialogId, title, kind, avatar, initialAnchorId = anchorMessageId)
}

internal suspend fun resolveDialogSelectionById(
    account: DialogAccount,
    dialogId: Long,
    anchorMessageId: Int = 0
): ChatSelection? {
    if (dialogId == 0L || !account.isCurrent()) return null
    if (dialogId == account.userId) {
        return ChatSelection(account, account.userId, "收藏消息", PeerKind.Self, null, initialAnchorId = anchorMessageId)
    }
    val controller = MessagesController.getInstance(account.slot)
    var peer: TLObject? = if (dialogId > 0L) controller.getUser(dialogId) else controller.getChat(-dialogId)
    if (peer == null) {
        val loaded = withContext(Dispatchers.IO) {
            val storage = MessagesStorage.getInstance(account.slot)
            if (dialogId > 0L) storage.getUserSync(dialogId) else storage.getChatSync(-dialogId)
        }
        if (loaded is TLRPC.User) {
            controller.putUser(loaded, true)
            peer = loaded
        } else if (loaded is TLRPC.Chat) {
            controller.putChat(loaded, true)
            peer = loaded
        }
    }
    if (peer == null) return null
    val fallback = if (dialogId > 0L) "用户 $dialogId" else "会话 ${-dialogId}"
    return buildSelectionFromPeer(account, dialogId, peer, fallback, anchorMessageId)
}

internal suspend fun checkExpressiveInvite(
    account: DialogAccount,
    hash: String
): Pair<ChatSelection?, ExpressiveInvitePreview?> {
    check(account.isCurrent()) { "当前账号状态已切换，请重试。" }
    val cleanHash = hash.trim()
    require(cleanHash.isNotEmpty()) { "无效的邀请链接。" }
    val req = TLRPC.TL_messages_checkChatInvite().apply { this.hash = cleanHash }
    val res = sendExpressiveRpc(account.slot, req)
    val controller = MessagesController.getInstance(account.slot)
    if (res is TLRPC.TL_chatInviteAlready) {
        val chat = res.chat ?: error("未能获取群组或频道信息。")
        controller.putChat(chat, false)
        return buildSelectionFromPeer(account, -chat.id, chat, chat.title.orEmpty().ifBlank { "会话 ${chat.id}" }) to null
    }
    if (res is TLRPC.TL_chatInvitePeek) {
        val chat = res.chat ?: error("未能获取预览信息。")
        controller.putChat(chat, false)
        return buildSelectionFromPeer(account, -chat.id, chat, chat.title.orEmpty().ifBlank { "会话 ${chat.id}" }) to null
    }
    if (res is TLRPC.TL_chatInvite) {
        return null to ExpressiveInvitePreview(
            hash = cleanHash,
            title = res.title.orEmpty().ifBlank { "群组/频道" },
            about = res.about.orEmpty(),
            participantsCount = res.participants_count,
            isChannel = res.channel,
            isBroadcast = res.broadcast,
            requestNeeded = res.request_needed
        )
    }
    error("无法识别的邀请链接响应。")
}

internal suspend fun importExpressiveInvite(
    account: DialogAccount,
    hash: String
): ChatSelection? {
    check(account.isCurrent()) { "当前账号状态已切换，请重试。" }
    val req = TLRPC.TL_messages_importChatInvite().apply { this.hash = hash.trim() }
    val res = sendExpressiveRpc(account.slot, req)
    val updates = when (res) {
        is TLRPC.TL_chatInviteJoinResultOk -> res.updates
        is TLRPC.Updates -> res
        else -> null
    }
    val chat = updates?.chats?.firstOrNull() ?: return null
    MessagesController.getInstance(account.slot).putChat(chat, false)
    return buildSelectionFromPeer(account, -chat.id, chat, chat.title.orEmpty().ifBlank { "会话 ${chat.id}" })
}

internal fun parseExpressiveProxyUri(uri: Uri): SharedConfig.ProxyInfo? {
    val server = uri.getQueryParameter("server")?.trim().orEmpty()
    if (server.isEmpty()) return null
    val secret = uri.getQueryParameter("secret")?.trim().orEmpty()
    val defaultPort = if (secret.isNotEmpty()) 443 else 1080
    val port = uri.getQueryParameter("port")?.trim()?.toIntOrNull() ?: defaultPort
    if (port !in 1..65535) return null
    val user = uri.getQueryParameter("user")?.trim().orEmpty()
    val pass = uri.getQueryParameter("pass")?.trim().orEmpty()
    return SharedConfig.ProxyInfo(server, port, user, pass, secret)
}
