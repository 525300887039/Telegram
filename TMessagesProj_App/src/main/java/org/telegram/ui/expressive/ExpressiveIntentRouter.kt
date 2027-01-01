package org.telegram.ui.expressive

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.telegram.messenger.*
import org.telegram.messenger.voip.VoIPGroupNotification
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import kotlin.math.abs

internal sealed interface ExpressiveIncomingAction {
    val token: Long

    sealed interface AccountTarget : ExpressiveIncomingAction {
        val accountSlot: Int
        val accountKey: String?

        fun matches(account: DialogAccount): Boolean =
            accountSlot == account.slot && (accountKey == null || accountKey == account.key)
    }

    data class OpenChatById(
        override val accountSlot: Int,
        val dialogId: Long,
        val anchorMessageId: Int = 0,
        val topicId: Long = 0L,
        override val accountKey: String? = null,
        override val token: Long = System.nanoTime()
    ) : AccountTarget

    data class OpenUsername(
        val username: String,
        val anchorMessageId: Int = 0,
        val botStartParam: String? = null,
        override val token: Long = System.nanoTime(),
        /** Forum topic from t.me/<group>/<topic>/<msg> or ?thread=. */
        val topicId: Long = 0L,
        /** ?comment=<id>: open the post's comment thread. */
        val commentId: Int = 0
    ) : ExpressiveIncomingAction

    data class OpenPrivateChannelPost(
        val channelId: Long,
        val anchorMessageId: Int = 0,
        override val token: Long = System.nanoTime(),
        val topicId: Long = 0L,
        val commentId: Int = 0
    ) : ExpressiveIncomingAction

    /** t.me/+<digits>: resolve a phone number to a user (not an invite hash). */
    data class ResolvePhone(
        val phone: String,
        override val token: Long = System.nanoTime()
    ) : ExpressiveIncomingAction

    /** t.me/addstickers/<name>, t.me/addemoji/<name>, tg://addstickers?set=<name>. */
    data class OpenStickerSet(
        val shortName: String,
        val emoji: Boolean = false,
        override val token: Long = System.nanoTime()
    ) : ExpressiveIncomingAction

    /**
     * tg://login?token=…: logs another device into this account. Anybody can send such a link, so opening it only
     * explains that a login has to be confirmed by scanning its QR code.
     */
    data class LoginLink(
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
        val accountSlot: Int = -1,
        val callId: Long = 0,
        val invite: VoIPGroupNotification.State? = null,
        override val token: Long = System.nanoTime()
    ) : ExpressiveIncomingAction

    /** Aggregated multi-chat notification: carries only the target account. */
    data class SwitchAccount(
        override val accountSlot: Int,
        override val accountKey: String? = null,
        override val token: Long = System.nanoTime()
    ) : AccountTarget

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
    "voip", "voip_chat" -> ExpressiveIncomingAction.VoipCall()
    "new_dialog" -> ExpressiveIncomingAction.OpenContacts()
    else -> null
}

// Save only the pending route, never an arbitrary Intent, share payload or call action.
internal fun ExpressiveIncomingAction.AccountTarget.savedRoute() = Bundle().apply {
    putInt("slot", accountSlot)
    putString("accountKey", accountKey)
    if (this@savedRoute is ExpressiveIncomingAction.OpenChatById) {
        putLong("dialog", dialogId)
        putLong("topic", topicId)
        putInt("message", anchorMessageId)
    }
}

internal fun restorePendingRoute(state: Bundle): ExpressiveIncomingAction.AccountTarget? {
    val slot = state.getInt("slot", -1)
    if (slot !in 0 until UserConfig.MAX_ACCOUNT_COUNT) return null
    val key = state.getString("accountKey")
    val dialog = state.getLong("dialog")
    return if (dialog == 0L) ExpressiveIncomingAction.SwitchAccount(slot, key)
    else ExpressiveIncomingAction.OpenChatById(slot, dialog, state.getInt("message"), state.getLong("topic"), key)
}

internal fun parseExpressiveIntent(intent: Intent?): ExpressiveIncomingAction? {
    if (intent == null) return null
    if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return null
    val action = intent.action

    if (action == Intent.ACTION_SEND || action == Intent.ACTION_SEND_MULTIPLE) {
        return extractPendingShare(intent)?.let { ExpressiveIncomingAction.OpenShare(it) }
    }

    if (action != null && action.startsWith("com.tmessages.openchat")) {
        val explicitSlot = intent.hasExtra("currentAccount")
        val slot = if (explicitSlot) intent.getIntExtra("currentAccount", -1) else UserConfig.selectedAccount
        if (slot !in 0 until UserConfig.MAX_ACCOUNT_COUNT) return null
        val key = if (intent.hasExtra("expressiveAccountKey")) intent.getStringExtra("expressiveAccountKey") ?: return null else null
        val userId = intent.getLongExtra("userId", intent.getIntExtra("userId", 0).toLong())
        val chatId = intent.getLongExtra("chatId", intent.getIntExtra("chatId", 0).toLong())
        val encId = intent.getIntExtra("encId", 0)
        val topicId = intent.getLongExtra("topicId", intent.getIntExtra("topicId", 0).toLong()).coerceAtLeast(0L)
        val messageId = intent.getIntExtra("messageId", intent.getIntExtra("message_id", 0)).coerceAtLeast(0)
        if (encId != 0) {
            // P2-B6: secret chat notifications open the encrypted dialog.
            return ExpressiveIncomingAction.OpenChatById(slot, DialogObject.makeEncryptedDialogId(encId.toLong()), messageId, 0L, key)
        }
        if (userId > 0L) {
            return ExpressiveIncomingAction.OpenChatById(slot, userId, messageId, 0L, key)
        }
        if (chatId != 0L && chatId != Long.MIN_VALUE) {
            return ExpressiveIncomingAction.OpenChatById(slot, -abs(chatId), messageId, topicId, key)
        }
        // P1-9: grouped notifications only carry currentAccount — open that account's chat list.
        return if (explicitSlot) ExpressiveIncomingAction.SwitchAccount(slot, key) else null
    }

    if (action == "voip_answer") {
        if (!ExpressiveEntryIntent.isCallAnswerIntent(intent)) return null
        val slot = intent.getIntExtra("currentAccount", -1)
        val callId = intent.getLongExtra("call_id", 0)
        if (slot !in 0 until UserConfig.MAX_ACCOUNT_COUNT || callId == 0L) return null
        val invite = if (intent.hasExtra("group_call_invite_msg_id") || intent.hasExtra("groupInviteToken")) {
            VoIPGroupNotification.currentState?.takeIf { it.matchesAction(intent) } ?: return null
        } else null
        return ExpressiveIncomingAction.VoipCall(slot, callId, invite)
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
        parseTgSchemeExtras(host, queryParams)?.let { return it }
        return when (host) {
            "resolve" -> {
                val domain = queryParams["domain"]?.trim()?.removePrefix("@").orEmpty()
                val post = queryParams["post"]?.toIntOrNull() ?: 0
                val topicId = queryParams["thread"]?.toLongOrNull() ?: queryParams["topic"]?.toLongOrNull() ?: 0L
                val commentId = queryParams["comment"]?.toIntOrNull() ?: 0
                val start = queryParams["start"]?.trim()?.takeIf { it.isNotEmpty() }
                if (domain.isNotEmpty()) ExpressiveIncomingAction.OpenUsername(domain, post, start, topicId = topicId, commentId = commentId) else null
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
                val topicId = queryParams["thread"]?.toLongOrNull() ?: queryParams["topic"]?.toLongOrNull() ?: 0L
                val commentId = queryParams["comment"]?.toIntOrNull() ?: 0
                if (channel > 0L) ExpressiveIncomingAction.OpenPrivateChannelPost(channel, post, topicId = topicId, commentId = commentId) else null
            }
            else -> null
        }
    }

    if ((scheme == "http" || scheme == "https") && host in TELEGRAM_HOSTS) {
        val seg = parsed.path?.split('/')?.filter { it.isNotEmpty() }.orEmpty()
        return parseTelegramPathSegments(seg, queryParams)
    }
    return null
}

/** URL-safe Base64 (RFC 4648 §5) decoder that tolerates missing padding; null for malformed input. */
internal fun decodeBase64Url(raw: String): ByteArray? {
    val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
    val clean = raw.trim().trimEnd('=').replace('+', '-').replace('/', '_')
    if (clean.isEmpty() || clean.length % 4 == 1) return null
    val out = java.io.ByteArrayOutputStream(clean.length * 3 / 4)
    var buffer = 0
    var bits = 0
    for (ch in clean) {
        val value = alphabet.indexOf(ch)
        if (value < 0) return null
        buffer = (buffer shl 6) or value
        bits += 6
        if (bits >= 8) {
            bits -= 8
            out.write((buffer shr bits) and 0xFF)
        }
    }
    return out.toByteArray()
}

private val PHONE_LINK_REGEX = Regex("^\\+?\\d{5,20}$")

/**
 * P1-5: shared parser for t.me / telegram.me path segments (used by both the String and Uri entry points):
 * phone links, forum post links (t.me/<g>/<topic>/<msg>, t.me/c/<id>/<topic>/<msg>), ?comment= / ?thread=,
 * sticker / emoji set links.
 */
internal fun parseTelegramPathSegments(seg: List<String>, query: Map<String, String>): ExpressiveIncomingAction? {
    if (seg.isEmpty()) return null
    val first = seg[0]
    val firstLower = first.lowercase()
    val start = query["start"]?.trim()?.takeIf { it.isNotEmpty() }
    val commentId = query["comment"]?.toIntOrNull() ?: 0
    val threadId = query["thread"]?.toLongOrNull() ?: query["topic"]?.toLongOrNull() ?: 0L
    fun postAndTopic(rest: List<String>): Pair<Int, Long> {
        val numbers = rest.mapNotNull { it.toLongOrNull() }
        return when {
            numbers.size >= 2 -> numbers[1].toInt() to numbers[0]
            numbers.size == 1 -> numbers[0].toInt() to threadId
            else -> 0 to threadId
        }
    }
    return when {
        firstLower == "joinchat" && seg.size >= 2 && seg[1].isNotBlank() ->
            ExpressiveIncomingAction.JoinInviteHash(seg[1].trim())
        first.startsWith("+") && first.length > 1 && PHONE_LINK_REGEX.matches(first) ->
            ExpressiveIncomingAction.ResolvePhone(first.substring(1))
        first.startsWith("+") && first.length > 1 ->
            ExpressiveIncomingAction.JoinInviteHash(first.substring(1).trim())
        (firstLower == "addstickers" || firstLower == "addemoji") && seg.size >= 2 && seg[1].isNotBlank() ->
            ExpressiveIncomingAction.OpenStickerSet(seg[1].trim(), emoji = firstLower == "addemoji")
        firstLower == "c" && seg.size >= 2 -> {
            val cid = seg[1].toLongOrNull() ?: return null
            val (postId, topicId) = postAndTopic(seg.drop(2))
            if (cid > 0L) ExpressiveIncomingAction.OpenPrivateChannelPost(cid, postId, topicId = topicId, commentId = commentId) else null
        }
        firstLower == "s" && seg.size >= 2 -> {
            val username = seg[1].trim().removePrefix("@")
            val postId = seg.getOrNull(2)?.toIntOrNull() ?: 0
            if (username.isNotEmpty()) ExpressiveIncomingAction.OpenUsername(username, postId, start) else null
        }
        firstLower !in RESERVED_TME_PATHS && USERNAME_REGEX.matches(first) -> {
            val (postId, topicId) = postAndTopic(seg.drop(1))
            ExpressiveIncomingAction.OpenUsername(first, postId, start, topicId = topicId, commentId = commentId)
        }
        else -> null
    }
}

/** tg:// hosts that need no Uri object (shared by both entry points). */
private fun parseTgSchemeExtras(host: String, query: Map<String, String>): ExpressiveIncomingAction? = when (host) {
    "addstickers", "addemoji" -> query["set"]?.trim()?.takeIf { it.isNotEmpty() }
        ?.let { ExpressiveIncomingAction.OpenStickerSet(it, emoji = host == "addemoji") }
    "login" -> if (query["token"].isNullOrBlank()) null else ExpressiveIncomingAction.LoginLink()
    "resolve" -> {
        val phone = query["phone"]?.trim()?.removePrefix("+").orEmpty()
        if (phone.isNotEmpty() && query["domain"].isNullOrBlank() && phone.all(Char::isDigit)) ExpressiveIncomingAction.ResolvePhone(phone) else null
    }
    else -> null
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
        val tgQuery = runCatching { uri.queryParameterNames.associateWith { uri.getQueryParameter(it).orEmpty() } }.getOrDefault(emptyMap())
        parseTgSchemeExtras(host, tgQuery)?.let { return it }
        return when (host) {
            "resolve" -> {
                val domain = uri.getQueryParameter("domain")?.trim()?.removePrefix("@").orEmpty()
                val post = uri.getQueryParameter("post")?.toIntOrNull() ?: 0
                val topicId = uri.getQueryParameter("thread")?.toLongOrNull() ?: uri.getQueryParameter("topic")?.toLongOrNull() ?: 0L
                val commentId = uri.getQueryParameter("comment")?.toIntOrNull() ?: 0
                val start = uri.getQueryParameter("start")?.trim()?.takeIf { it.isNotEmpty() }
                if (domain.isNotEmpty()) ExpressiveIncomingAction.OpenUsername(domain, post, start, topicId = topicId, commentId = commentId) else null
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
                val topicId = uri.getQueryParameter("thread")?.toLongOrNull() ?: uri.getQueryParameter("topic")?.toLongOrNull() ?: 0L
                val commentId = uri.getQueryParameter("comment")?.toIntOrNull() ?: 0
                if (channel > 0L) ExpressiveIncomingAction.OpenPrivateChannelPost(channel, post, topicId = topicId, commentId = commentId) else null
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
            else -> parseTelegramPathSegments(
                seg,
                runCatching { uri.queryParameterNames.associateWith { uri.getQueryParameter(it).orEmpty() } }.getOrDefault(emptyMap())
            )
        }
    }

    return null
}

/** P1-5: resolves t.me/+<phone> links through contacts.resolvePhone. */
internal suspend fun resolvePhoneSelection(account: DialogAccount, phone: String): ChatSelection {
    check(account.isCurrent()) { ExCommon.accountStateChangedPleaseTryAgain }
    val res = sendExpressiveRpc(account.slot, TLRPC.TL_contacts_resolvePhone().apply { this.phone = phone }) as? TLRPC.TL_contacts_resolvedPeer
        ?: error(ExCommon.noTelegramUserFoundForThis)
    val controller = MessagesController.getInstance(account.slot)
    controller.putUsers(res.users, false)
    controller.putChats(res.chats, false)
    val userId = (res.peer as? TLRPC.TL_peerUser)?.user_id ?: error(ExCommon.noTelegramUserFoundForThis)
    val user = controller.getUser(userId)
    return buildSelectionFromPeer(account, userId, user, ExGroup.user(userId))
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
        Ex.savedMessages
    } else {
        DialogObject.getDialogTitle(peer).ifBlank { fallbackTitle }
    }
    val avatar = if (kind == PeerKind.Self) null else localAvatarFile(account.slot, peer)
    return ChatSelection(account, dialogId, title, kind, avatar, initialAnchorId = anchorMessageId)
}

internal suspend fun resolveDialogSelectionById(
    account: DialogAccount,
    dialogId: Long,
    anchorMessageId: Int = 0,
    topicId: Long = 0L
): ChatSelection? =
    resolveDialogSelectionByIdInternal(account, dialogId, anchorMessageId)?.copy(initialTopicId = topicId.coerceAtLeast(0L))

private suspend fun fetchMissingPeer(account: DialogAccount, dialogId: Long): TLObject? = runCatching {
    // Push-delivered chats may not be in the local database yet: ask the server (access_hash may be 0 for min peers).
    val controller = MessagesController.getInstance(account.slot)
    if (dialogId > 0L) {
        val input = controller.getInputUser(dialogId)?.takeIf { it !is TLRPC.TL_inputUserEmpty }
            ?: TLRPC.TL_inputUser().apply { user_id = dialogId; access_hash = 0L }
        val res = sendExpressiveRpc(account.slot, TLRPC.TL_users_getUsers().apply { id.add(input) })
        (res as? org.telegram.tgnet.Vector<*>)?.objects?.filterIsInstance<TLRPC.User>()?.firstOrNull { it.id == dialogId }
            ?.also { controller.putUser(it, false) }
    } else {
        val chatId = -dialogId
        val input = controller.getInputChannel(chatId)?.takeIf { it !is TLRPC.TL_inputChannelEmpty }
            ?: TLRPC.TL_inputChannel().apply { channel_id = chatId; access_hash = 0L }
        val res = sendExpressiveRpc(account.slot, TLRPC.TL_channels_getChannels().apply { id.add(input) }) as? TLRPC.messages_Chats
        res?.chats?.firstOrNull { it.id == chatId }?.also { controller.putChat(it, false) }
    }
}.getOrNull()

private suspend fun resolveDialogSelectionByIdInternal(
    account: DialogAccount,
    dialogId: Long,
    anchorMessageId: Int = 0
): ChatSelection? {
    if (dialogId == 0L || !account.isCurrent()) return null
    if (dialogId == account.userId) {
        return ChatSelection(account, account.userId, Ex.savedMessages, PeerKind.Self, null, initialAnchorId = anchorMessageId)
    }
    val controller = MessagesController.getInstance(account.slot)
    if (isSecretDialog(dialogId)) {
        if (secretChatOf(account.slot, dialogId) == null) {
            withContext(Dispatchers.IO) { controller.getEncryptedChatDB(DialogObject.getEncryptedChatId(dialogId), true) }
        }
        val secretUser = secretChatUser(account.slot, dialogId) ?: return null
        return ChatSelection(account, dialogId, secretChatTitle(account.slot, dialogId), PeerKind.User,
            localAvatarFile(account.slot, secretUser), initialAnchorId = anchorMessageId)
    }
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
    if (peer == null) peer = fetchMissingPeer(account, dialogId)
    if (peer == null) return null
    val fallback = if (dialogId > 0L) ExGroup.user(dialogId) else ExCommon.chat(-dialogId)
    return buildSelectionFromPeer(account, dialogId, peer, fallback, anchorMessageId)
}

internal suspend fun checkExpressiveInvite(
    account: DialogAccount,
    hash: String
): Pair<ChatSelection?, ExpressiveInvitePreview?> {
    check(account.isCurrent()) { ExCommon.accountStateChangedPleaseTryAgain }
    val cleanHash = hash.trim()
    require(cleanHash.isNotEmpty()) { ExCommon.invalidInviteLink }
    val req = TLRPC.TL_messages_checkChatInvite().apply { this.hash = cleanHash }
    val res = sendExpressiveRpc(account.slot, req)
    val controller = MessagesController.getInstance(account.slot)
    if (res is TLRPC.TL_chatInviteAlready) {
        val chat = res.chat ?: error(ExCommon.couldnTFetchGroupOrChannel)
        controller.putChat(chat, false)
        return buildSelectionFromPeer(account, -chat.id, chat, chat.title.orEmpty().ifBlank { ExCommon.chat(chat.id) }) to null
    }
    if (res is TLRPC.TL_chatInvitePeek) {
        val chat = res.chat ?: error(ExCommon.couldnTFetchPreviewInfo)
        controller.putChat(chat, false)
        return buildSelectionFromPeer(account, -chat.id, chat, chat.title.orEmpty().ifBlank { ExCommon.chat(chat.id) }) to null
    }
    if (res is TLRPC.TL_chatInvite) {
        return null to ExpressiveInvitePreview(
            hash = cleanHash,
            title = res.title.orEmpty().ifBlank { ExCommon.groupChannel },
            about = res.about.orEmpty(),
            participantsCount = res.participants_count,
            isChannel = res.channel,
            isBroadcast = res.broadcast,
            requestNeeded = res.request_needed
        )
    }
    error(ExCommon.unrecognizedInviteLinkResponse)
}

internal suspend fun importExpressiveInvite(
    account: DialogAccount,
    hash: String
): ChatSelection? {
    check(account.isCurrent()) { ExCommon.accountStateChangedPleaseTryAgain }
    val req = TLRPC.TL_messages_importChatInvite().apply { this.hash = hash.trim() }
    val res = sendExpressiveRpc(account.slot, req)
    if (res is TLRPC.TL_chatInviteJoinResultWebView) error(ExCommon.verificationInTheBotSMini)
    val chat = takeJoinedChat(account.slot, (res as? TLRPC.TL_chatInviteJoinResultOk)?.updates ?: res as? TLRPC.Updates) ?: return null
    return buildSelectionFromPeer(account, -chat.id, chat, chat.title.orEmpty().ifBlank { ExCommon.chat(chat.id) })
}

/** Takes the chat that [updates] say was joined into the list of chats. Null if they name none. */
internal fun takeJoinedChat(slot: Int, updates: TLRPC.Updates?): TLRPC.Chat? {
    val chat = updates?.chats?.firstOrNull() ?: return null
    val controller = MessagesController.getInstance(slot)
    chat.left = false
    chat.kicked = false
    controller.putUsers(updates.users, false)
    controller.putChats(updates.chats, false)
    // They bring the row of the list: with the message that says who joined, or for a channel with what it has posted.
    controller.processUpdates(updates, false)
    controller.loadFullChat(chat.id, 0, true)
    NotificationCenter.getInstance(slot).postNotificationName(NotificationCenter.dialogsNeedReload)
    return chat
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
    return newProxyInfo(server, port, user, pass, secret)
}
