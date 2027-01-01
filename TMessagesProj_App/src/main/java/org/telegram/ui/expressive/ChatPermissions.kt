package org.telegram.ui.expressive

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.telegram.messenger.*
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_forum
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

// Updating means the transport is connected while Telegram applies account updates.
internal fun permissionConnectionReady(state: Int): Boolean =
    state == ConnectionsManager.ConnectionStateConnected || state == ConnectionsManager.ConnectionStateUpdating

/** Whether the account on [slot] is connected. */
internal fun accountConnected(slot: Int): Boolean = permissionConnectionReady(ConnectionsManager.getInstance(slot).connectionState)

/** The address of a chat for requests to the server, or null while it is not known. */
internal fun MessagesController.inputPeerOrNull(dialogId: Long): TLRPC.InputPeer? =
    getInputPeer(dialogId)?.takeUnless { it is TLRPC.TL_inputPeerEmpty }

internal val CHAT_PERMISSION_WAITING: String get() = ExChat.noInternetConnectionCanTSend
internal val CHAT_PERMISSION_CHECKING: String get() = ExChat.checkingSendPermissions
/** The answer to the send button. Nothing went out, and nothing goes out by itself later. */
internal val NOT_SENT_OFFLINE: String get() = ExChat.noInternetConnectionNotSentYour

/** The generation also separates logins to the same slot and user within a single second. */
internal data class PermissionTarget(val key: ChatKey, val loginGeneration: Long) {
    fun isCurrent(): Boolean = key.account.userId > 0 && key.account.isActive() &&
        MessagesController.getInstance(key.account.slot).permissionLoginGeneration == loginGeneration
}

/** UI thread only. Retain just an outstanding check's identity, never peer data or a screen callback. */
internal class PendingPermissionChecks {
    private val pending = mutableStateMapOf<PermissionTarget, Any>()
    private val retry = Any()

    // A cancelled or failed share can leave the same chat visible in another pane.
    fun fail(target: PermissionTarget, ticket: Any) {
        if (pending[target] === ticket) pending[target] = retry
    }

    fun needsRetry(target: PermissionTarget?) = this[target] === retry

    fun forgetPreviousLogin(target: PermissionTarget) {
        val account = target.key.account
        pending.keys.filter {
            it.key.account.slot == account.slot && (it.key.account != account || it.loginGeneration != target.loginGeneration)
        }.forEach { pending.remove(it) }
    }

    operator fun get(target: PermissionTarget?): Any? = target?.let { pending[it] }

    fun invalidate(target: PermissionTarget?): Any? = target?.let { key ->
        Any().also { pending[key] = it }
    }

    fun complete(target: PermissionTarget?, ticket: Any?): Boolean {
        if (target == null) return true
        if (ticket == null || ticket === retry || pending[target] !== ticket) return false
        pending.remove(target)
        return true
    }
}

private val pendingPermissionChecks = PendingPermissionChecks()

/** A share or profile may outlive the chat that left a pending check. Only its own fresh result can clear it. */
internal suspend fun verifyIndependentPermissions(
    target: PermissionTarget, current: () -> Boolean,
    checks: PendingPermissionChecks = pendingPermissionChecks,
    unblock: (suspend () -> Unit)? = null,
    fetch: suspend (forceRefresh: Boolean, ticket: Any) -> Unit
) {
    currentCoroutineContext().ensureActive()
    check(current()) { ExChat.accountLockStateOrTargetChanged }
    checks.forgetPreviousLogin(target)
    val force = unblock != null || checks[target] != null
    val ticket = checkNotNull(checks.invalidate(target))
    try {
        if (unblock != null) {
            unblock()
            currentCoroutineContext().ensureActive()
            check(current() && checks[target] === ticket) { ExChat.unblockStatusIsUnconfirmedPleaseCheck }
        }
        fetch(force, ticket)
        currentCoroutineContext().ensureActive()
        check(current() && checks.complete(target, ticket)) { ExChat.permissionsChangedPleaseCheckAgain }
    } catch (failure: Throwable) {
        checks.fail(target, ticket)
        throw failure
    }
}

/** Only an active chat may start a request. Reconnecting never queues a send. */
internal class ChatPermissions(
    private val current: () -> Boolean,
    initialReady: Boolean = false,
    initiallyConnected: Boolean = true,
    private val target: PermissionTarget? = null,
    private val checks: PendingPermissionChecks = pendingPermissionChecks,
    private val connectedNow: () -> Boolean = { true },
    private val metadataAvailable: () -> Boolean = { true },
    private val disconnectGeneration: () -> Long = { 0L },
    private val fetch: suspend (forceRefresh: Boolean) -> Unit
) {
    var loading by mutableStateOf(false); private set
    private var loadError by mutableStateOf<String?>(null)
    var error: String?
        get() = loadError ?: if (active == true && !waitingForConnection && !loading && checks.needsRetry(target))
            ExChat.permissionCheckDidnTFinishPlease else null
        private set(value) { loadError = value }
    var waitingForConnection by mutableStateOf(!initiallyConnected); private set
    var revision by mutableIntStateOf(0); private set
    var refreshRequest by mutableIntStateOf(0); private set
    private var verified by mutableStateOf(initialReady && initiallyConnected && checks[target] == null)
    private var active by mutableStateOf<Boolean?>(null)
    private var closed by mutableStateOf(false)
    private var verifiedConnection = disconnectGeneration()
    private val verifiedTarget: Boolean get() = verified && checks[target] == null && verifiedConnection == disconnectGeneration()
    val ready: Boolean get() = !closed && active != false && verifiedTarget

    /** Already confirmed only. The caller also checks nativeSendRestriction for the actual payload kind. */
    val readyForSubmission: Boolean get() = verifiedTarget && !waitingForConnection && current() &&
        connectedNow() && metadataAvailable()
    private var refreshRequired = !initiallyConnected || checks[target] != null
    private var generation = 0L
    private var request: Job? = null

    init {
        // A partial load can populate the controller before it fails or is cancelled.
        if (!initiallyConnected || !initialReady && checks[target] == null) checks.invalidate(target)
    }

    fun sendRestriction(): String? {
        if (closed || !current()) return ExChat.accountOrLockStateChangedPlease
        // A tap can precede the connection notification. Record the missed transition now.
        if (!waitingForConnection && !connectedNow()) onConnection(active != false, connected = false)
        if (ready && !metadataAvailable()) requestRefresh()
        return when {
            waitingForConnection -> CHAT_PERMISSION_WAITING
            active == false -> ExChat.returnToTheCurrentChatBefore
            !ready -> error ?: CHAT_PERMISSION_CHECKING
            else -> null
        }
    }

    /** Record every transition, even in the background. Only a visible chat starts a request. */
    fun onConnection(active: Boolean, connected: Boolean): Boolean {
        if (closed) return false
        val waiting = !connected
        val changed = this.active != active || waitingForConnection != waiting
        this.active = active
        if (waiting && !waitingForConnection) checks.invalidate(target)
        waitingForConnection = waiting
        if (waiting) {
            refreshRequired = true
            verified = false
            error = null
        }
        if (!active || waiting || !current()) {
            cancelLoad()
            return false
        }
        return changed && !ready && !loading
    }

    private fun cancelLoad() {
        generation++
        val previous = request
        request = null
        loading = false
        previous?.cancel()
    }

    suspend fun load(timeoutMillis: Long = 20_000) {
        if (closed || active == false || waitingForConnection || loading || ready || !current()) return
        if (!connectedNow()) {
            onConnection(active != false, connected = false)
            return
        }
        val attempt = ++generation
        val connection = disconnectGeneration()
        val force = refreshRequired || checks[target] != null || verifiedConnection != connection
        val ticket = checks.invalidate(target)
        verified = false
        refreshRequired = true
        loading = true
        error = null
        try {
            val completed = withTimeoutOrNull(timeoutMillis) {
                // Cancel only this check, never the caller (e.g. joining a group).
                request = currentCoroutineContext()[Job]
                fetch(force)
                true
            }
            currentCoroutineContext().ensureActive()
            if (attempt != generation || !current()) return
            when {
                !connectedNow() -> onConnection(active != false, connected = false)
                connection != disconnectGeneration() -> error = ExChat.networkReconnectedPleaseReCheckPermissions
                completed != true -> error = ExChat.loadingPermissionsTimedOutCheckConnection
                !metadataAvailable() -> error = ExChat.sendPermissionsAreIncompletePleaseTry
                !checks.complete(target, ticket) -> error = ExChat.permissionsChangedPleaseTryAgain
                else -> {
                    refreshRequired = false
                    verifiedConnection = connection
                    verified = true
                    revision++
                }
            }
        } catch (cancelled: CancellationException) {
            if (attempt == generation) throw cancelled
            currentCoroutineContext().ensureActive()
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            if (attempt == generation && current()) {
                if (!connectedNow()) onConnection(active != false, connected = false)
                else error = failureText(failure, ExChat.couldnTLoadPermissions)
            }
        } finally {
            if (attempt == generation) {
                request = null
                loading = false
            }
        }
    }

    private fun invalidate() {
        cancelLoad()
        checks.invalidate(target)
        refreshRequired = true
        verified = false
        error = null
    }

    suspend fun reload(timeoutMillis: Long = 20_000) {
        if (closed || !current()) return
        invalidate()
        load(timeoutMillis)
    }

    fun requestRefresh() {
        if (closed || !current()) return
        invalidate()
        refreshRequest++
    }

    fun pause() { onConnection(active = false, connected = !waitingForConnection && connectedNow()) }
    fun close() { pause(); closed = true }
}

@Composable
internal fun rememberChatPermissions(key: ChatKey, metadata: PermissionMetadata): ChatPermissions = remember(key, metadata) {
    val slot = key.account.slot
    val controller = MessagesController.getInstance(slot)
    val target = PermissionTarget(key, controller.permissionLoginGeneration)
    if (key.account.isCurrent()) pendingPermissionChecks.forgetPreviousLogin(target)
    metadata.bind(target)
    val connected = { accountConnected(slot) }
    ChatPermissions(
        current = { metadata.target == target && target.isCurrent() },
        initialReady = isPermissionMetadataCached(key),
        initiallyConnected = connected(),
        target = target,
        connectedNow = connected,
        metadataAvailable = { isPermissionMetadataCached(key) },
        disconnectGeneration = { ConnectionsManager.getInstance(slot).disconnectGeneration }
    ) { refresh -> loadPermissionMetadata(key, metadata, forceRefresh = refresh, ticket = pendingPermissionChecks[target]) }
}

@Composable
internal fun ChatPermissionEffect(key: ChatKey, permissions: ChatPermissions, active: Boolean) {
    val slot = key.account.slot
    val manager = ConnectionsManager.getInstance(slot)
    ChatPermissionEffect(key, permissions, active, NotificationCenter.getInstance(slot)) { manager.connectionState }
}

@Composable
internal fun ChatPermissionEffect(
    key: ChatKey, permissions: ChatPermissions, active: Boolean,
    center: NotificationCenter, connectionState: () -> Int
) {
    val scope = rememberCoroutineScope()
    val currentState by rememberUpdatedState(connectionState)
    DisposableEffect(key, permissions, active, center, permissions.refreshRequest) {
        val slot = key.account.slot
        fun update() {
            if (permissions.onConnection(active, permissionConnectionReady(currentState()))) {
                scope.launch(start = CoroutineStart.UNDISPATCHED) { permissions.load() }
            }
        }
        // A disconnect and reconnect can arrive before the next composition. Invalidate immediately.
        val observer = NotificationCenter.NotificationCenterDelegate { _, account, _ ->
            if (account == slot) update()
        }
        center.addObserver(observer, NotificationCenter.didUpdateConnectionState)
        update()
        onDispose {
            center.removeObserver(observer, NotificationCenter.didUpdateConnectionState)
            permissions.pause()
        }
    }
}

internal class PermissionMetadata {
    // Only standalone preparations can supply a fallback. A bound chat always reads the live controller.
    var userFull: TLRPC.UserFull? = null
    var target: PermissionTarget? = null
        private set

    fun bind(value: PermissionTarget) {
        check(target == null || target == value) { ExChat.accountOrChatChangedPleaseReopen }
        target = value
        userFull = null
    }

    fun fullFor(userId: Long, current: TLRPC.UserFull?): TLRPC.UserFull? =
        (if (target == null) userFull ?: current else current)?.takeIf { it.id == userId }
}

internal fun needsPermissionCheck(target: PermissionTarget): Boolean = pendingPermissionChecks[target] != null

/** Compare both replacement and in-place changes while users.getFullUser is in flight. */
internal class UserPermissionSnapshot(
    user: TLRPC.User, private val full: TLRPC.UserFull?, private val peerBlocked: Boolean
) {
    private val userId = user.id
    private val deleted = user.deleted
    private val premium = user.contact_require_premium
    private val stars = user.send_paid_messages_stars
    private val fullBlocked = full?.blocked
    private val fullPremium = full?.contact_require_premium
    private val fullStars = full?.send_paid_messages_stars

    fun matches(user: TLRPC.User?, current: TLRPC.UserFull?, blocked: Boolean): Boolean =
        user != null && user !is TLRPC.TL_userEmpty && user.id == userId && user.deleted == deleted &&
            user.contact_require_premium == premium && user.send_paid_messages_stars == stars &&
            current === full && current?.blocked == fullBlocked && current?.contact_require_premium == fullPremium &&
            current?.send_paid_messages_stars == fullStars && blocked == peerBlocked
}

/** Only permission and routing fields matter here. Read counters may advance during either request. */
internal class GroupPermissionSnapshot(
    private val chat: TLRPC.Chat, private val full: TLRPC.ChatFull?,
    private val topic: TLRPC.TL_forumTopic?, private val blocked: Boolean
) {
    private val admin = chat.admin_rights
    private val personal = chat.banned_rights
    private val defaults = chat.default_banned_rights
    private val sender = full?.default_send_as

    // The native controller also edits these objects in place, sometimes before recomputing flags.
    private fun TLRPC.TL_chatBannedRights.sendFields() = listOf<Any>(
        flags, until_date, view_messages, send_messages, send_media, send_plain, send_stickers, send_gifs,
        send_games, send_inline, embed_links, send_polls, send_photos, send_videos, send_roundvideos,
        send_audios, send_voices, send_docs, manage_topics
    )

    private fun fields() = listOf<Any?>(
        chat.id, chat.version, chat.access_hash, chat.min, chat.creator, chat.left, chat.kicked, chat.deactivated,
        chat.join_to_send, chat.join_request, chat.broadcast, chat.megagroup, chat.gigagroup, chat.forum,
        chat.restricted, chat.until_date, chat.signatures, chat.signature_profiles,
        chat.monoforum, chat.slowmode_enabled, chat.noforwards, chat.send_paid_messages_stars,
        admin?.flags, admin?.post_messages, admin?.anonymous, admin?.manage_topics, admin?.manage_direct_messages,
        personal?.sendFields(), defaults?.sendFields(), full?.id, full?.blocked, full?.slowmode_seconds,
        full?.slowmode_next_send_date, full?.send_paid_messages_stars, full?.boosts_applied, full?.boosts_unrestrict,
        sender?.user_id, sender?.chat_id, sender?.channel_id, topic?.id, topic?.closed, topic?.hidden, topic?.title
    )

    private val before = fields()
    fun matches(
        current: TLRPC.Chat?, currentFull: TLRPC.ChatFull?, currentTopic: TLRPC.TL_forumTopic?, peerBlocked: Boolean
    ): Boolean = current === chat && currentFull === full && currentTopic === topic && peerBlocked == blocked &&
        chat.admin_rights === admin && chat.banned_rights === personal && chat.default_banned_rights === defaults &&
        full?.default_send_as === sender && fields() == before
}

internal fun permissionIdentityValid(key: ChatKey) = dialogAccountIdentityValid(key.account)

internal fun isPermissionMetadataCached(key: ChatKey): Boolean {
    if (!permissionIdentityValid(key)) return false
    val controller = MessagesController.getInstance(key.account.slot)
    // P2-B6: secret chats need only the local encrypted-chat record.
    if (isSecretDialog(key.dialogId)) return secretChatOf(key.account.slot, key.dialogId) != null
    if (key.dialogId > 0L) {
        controller.getUser(key.dialogId) ?: return false
        if (key.dialogId == key.account.userId) return true
        return controller.getUserFull(key.dialogId)?.id == key.dialogId
    }
    val chat = controller.getChat(-key.dialogId) ?: return false
    if (chat is TLRPC.TL_community || chat.id != -key.dialogId) return false
    if (!key.isCommentThread && key.topicId != 0L && !ChatObject.isForum(chat) && !ChatObject.isMonoForum(chat)) return false
    if (!key.isCommentThread && ChatObject.isChannel(chat) && chat.left && !chat.kicked && !chat.deactivated) return true
    if (controller.getChatFull(chat.id)?.id != chat.id) return false
    if (ChatObject.isForum(chat) && !ChatObject.isMonoForum(chat) && !key.isCommentThread) {
        val topics = controller.topicsController
        return if (key.topicId != 0L) topics.findTopic(chat.id, key.topicId)?.id?.toLong() == key.topicId
        else !topics.getTopics(chat.id).isNullOrEmpty()
    }
    return true
}

/** Invalidate before the native optimistic removal. Its callback fires even on RPC errors. */
internal suspend fun unblockAndVerifyPeer(target: PermissionTarget) {
    val key = target.key
    check(target.isCurrent() && !isSecretDialog(key.dialogId)) { ExChat.accountOrLockStateChangedPlease2 }
    val slot = key.account.slot
    val controller = MessagesController.getInstance(slot)
    check(if (key.dialogId > 0) controller.getUser(key.dialogId) != null else controller.getChat(-key.dialogId) != null) {
        ExChat.chatInfoIsNotLoadedYet2
    }
    check(accountConnected(slot)) { ExChat.connectToTheInternetBeforeUnblocking }
    val metadata = PermissionMetadata()
    metadata.bind(target)
    val verified = withTimeoutOrNull(20_000) {
        verifyIndependentPermissions(target, target::isCurrent, unblock = {
            suspendCancellableCoroutine<Unit> { continuation ->
                controller.unblockPeer(key.dialogId) {
                    if (continuation.isActive) continuation.resume(Unit)
                }
            }
        }) { force, ticket ->
            // Keep the old denial until the server publishes a new Full for this login and peer.
            loadPermissionMetadata(key, metadata, forceRefresh = force, ticket = ticket)
        }
        true
    }
    check(verified == true) { ExChat.unblockStatusIsUnconfirmedPleaseRefresh }
    val blocked = if (key.dialogId > 0) controller.getUserFull(key.dialogId)?.blocked
        else controller.getChatFull(-key.dialogId)?.blocked
    check(blocked == false && controller.blockePeers.indexOfKey(key.dialogId) < 0) { ExChat.thisChatIsStillBlockedPlease }
}

/** A chat that was not joined opens without its ChatFull. What it allows, such as which reactions, is only in there. */
internal suspend fun loadMissingChatFull(key: ChatKey) {
    if (key.dialogId >= 0 || !permissionIdentityValid(key) ||
        !accountConnected(key.account.slot)) return
    val controller = MessagesController.getInstance(key.account.slot)
    val chat = controller.getChat(-key.dialogId) ?: return
    if (chat is TLRPC.TL_community || controller.getChatFull(chat.id) != null) return
    try { withTimeout(20_000) { loadPermissionMetadata(key, PermissionMetadata()) } }
    catch (_: TimeoutCancellationException) {}
    catch (cancelled: CancellationException) { throw cancelled }
    catch (failure: Exception) { FileLog.e(failure) }
}

internal suspend fun permissionRequest(key: ChatKey, request: TLObject): TLObject = suspendCancellableCoroutine { continuation ->
    if (!permissionIdentityValid(key)) { continuation.cancel(); return@suspendCancellableCoroutine }
    val manager = ConnectionsManager.getInstance(key.account.slot)
    val id = manager.sendRequest(request, { response, error -> AndroidUtilities.runOnUIThread {
        if (continuation.isActive) {
            if (!permissionIdentityValid(key)) continuation.cancel()
            else if (error != null || response == null) continuation.resumeWithException(IllegalStateException(ExChat.failedToLoadPermissionsCheckConnection))
            else continuation.resume(response)
        }
    } })
    continuation.invokeOnCancellation { manager.cancelRequest(id, true) }
}

/** The native full-peer loaders also sync read counters/stickers/stories; request metadata only here. */
internal suspend fun loadPermissionMetadata(
    key: ChatKey, metadata: PermissionMetadata, forceRefresh: Boolean = false, ticket: Any? = null,
    stillCurrent: () -> Boolean = { true }
) {
    val controller = MessagesController.getInstance(key.account.slot)
    val target = PermissionTarget(key, controller.permissionLoginGeneration)
    metadata.bind(target)
    val connection = ConnectionsManager.getInstance(key.account.slot).disconnectGeneration
    fun checkCurrent() {
        check(connection == ConnectionsManager.getInstance(key.account.slot).disconnectGeneration) { ExChat.networkReconnectedPleaseReCheckPermissions }
        check(stillCurrent() && metadata.target == target && target.isCurrent()) { ExChat.accountLockStateOrTargetChanged }
        check(pendingPermissionChecks[target] === ticket) { ExChat.permissionsChangedPleaseCheckAgain }
        check(accountConnected(key.account.slot)) { CHAT_PERMISSION_WAITING }
    }
    suspend fun request(value: TLObject): TLObject {
        currentCoroutineContext().ensureActive()
        checkCurrent()
        val result = permissionRequest(key, value)
        currentCoroutineContext().ensureActive(); checkCurrent()
        return result
    }
    fun putPeers(users: ArrayList<TLRPC.User>, chats: ArrayList<TLRPC.Chat>, checkedChat: Long? = null) {
        // Incidental peers (including the chat copy in a topics reply) have no permission snapshot.
        controller.putUsers(ArrayList(users.filter { it.id == key.dialogId || controller.getUser(it.id) == null }), false)
        controller.putChats(ArrayList(chats.filter {
            it !is TLRPC.TL_community && (it.id == checkedChat || controller.getChat(it.id) == null)
        }), false)
    }
    checkCurrent()
    if (isSecretDialog(key.dialogId)) {
        if (secretChatOf(key.account.slot, key.dialogId) == null) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                controller.getEncryptedChatDB(DialogObject.getEncryptedChatId(key.dialogId), true)
            }
            checkCurrent()
        }
        checkNotNull(secretChatOf(key.account.slot, key.dialogId)) { ExChat.secretChatInfoIsNotLoaded }
        return
    }
    if (key.dialogId > 0) {
        if (key.dialogId != key.account.userId && (forceRefresh || controller.getUserFull(key.dialogId) == null)) {
            val user = controller.getUser(key.dialogId) ?: error(ExChat.chatPeerIsNotReadyYet)
            fun blocked() = controller.blockePeers.indexOfKey(key.dialogId) >= 0
            val before = UserPermissionSnapshot(user, controller.getUserFull(key.dialogId), blocked())
            val contact = controller.isUserContactBlocked(key.dialogId, true)
            val response = request(TLRPC.TL_users_getFullUser().apply { id = controller.getInputUser(user) }) as? TLRPC.TL_users_userFull
                ?: error(ExChat.invalidPermissionsDataPleaseTryAgain)
            val full = checkNotNull(response.full_user) { ExChat.userPermissionsMissingPleaseTryAgain }
            check(full.id == key.dialogId && response.users.any { it.id == key.dialogId && !it.min && it !is TLRPC.TL_userEmpty }) {
                ExChat.userPermissionsMissingOrMismatchedPlease
            }
            check(before.matches(controller.getUser(key.dialogId), controller.getUserFull(key.dialogId), blocked()) &&
                UserObject.eq(contact, controller.isUserContactBlocked(key.dialogId, true))) {
                ExChat.userPermissionsChangedPleaseCheckAgain
            }
            putPeers(response.users, response.chats)
            checkCurrent()
            // Publish synchronously. A delayed processUserInfo callback could survive a logout or retain an old block/price.
            check(controller.publishCheckedUserFull(full, key.account.userId, key.account.loginTime, target.loginGeneration)) {
                ExChat.userPermissionsChangedPleaseTryAgain
            }
        }
    } else {
        val chat = controller.getChat(-key.dialogId) ?: error(ExChat.chatPeerIsNotReadyYet)
        check(chat !is TLRPC.TL_community) { ExChat.postingInThisTypeOfCommunity }
        val chatId = -key.dialogId
        val topics = controller.topicsController
        fun liveTopic() = if (!key.isCommentThread && key.topicId != 0L) topics.findTopic(chatId, key.topicId) else null
        fun blocked() = controller.blockePeers.indexOfKey(key.dialogId) >= 0
        suspend fun groupRequest(value: TLObject): TLObject {
            val live = checkNotNull(controller.getChat(chatId)) { ExChat.groupInfoChangedPleaseCheckAgain }
            val before = GroupPermissionSnapshot(live, controller.getChatFull(chatId), liveTopic(), blocked())
            val result = request(value)
            check(before.matches(controller.getChat(chatId), controller.getChatFull(chatId), liveTopic(), blocked())) {
                ExChat.groupOrTopicPermissionsChangedPlease
            }
            return result
        }
        if (forceRefresh || controller.getChatFull(chat.id) == null) {
            val query = if (ChatObject.isChannel(chat)) TLRPC.TL_channels_getFullChannel().apply { channel = controller.getInputChannel(chat.id) }
                else TLRPC.TL_messages_getFullChat().apply { chat_id = chat.id }
            val response = groupRequest(query) as? TLRPC.TL_messages_chatFull ?: error(ExChat.invalidPermissionsDataPleaseTryAgain)
            check(response.full_chat?.id == chat.id && response.chats.any {
                it.id == chat.id && !it.min && it !is TLRPC.TL_community
            }) { ExChat.groupPermissionsMissingOrMismatchedPlease }
            putPeers(response.users, response.chats, checkedChat = chatId)
            controller.putChatFull(response.full_chat)
            NotificationCenter.getInstance(key.account.slot).postNotificationName(NotificationCenter.chatInfoDidLoad, response.full_chat, 0, false, false)
        }
        val currentChat = controller.getChat(chat.id)
        if (ChatObject.isForum(currentChat) && !ChatObject.isMonoForum(currentChat) && !key.isCommentThread) {
            if (key.topicId != 0L || topics.getTopics(chatId).isNullOrEmpty()) {
                val query = if (key.topicId != 0L) TL_forum.TL_messages_getForumTopicsByID().apply {
                    peer = controller.getInputPeer(key.dialogId); this.topics.add(key.topicId.toInt())
                } else TL_forum.TL_messages_getForumTopics().apply {
                    peer = controller.getInputPeer(key.dialogId); limit = 100
                }
                val response = groupRequest(query) as? TLRPC.TL_messages_forumTopics ?: error(ExChat.invalidTopicInfoPleaseTryAgain)
                if (key.topicId != 0L) {
                    check(response.topics.any { it.id.toLong() == key.topicId && it !is TLRPC.TL_forumTopicDeleted }) {
                        ExChat.topicDeletedOrInaccessible
                    }
                } else {
                    // This request only starts with an empty topic list. A concurrent page owns its new entries.
                    check(topics.getTopics(chatId).isNullOrEmpty() && response.topics.none {
                        topics.findTopic(chatId, it.id.toLong()) != null
                    }) { ExChat.topicInfoChangedPleaseCheckAgain }
                }
                putPeers(response.users, response.chats)
                // Ignore response.messages. Routing needs only the topic id, as in native processTopics.
                response.topics.filter { it !is TLRPC.TL_forumTopicDeleted }.forEach { topic ->
                    if (key.topicId == 0L || topic.id.toLong() == key.topicId) {
                        val old = topics.findTopic(chat.id, topic.id.toLong())
                        if (old == null) {
                            topic.topicStartMessage = TLRPC.TL_message().apply {
                                id = topic.id; message = ""; peer_id = controller.getPeer(key.dialogId)
                                action = TLRPC.TL_messageActionTopicCreate().apply { title = topic.title }
                            }
                            topics.onTopicCreated(key.dialogId, topic, false)
                        } else { old.closed = topic.closed; old.hidden = topic.hidden; old.title = topic.title }
                    }
                }
                NotificationCenter.getInstance(key.account.slot).postNotificationName(NotificationCenter.topicsDidLoaded, chat.id, true)
            }
        }
    }
    checkCurrent()
    check(isPermissionMetadataCached(key)) { ExChat.sendPermissionsAreIncompletePleaseTry }
}

@Composable internal fun PermissionStatus(permissions: ChatPermissions) {
    val scope = rememberCoroutineScope()
    // The answer is usually here before anyone could read this, and the messages would only jump. That there is no connection stands in the title.
    var slow by remember(permissions) { mutableStateOf(false) }
    LaunchedEffect(permissions, permissions.loading) { if (permissions.loading) { delay(1_500); slow = true } else slow = false }
    if (permissions.loading && slow && !permissions.waitingForConnection) {
        Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
            Row(Modifier.padding(horizontal = 14.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                Text(CHAT_PERMISSION_CHECKING, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    permissions.error?.let {
        Surface(
            color = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
        ) {
            Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(it, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { scope.launch { permissions.load() } }) { Text(ExGroup.retryLoadingPermissions) }
            }
        }
    }
}
