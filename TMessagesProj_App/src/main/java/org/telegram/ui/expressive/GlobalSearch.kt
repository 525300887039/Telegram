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

/** A single character, including a supplementary Han character, stays on the device. */
internal fun cloudDialogQueryAllowed(query: String): Boolean = query.trim().let { Character.codePointCount(it, 0, it.length) >= 2 }

internal enum class GlobalSearchTab(val label: String) {
    Messages(Ex.tabChats),
    Media(ExCommon.media),
    Links(ExChat.link)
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
    sendGuardedRpc(account.slot, request, ExCommon.cloudSearchFailed, ExCommon.accountOrLockStateChangedPlease, { account.isActive() }, timeoutMillis)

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
                    ?: error(ExCommon.invalidContactSearchResponse)
            } catch (timeout: TimeoutCancellationException) {
                error(ExCommon.globalContactSearchTimedOutPlease)
            } catch (cancelled: CancellationException) {
                throw cancelled
            }
            currentCoroutineContext().ensureActive()
            check(account.isActive()) { ExGroup.accountOrLockStateChanged }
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
                val title = if (kind == PeerKind.Self) Ex.savedMessages else DialogObject.getDialogTitle(obj).ifBlank { ExCommon.chat(did) }
                val username = (UserObject.getPublicUsername(user) ?: ChatObject.getPublicUsername(chat))?.let { "@${it}" }
                    ?: when (kind) {
                        PeerKind.Channel -> ExCommon.publicChannel
                        PeerKind.Group -> ExSettings.group
                        PeerKind.Self -> ExCommon.personalCloudStorage
                        PeerKind.User -> ExCommon.user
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
                    ?: error(ExCommon.invalidCloudMessageSearchResponse)
            } catch (timeout: TimeoutCancellationException) {
                error(ExCommon.cloudMessageSearchTimedOutPlease)
            } catch (cancelled: CancellationException) {
                throw cancelled
            }
            currentCoroutineContext().ensureActive()
            check(account.isActive()) { ExGroup.accountOrLockStateChanged }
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
                val title = if (kind == PeerKind.Self) Ex.savedMessages else DialogObject.getDialogTitle(obj).ifBlank { ExCommon.chat(did) }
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
