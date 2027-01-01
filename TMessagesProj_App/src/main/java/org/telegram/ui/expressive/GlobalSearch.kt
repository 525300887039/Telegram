package org.telegram.ui.expressive

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import org.telegram.messenger.*
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Two or more characters, or a single CJK character (including supplementary Han), may search the cloud. */
internal fun cloudDialogQueryAllowed(query: String): Boolean {
    val trimmed = query.trim()
    if (trimmed.isEmpty()) return false
    val count = Character.codePointCount(trimmed, 0, trimmed.length)
    return count >= 2 || (count == 1 && isCjkCodePoint(trimmed.codePointAt(0)))
}

/** Matches Unicode scripts HAN, HIRAGANA, KATAKANA, and HANGUL without requiring API 24+ Character.UnicodeScript. */
private fun isCjkCodePoint(codePoint: Int): Boolean = when (codePoint) {
    // Han (BMP + Supplementary Planes B..I + Compatibility & Radicals)
    in 0x2E80..0x2EFF,
    in 0x2F00..0x2FDF,
    0x3005,
    0x3007,
    in 0x3021..0x3029,
    in 0x3038..0x303B,
    in 0x3400..0x4DBF,
    in 0x4E00..0x9FFF,
    in 0xF900..0xFAFF,
    in 0x20000..0x2A6DF,
    in 0x2A700..0x2B73F,
    in 0x2B740..0x2B81F,
    in 0x2B820..0x2CEAF,
    in 0x2CEB0..0x2EBEF,
    in 0x2EBF0..0x2EE5F,
    in 0x2F800..0x2FA1F,
    in 0x30000..0x3134F,
    in 0x31350..0x323AF -> true
    // Hiragana
    in 0x3041..0x3096,
    in 0x309D..0x309F,
    in 0x1B001..0x1B11F,
    0x1B132,
    in 0x1B150..0x1B152,
    0x1F200 -> true
    // Katakana
    in 0x30A1..0x30FA,
    in 0x30FD..0x30FF,
    in 0x31F0..0x31FF,
    in 0x32D0..0x32FE,
    in 0x3300..0x3357,
    in 0xFF66..0xFF6F,
    in 0xFF71..0xFF9D,
    in 0x1AFF0..0x1AFFE,
    0x1B000,
    in 0x1B120..0x1B122,
    0x1B155,
    in 0x1B164..0x1B167 -> true
    // Hangul
    in 0x1100..0x11FF,
    in 0x302E..0x302F,
    in 0x3131..0x318E,
    in 0x3200..0x321E,
    in 0x3260..0x327E,
    in 0xA960..0xA97C,
    in 0xAC00..0xD7A3,
    in 0xD7B0..0xD7FB,
    in 0xFFA0..0xFFDC -> true
    else -> false
}

internal enum class GlobalSearchTab(val label: String) {
    Messages("消息"),
    Media("媒体"),
    Links("链接")
}

internal data class GlobalSearchPeer(
    val dialogId: Long,
    val name: String,
    val subtitle: String = "",
    val kind: PeerKind = PeerKind.User,
    val avatarFile: File? = null
) {
    fun toDialogRow(): DialogRow = DialogRow(
        id = dialogId,
        name = name,
        count = 0,
        marked = false,
        preview = subtitle,
        kind = kind,
        avatarFile = avatarFile
    )
}

internal data class GlobalSearchMessage(
    val dialogId: Long,
    val dialogName: String,
    val kind: PeerKind = PeerKind.User,
    val avatarFile: File? = null,
    val messageId: Int,
    val snippet: String,
    val time: String = ""
) {
    fun toDialogRow(): DialogRow = DialogRow(
        id = dialogId,
        name = dialogName,
        count = 0,
        marked = false,
        preview = snippet,
        time = time,
        kind = kind,
        avatarFile = avatarFile
    )
}

internal data class GlobalMessageCursor(
    val offsetRate: Int = 0,
    val offsetPeer: TLRPC.InputPeer? = null,
    val offsetId: Int = 0
)

internal data class GlobalMessagesPage(
    val items: List<GlobalSearchMessage> = emptyList(),
    val nextCursor: GlobalMessageCursor? = null,
    val reachedEnd: Boolean = true
)

internal class GlobalSearchProvider(
    val isOnline: () -> Boolean = { true },
    val searchPeers: suspend (String) -> List<GlobalSearchPeer> = { emptyList() },
    val searchMessages: suspend (String, GlobalSearchTab, GlobalMessageCursor?) -> GlobalMessagesPage = { _, _, _ -> GlobalMessagesPage() }
)

private suspend fun sendGlobalSearchRequest(account: DialogAccount, request: TLObject, timeoutMillis: Long = 20_000): TLObject =
    sendGuardedRpc(account.slot, request, "云端搜索失败", "账号或锁定状态已变化，请重新搜索。", { account.isActive() }, timeoutMillis)

internal fun nativeGlobalSearchProvider(account: DialogAccount): GlobalSearchProvider {
    val controller = MessagesController.getInstance(account.slot)
    fun putSafePeers(users: ArrayList<TLRPC.User>, chats: ArrayList<TLRPC.Chat>) {
        controller.putUsers(users, false)
        controller.putChats(ArrayList(chats.filter { it !is TLRPC.TL_community }), false)
    }
    return GlobalSearchProvider(
        isOnline = {
            if (!account.isActive()) false
            else {
                val state = ConnectionsManager.getInstance(account.slot).connectionState
                state != ConnectionsManager.ConnectionStateWaitingForNetwork
            }
        },
        searchPeers = { rawQuery ->
            val q = rawQuery.trim()
            if (!cloudDialogQueryAllowed(q)) return@GlobalSearchProvider emptyList()
            val req = TLRPC.TL_contacts_search().apply {
                this.q = q
                this.limit = 20
            }
            val response = try {
                sendGlobalSearchRequest(account, req) as? TLRPC.TL_contacts_found
                    ?: error("联系人搜索结果格式异常。")
            } catch (timeout: TimeoutCancellationException) {
                error("全局联系人搜索超时，请重试。")
            } catch (cancelled: CancellationException) {
                throw cancelled
            }
            currentCoroutineContext().ensureActive()
            check(account.isActive()) { "账号或锁定状态已变化。" }
            putSafePeers(response.users, response.chats)
            val seen = HashSet<Long>()
            val peers = (response.my_results + response.results)
            peers.mapNotNull { peer ->
                val did = DialogObject.getPeerDialogId(peer)
                if (did == 0L || !seen.add(did)) return@mapNotNull null
                val user = if (did > 0) controller.getUser(did) else null
                val chat = if (did < 0) controller.getChat(-did) else null
                if (chat is TLRPC.TL_community) return@mapNotNull null
                if (AdFreeController.isEnabled() && chat != null && chat.scam) return@mapNotNull null
                val obj: TLObject = user ?: chat ?: return@mapNotNull null
                val kind = when {
                    did == account.userId -> PeerKind.Self
                    chat != null && ChatObject.isChannelAndNotMegaGroup(chat) -> PeerKind.Channel
                    chat != null -> PeerKind.Group
                    else -> PeerKind.User
                }
                val title = if (kind == PeerKind.Self) "收藏消息" else DialogObject.getDialogTitle(obj).ifBlank { "会话 $did" }
                val username = (UserObject.getPublicUsername(user) ?: ChatObject.getPublicUsername(chat))?.let { "@$it" }
                    ?: when (kind) {
                        PeerKind.Channel -> "公开频道"
                        PeerKind.Group -> "群组"
                        PeerKind.Self -> "个人云端收藏"
                        PeerKind.User -> "用户"
                    }
                GlobalSearchPeer(
                    dialogId = did,
                    name = title,
                    subtitle = username,
                    kind = kind,
                    avatarFile = if (kind == PeerKind.Self) null else localAvatarFile(account.slot, obj)
                )
            }
        },
        searchMessages = { rawQuery, tab, cursor ->
            val q = rawQuery.trim()
            if (!cloudDialogQueryAllowed(q)) return@GlobalSearchProvider GlobalMessagesPage()
            val req = TLRPC.TL_messages_searchGlobal().apply {
                this.q = q
                this.limit = 20
                this.filter = when (tab) {
                    GlobalSearchTab.Messages -> TLRPC.TL_inputMessagesFilterEmpty()
                    GlobalSearchTab.Media -> TLRPC.TL_inputMessagesFilterPhotoVideo()
                    GlobalSearchTab.Links -> TLRPC.TL_inputMessagesFilterUrl()
                }
                this.offset_rate = cursor?.offsetRate ?: 0
                this.offset_peer = cursor?.offsetPeer ?: TLRPC.TL_inputPeerEmpty()
                this.offset_id = cursor?.offsetId ?: 0
            }
            val response = try {
                sendGlobalSearchRequest(account, req) as? TLRPC.messages_Messages
                    ?: error("云端消息搜索结果格式异常。")
            } catch (timeout: TimeoutCancellationException) {
                error("云端消息搜索超时，请重试。")
            } catch (cancelled: CancellationException) {
                throw cancelled
            }
            currentCoroutineContext().ensureActive()
            check(account.isActive()) { "账号或锁定状态已变化。" }
            putSafePeers(response.users, response.chats)
            val ignoredRestrictions = ignoredRestrictionReasonsForAccount(account.slot)
            val hidden = LocalAdFilter.getInstance(account.slot).hiddenInBatch(0L, response.messages, false)
            val items = response.messages.mapNotNull { msg ->
                if (msg in hidden) return@mapNotNull null
                val did = DialogObject.getPeerDialogId(msg.peer_id)
                if (did == 0L) return@mapNotNull null
                val user = if (did > 0) controller.getUser(did) else null
                val chat = if (did < 0) controller.getChat(-did) else null
                if (chat is TLRPC.TL_community) return@mapNotNull null
                val obj: TLObject? = user ?: chat
                val kind = when {
                    did == account.userId -> PeerKind.Self
                    chat != null && ChatObject.isChannelAndNotMegaGroup(chat) -> PeerKind.Channel
                    chat != null -> PeerKind.Group
                    else -> PeerKind.User
                }
                val title = if (kind == PeerKind.Self) "收藏消息" else DialogObject.getDialogTitle(obj).ifBlank { "会话 $did" }
                val safe = cachedMessage(msg, msg.id, msg.date, msg.out, msg.ttl_period, ignoredRestrictions)
                GlobalSearchMessage(
                    dialogId = did,
                    dialogName = title,
                    kind = kind,
                    avatarFile = if (kind == PeerKind.Self) null else localAvatarFile(account.slot, obj),
                    messageId = msg.id,
                    snippet = safe.text.replace('\n', ' ').trim(),
                    time = formatDialogTime(msg.date)
                )
            }
            val lastMsg = response.messages.lastOrNull()
            val nextRate = (response as? TLRPC.TL_messages_messagesSlice)?.next_rate ?: 0
            val nextPeer = lastMsg?.let { controller.getInputPeer(DialogObject.getPeerDialogId(it.peer_id)) }
            val reachedEnd = response.messages.size < 20 || response is TLRPC.TL_messages_messages || lastMsg == null || nextPeer == null
            GlobalMessagesPage(
                items = items,
                nextCursor = if (reachedEnd) null else GlobalMessageCursor(nextRate, nextPeer, lastMsg.id),
                reachedEnd = reachedEnd
            )
        }
    )
}
