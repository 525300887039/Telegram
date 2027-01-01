package org.telegram.ui.expressive

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.telegram.messenger.*
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.Vector

internal enum class SharedMediaTab(val label: String) {
    Media(ExMedia.photosVideos),
    Files(ExChat.file),
    Links(ExChat.link),
    Voice(ExMedia.voiceMessage),
    /** P2-B7 */
    Music(ExMedia.music),
    Gif("GIF")
}

internal data class SharedMediaItem(
    val messageId: Int,
    val tab: SharedMediaTab,
    val title: String,
    val subtitle: String = "",
    val date: Int = 0,
    val url: String = "",
    val cachedMessage: CachedMessage? = null
) {
    /** The names of the files that hold it or show what it looks like. */
    val fileNames: List<String> by lazy {
        val media = cachedMessage?.source?.media
        val pictures = media?.photo?.sizes ?: media?.document?.thumbs ?: media?.webpage?.let { it.photo?.sizes ?: it.document?.thumbs }
        (listOfNotNull(media?.document) + pictures.orEmpty().filter { it.location != null }).map { FileLoader.getAttachFileName(it) }
    }
}

internal data class SharedMediaPage(
    val items: List<SharedMediaItem> = emptyList(),
    val nextOffsetId: Int = 0,
    val reachedEnd: Boolean = true
)

/** The list with what comes after it. */
internal fun SharedMediaPage.withOlder(older: SharedMediaPage): SharedMediaPage {
    val known = items.mapTo(HashSet()) { it.messageId }
    // A server that gives the same answer again is not asked for ever.
    val end = older.reachedEnd || older.nextOffsetId !in 1 until nextOffsetId
    return SharedMediaPage(items + older.items.filter { it.messageId !in known }, if (end) 0 else older.nextOffsetId, end)
}

/**
 * The kinds that there is something of, as far as [counts] says. Pictures are asked for before that is known. All kinds are offered
 * where the server did not say.
 */
internal fun sharedTabs(counts: Map<SharedMediaTab, Int>?): List<SharedMediaTab> = when {
    counts == null -> listOf(SharedMediaTab.Media)
    counts.isEmpty() -> SharedMediaTab.entries
    else -> SharedMediaTab.entries.filter { (counts[it] ?: 0) > 0 }
}

internal class SharedMediaRepository(
    val loadCounts: suspend () -> Map<SharedMediaTab, Int> = { emptyMap() },
    val loadPage: suspend (SharedMediaTab, Int, Int) -> SharedMediaPage = { _, _, _ -> SharedMediaPage() }
)

/** Who plays what, if the file says so. */
private fun songName(document: TLRPC.Document?): String {
    val audio = document?.attributes?.firstOrNull { it is TLRPC.TL_documentAttributeAudio }
    if (audio?.title.isNullOrBlank()) return ""
    return listOfNotNull(audio?.title, audio?.performer?.takeIf { it.isNotBlank() }).joinToString(" · ")
}

/** The site of an [address] without its scheme. */
internal fun linkHost(address: String): String = address.substringBefore('/').substringBefore('?').substringBefore('#').removePrefix("www.")

private fun filterForTab(tab: SharedMediaTab): TLRPC.MessagesFilter = when (tab) {
    SharedMediaTab.Media -> TLRPC.TL_inputMessagesFilterPhotoVideo()
    SharedMediaTab.Files -> TLRPC.TL_inputMessagesFilterDocument()
    SharedMediaTab.Links -> TLRPC.TL_inputMessagesFilterUrl()
    SharedMediaTab.Voice -> TLRPC.TL_inputMessagesFilterVoice()
    SharedMediaTab.Music -> TLRPC.TL_inputMessagesFilterMusic()
    SharedMediaTab.Gif -> TLRPC.TL_inputMessagesFilterGif()
}

private suspend fun sendSharedMediaRequest(key: ChatKey, request: TLObject, timeoutMillis: Long = 20_000): TLObject =
    sendGuardedRpc(key.account.slot, request, ExMedia.failedToLoadSharedMedia, ExProfile.accountOrLockStateChangedPlease, { permissionIdentityValid(key) }, timeoutMillis)

internal fun nativeSharedMediaRepository(account: DialogAccount, dialogId: Long): SharedMediaRepository {
    val key = ChatKey(account, dialogId)
    val controller = MessagesController.getInstance(account.slot)
    return SharedMediaRepository(
        loadCounts = {
            if (isSecretDialog(dialogId)) return@SharedMediaRepository emptyMap()
            val peer = controller.inputPeerOrNull(dialogId) ?: return@SharedMediaRepository emptyMap()
            val tabs = SharedMediaTab.entries
            val req = TLRPC.TL_messages_getSearchCounters().apply {
                this.peer = peer
                tabs.forEach { this.filters.add(filterForTab(it)) }
            }
            val response = try {
                sendSharedMediaRequest(key, req)
            } catch (_: TimeoutCancellationException) {
                error(ExMedia.loadingSharedMediaCountsTimedOut)
            } catch (c: CancellationException) {
                throw c
            }
            currentCoroutineContext().ensureActive()
            check(permissionIdentityValid(key)) { ExGroup.accountOrLockStateChanged }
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
            val peer = checkNotNull(controller.inputPeerOrNull(dialogId)) { ExMedia.chatPeerIsnTReadyYet }
            val req = TLRPC.TL_messages_search().apply {
                this.peer = peer
                this.q = ""
                this.filter = filterForTab(tab)
                this.offset_id = offsetId
                this.limit = limit.coerceIn(1, 50)
            }
            val response = try {
                sendSharedMediaRequest(key, req) as? TLRPC.messages_Messages
                    ?: error(ExMedia.invalidSharedMediaResponse)
            } catch (_: TimeoutCancellationException) {
                error(ExMedia.loadingSharedMediaTimedOutPlease)
            } catch (c: CancellationException) {
                throw c
            }
            currentCoroutineContext().ensureActive()
            check(permissionIdentityValid(key)) { ExGroup.accountOrLockStateChanged }
            controller.putUsers(response.users, false)
            controller.putChats(ArrayList(response.chats.filter { it !is TLRPC.TL_community }), false)
            val ignoredRestrictions = ignoredRestrictionReasonsForAccount(account.slot)
            val items = withContext(Dispatchers.IO) {
                val hidden = LocalAdFilter.getInstance(account.slot).hiddenInBatch(dialogId, response.messages, false)
                response.messages.mapNotNull { msg ->
                    if (msg in hidden) return@mapNotNull null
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
                    val url = firstUrl.ifBlank { msg.media?.webpage?.url.orEmpty() }
                    val address = url.substringAfter("://")
                    val title = when (tab) {
                        SharedMediaTab.Links -> media?.title.orEmpty().ifBlank { address }
                        SharedMediaTab.Voice -> enriched.sender
                        SharedMediaTab.Music -> songName(msg.media?.document)
                        else -> ""
                    }.ifBlank { media?.title.orEmpty() }.ifBlank { enriched.text.take(80) }.ifBlank { tab.label }
                    val about = if (tab == SharedMediaTab.Links) linkHost(address).takeIf { title != address } else media?.detail
                    SharedMediaItem(
                        messageId = msg.id,
                        tab = tab,
                        title = title,
                        subtitle = listOfNotNull(about, formatDialogTime(msg.date)).filter { it.isNotBlank() }.joinToString(" · "),
                        date = msg.date,
                        url = url,
                        cachedMessage = enriched
                    )
                }.distinctBy { it.messageId }
            }
            // A page can have fewer than were asked for, and others after it.
            val lastId = response.messages.lastOrNull()?.id ?: 0
            val reachedEnd = response is TLRPC.TL_messages_messages || lastId <= 0
            SharedMediaPage(
                items = items,
                nextOffsetId = if (reachedEnd) 0 else lastId,
                reachedEnd = reachedEnd
            )
        }
    )
}