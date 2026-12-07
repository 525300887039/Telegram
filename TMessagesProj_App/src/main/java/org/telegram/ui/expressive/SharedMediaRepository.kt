package org.telegram.ui.expressive

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.telegram.messenger.*
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.Vector
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal enum class SharedMediaTab(val label: String) {
    Media("图片与视频"),
    Files("文件"),
    Links("链接"),
    Voice("语音"),
    /** P2-B7 */
    Music("音乐"),
    Gif("GIF")
}

internal data class SharedMediaItem(
    val messageId: Int,
    val tab: SharedMediaTab,
    val title: String,
    val subtitle: String = "",
    val date: Int = 0,
    val cachedFile: File? = null,
    val thumbFile: File? = null,
    val url: String = "",
    val cachedMessage: CachedMessage? = null
)

internal data class SharedMediaPage(
    val items: List<SharedMediaItem> = emptyList(),
    val nextOffsetId: Int = 0,
    val reachedEnd: Boolean = true
)

internal class SharedMediaRepository(
    val loadCounts: suspend () -> Map<SharedMediaTab, Int> = { emptyMap() },
    val loadPage: suspend (SharedMediaTab, Int, Int) -> SharedMediaPage = { _, _, _ -> SharedMediaPage() }
)

private fun filterForTab(tab: SharedMediaTab): TLRPC.MessagesFilter = when (tab) {
    SharedMediaTab.Media -> TLRPC.TL_inputMessagesFilterPhotoVideo()
    SharedMediaTab.Files -> TLRPC.TL_inputMessagesFilterDocument()
    SharedMediaTab.Links -> TLRPC.TL_inputMessagesFilterUrl()
    SharedMediaTab.Voice -> TLRPC.TL_inputMessagesFilterVoice()
    SharedMediaTab.Music -> TLRPC.TL_inputMessagesFilterMusic()
    SharedMediaTab.Gif -> TLRPC.TL_inputMessagesFilterGif()
}

private suspend fun sendSharedMediaRequest(key: ChatKey, request: TLObject, timeoutMillis: Long = 20_000): TLObject {
    check(permissionIdentityValid(key)) { "账号或锁定状态已变化，请重新打开资料页。" }
    return withTimeout(timeoutMillis) {
        suspendCancellableCoroutine { continuation ->
            if (!permissionIdentityValid(key)) {
                continuation.cancel()
                return@suspendCancellableCoroutine
            }
            val manager = ConnectionsManager.getInstance(key.account.slot)
            val reqId = manager.sendRequest(request, { response, error ->
                AndroidUtilities.runOnUIThread {
                    if (continuation.isActive) {
                        if (!permissionIdentityValid(key)) {
                            continuation.cancel()
                        } else if (error != null || response == null) {
                            val detail = error?.text?.takeIf { it.isNotBlank() }?.let { "（$it）" }.orEmpty()
                            continuation.resumeWithException(IllegalStateException("共享媒体加载失败$detail，请重试。"))
                        } else {
                            continuation.resume(response)
                        }
                    }
                }
            })
            continuation.invokeOnCancellation { manager.cancelRequest(reqId, true) }
        }
    }
}

internal fun nativeSharedMediaRepository(account: DialogAccount, dialogId: Long): SharedMediaRepository {
    val key = ChatKey(account, dialogId)
    val controller = MessagesController.getInstance(account.slot)
    return SharedMediaRepository(
        loadCounts = {
            if (isSecretDialog(dialogId)) return@SharedMediaRepository emptyMap()
            val peer = controller.getInputPeer(dialogId)
            if (peer == null || peer is TLRPC.TL_inputPeerEmpty) return@SharedMediaRepository emptyMap()
            val tabs = SharedMediaTab.entries
            val req = TLRPC.TL_messages_getSearchCounters().apply {
                this.peer = peer
                tabs.forEach { this.filters.add(filterForTab(it)) }
            }
            val response = try {
                sendSharedMediaRequest(key, req)
            } catch (_: TimeoutCancellationException) {
                error("共享媒体统计超时，请重试。")
            } catch (c: CancellationException) {
                throw c
            }
            currentCoroutineContext().ensureActive()
            check(permissionIdentityValid(key)) { "账号或锁定状态已变化。" }
            val result = LinkedHashMap<SharedMediaTab, Int>()
            if (response is Vector<*>) {
                response.objects.forEachIndexed { idx, obj ->
                    val counter = obj as? TLRPC.TL_messages_searchCounter
                    val tab = tabs.getOrNull(idx)
                    if (counter != null && tab != null) {
                        result[tab] = counter.count
                    }
                }
            }
            result
        },
        loadPage = { tab, offsetId, limit ->
            if (isSecretDialog(dialogId)) return@SharedMediaRepository SharedMediaPage(reachedEnd = true)
            val peer = controller.getInputPeer(dialogId)
            check(peer != null && peer !is TLRPC.TL_inputPeerEmpty) { "会话地址尚未就绪，请返回列表重试。" }
            val req = TLRPC.TL_messages_search().apply {
                this.peer = peer
                this.q = ""
                this.filter = filterForTab(tab)
                this.offset_id = offsetId
                this.limit = limit.coerceIn(1, 50)
            }
            val response = try {
                sendSharedMediaRequest(key, req) as? TLRPC.messages_Messages
                    ?: error("共享媒体结果格式异常。")
            } catch (_: TimeoutCancellationException) {
                error("共享媒体加载超时，请重试。")
            } catch (c: CancellationException) {
                throw c
            }
            currentCoroutineContext().ensureActive()
            check(permissionIdentityValid(key)) { "账号或锁定状态已变化。" }
            controller.putUsers(response.users, false)
            controller.putChats(ArrayList(response.chats.filter { it !is TLRPC.TL_community }), false)
            val ignoredRestrictions = ignoredRestrictionReasonsForAccount(account.slot)
            val items = withContext(Dispatchers.IO) {
                response.messages.mapNotNull { msg ->
                    if (msg is TLRPC.TL_messageEmpty) return@mapNotNull null
                    val safe = cachedMessage(msg, msg.id, msg.date, msg.out, msg.ttl_period, ignoredRestrictions)
                    val media = safe.source?.let { cachedMedia(it, account.slot) }
                    val enriched = enrichCachedMessage(safe.copy(media = media), account.slot)
                    val firstUrl = msg.entities.orEmpty().firstNotNullOfOrNull { entity ->
                        when (entity) {
                            is TLRPC.TL_messageEntityTextUrl -> entity.url
                            is TLRPC.TL_messageEntityUrl -> {
                                val s = entity.offset
                                val e = s + entity.length
                                if (s >= 0 && e <= msg.message.orEmpty().length) msg.message.substring(s, e) else null
                            }
                            else -> null
                        }
                    }.orEmpty()
                    val title = when (tab) {
                        SharedMediaTab.Links -> firstUrl.ifBlank { enriched.text.take(80) }
                        else -> media?.title?.takeIf { it.isNotBlank() } ?: enriched.text.take(80).ifBlank { tab.label }
                    }
                    val subtitle = listOfNotNull(
                        media?.detail?.takeIf { it.isNotBlank() },
                        formatDialogTime(msg.date).takeIf { it.isNotBlank() }
                    ).joinToString(" · ")
                    SharedMediaItem(
                        messageId = msg.id,
                        tab = tab,
                        title = title,
                        subtitle = subtitle,
                        date = msg.date,
                        cachedFile = media?.file,
                        thumbFile = media?.image,
                        url = firstUrl,
                        cachedMessage = enriched
                    )
                }
            }
            val lastId = response.messages.lastOrNull()?.id ?: 0
            val reachedEnd = response.messages.size < limit || response is TLRPC.TL_messages_messages || lastId <= 0
            SharedMediaPage(
                items = items,
                nextOffsetId = if (reachedEnd) 0 else lastId,
                reachedEnd = reachedEnd
            )
        }
    )
}
