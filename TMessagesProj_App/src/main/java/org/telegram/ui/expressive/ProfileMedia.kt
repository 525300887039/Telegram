package org.telegram.ui.expressive

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.telegram.messenger.FileLoader
import org.telegram.messenger.MediaController
import org.telegram.messenger.MessageObject
import org.telegram.messenger.NotificationCenter

/** How many are asked for at a time. */
private const val SHARED_PAGE = 50
/** The next ones are asked for when no more than this are left below. */
private const val SHARED_AHEAD = 30
private val MORE: String get() = ExProfile.moreActions
private val SHOW_IN_CHAT: String get() = ExProfile.showInChat

/** What a profile has listed, and how far down it was read, for whoever comes back to it. */
@Stable
internal class ProfileVisit {
    val position = LazyGridState()
    /** How much there is of each kind. Null until the server has answered, and empty if it did not. */
    var counts by mutableStateOf<Map<SharedMediaTab, Int>?>(null)
        private set
    var tab by mutableStateOf(SharedMediaTab.Media)
    private val lists = HashMap<SharedMediaTab, SharedMediaList>()
    private var counted: SharedMediaRepository? = null

    fun list(tab: SharedMediaTab): SharedMediaList = lists.getOrPut(tab) { SharedMediaList(tab) }

    suspend fun count(repository: SharedMediaRepository) {
        if (counted === repository) return
        counts = try { repository.loadCounts().also { counted = repository } } catch (c: CancellationException) { throw c } catch (_: Exception) { emptyMap() }
    }
}

/** What was listed of one kind so far, the newest first. */
@Stable
internal class SharedMediaList(private val tab: SharedMediaTab) {
    /** Null before the first page is here. */
    var page by mutableStateOf<SharedMediaPage?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    private var source: SharedMediaRepository? = null
    private val turn = Mutex()

    /** Asks for the newest, unless they are here from the last time. */
    suspend fun open(repository: SharedMediaRepository) = ask {
        if (source !== repository) {
            page = repository.loadPage(tab, 0, SHARED_PAGE)
            source = repository
        }
    }

    /** Goes on where the list ends, unless it has gone on since that was at [end]. */
    suspend fun older(repository: SharedMediaRepository, end: Int) = ask {
        if (page?.nextOffsetId == end) {
            val next = repository.loadPage(tab, end, SHARED_PAGE)
            page = page?.withOlder(next)
        }
    }

    suspend fun retry(repository: SharedMediaRepository) {
        if (source === repository) older(repository, page?.nextOffsetId ?: 0) else open(repository)
    }

    private suspend fun ask(load: suspend () -> Unit) = turn.withLock {
        error = null
        try { load() } catch (e: Exception) { error = failureText(e, ExCommon.couldnTLoad) }
    }

    /** Looks for the files again of whatever has one of [arrived], or of all that had none. */
    suspend fun lookForFiles(slot: Int, arrived: Set<String>?) {
        val known = page?.items ?: return
        val found = withContext(Dispatchers.IO) {
            known.mapNotNull { item ->
                val message = item.cachedMessage
                val source = message?.source ?: return@mapNotNull null
                if (if (arrived == null) message.media?.file != null else item.fileNames.none { it in arrived }) return@mapNotNull null
                val media = cachedMedia(source, slot) ?: return@mapNotNull null
                if (media.file == message.media?.file && media.image == message.media?.image) null else item.messageId to media
            }.toMap()
        }
        if (found.isEmpty()) return
        // The list can have gone on meanwhile.
        page = page?.let { now ->
            now.copy(items = now.items.map { item -> found[item.messageId]?.let { item.copy(cachedMessage = item.cachedMessage?.copy(media = it)) } ?: item })
        }
    }
}

/** Shows files as soon as they are here. */
@Composable
private fun SharedFilesEffect(slot: Int, list: SharedMediaList) = LaunchedEffect(slot, list) {
    val arrived = Channel<String>(Channel.UNLIMITED)
    val center = NotificationCenter.getInstance(slot)
    val observer = NotificationCenter.NotificationCenterDelegate { _, _, args -> (args.firstOrNull() as? String)?.let { arrived.trySend(it) } }
    center.addObserver(observer, NotificationCenter.fileLoaded)
    try {
        // Nobody listened while another page was above this one.
        list.lookForFiles(slot, null)
        for (first in arrived) {
            delay(100) // Small copies come in swarms.
            val names = hashSetOf(first)
            while (true) names += arrived.tryReceive().getOrNull() ?: break
            list.lookForFiles(slot, names)
        }
    } finally { center.removeObserver(observer, NotificationCenter.fileLoaded) }
}

/** The [head] of a profile, and below it what was shared in the chat: pictures in squares, everything else in lines. */
@Composable
internal fun SharedMediaPane(
    selection: ChatSelection,
    /** Null where the server keeps no lists. */
    repository: SharedMediaRepository?,
    visit: ProfileVisit,
    protectedChat: Boolean,
    task: PageTask,
    onShowInChat: (Int) -> Unit,
    onOpenUrl: (String) -> Unit,
    modifier: Modifier = Modifier,
    head: @Composable () -> Unit
) {
    val slot = selection.account.slot
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val tabs = if (repository == null) emptyList() else sharedTabs(visit.counts)
    val tab = visit.tab.takeIf { it in tabs } ?: tabs.firstOrNull()
    val list = tab?.let(visit::list)
    // The message that the viewer was opened with, and the one it shows by now.
    var opened by remember(selection) { mutableStateOf<Int?>(null) }
    var shown by remember(selection) { mutableIntStateOf(0) }
    var held by remember(selection) { mutableStateOf<SharedMediaItem?>(null) }
    val export = remember(selection) {
        if (selection.account.isCurrent()) nativeChatMessageActions(ChatKey(selection.account, selection.dialogId), context) else null
    }
    if (repository != null) LaunchedEffect(visit, repository) { visit.count(repository) }
    if (repository != null && list != null) {
        SharedFilesEffect(slot, list)
        LaunchedEffect(list, repository) {
            list.open(repository)
            snapshotFlow {
                val page = list.page ?: return@snapshotFlow 0
                val layout = visit.position.layoutInfo
                // What has just come is on the page with the next frame.
                val nearEnd = layout.totalItemsCount > page.items.size &&
                    (layout.visibleItemsInfo.lastOrNull()?.index ?: 0) >= layout.totalItemsCount - SHARED_AHEAD
                val nearEndOfViewer = opened != null && page.items.takeLast(SHARED_AHEAD).any { it.messageId == shown }
                if (nearEnd || nearEndOfViewer) page.nextOffsetId else 0
            }.collect { end -> if (end > 0) list.older(repository, end) }
        }
    }
    fun open(item: SharedMediaItem) {
        val message = item.cachedMessage ?: return
        when {
            // Its time begins to run when it is seen, and the chat takes care of that.
            (message.media?.secretTtlSeconds ?: 0) > 0 -> onShowInChat(item.messageId)
            message.media?.opensElsewhere == true && export?.canExportMedia?.invoke(message) == true ->
                task.run(ExProfile.noAppCanOpenThis) { export?.openExternal?.invoke(message); null }
            else -> { shown = message.id; opened = message.id }
        }
    }
    val items = list?.page?.items.orEmpty()
    val messages = remember(items) { items.mapNotNull { it.cachedMessage } }
    val hasTabs = tabs.size > 1 || tabs.isNotEmpty() && visit.counts == null
    LazyVerticalGrid(
        columns = GridCells.Adaptive(100.dp),
        modifier = modifier.fillMaxSize(),
        state = visit.position,
        contentPadding = PaddingValues(bottom = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        val line: LazyGridItemSpanScope.() -> GridItemSpan = { GridItemSpan(maxLineSpan) }
        item("head", line, "head") { head() }
        if (hasTabs) item("tabs", line, "tabs") { SharedTabs(tabs, tab, visit.counts.orEmpty()) { visit.tab = it } }
        if (tab == null || list == null || repository == null) return@LazyVerticalGrid
        val pictures = tab == SharedMediaTab.Media || tab == SharedMediaTab.Gif
        items(items, { "${it.tab}:${it.messageId}" }, if (pictures) null else ({ GridItemSpan(maxLineSpan) }), { it.tab }) { item ->
            val hold = { held = item }
            when (tab) {
                SharedMediaTab.Media, SharedMediaTab.Gif -> PictureCell(slot, item, { open(item) }, hold)
                SharedMediaTab.Files -> FileRow(slot, item, { open(item) }, hold)
                SharedMediaTab.Links -> LinkRow(slot, item, { normalizeEntityUrl(item.url)?.let(onOpenUrl) ?: onShowInChat(item.messageId) }, hold)
                SharedMediaTab.Voice, SharedMediaTab.Music -> SoundRow(slot, selection.dialogId, item, messages, hold)
            }
        }
        val error = list.error
        when {
            error != null -> item("failed", line) { PageNote(error) { scope.launch { list.retry(repository) } } }
            list.page?.reachedEnd != true -> item("loading", line) { PageLoading() }
            items.isEmpty() -> item("empty", line) { PageNote(ExProfile.no(tab.label)) }
        }
    }
    opened?.let { first ->
        LocalMediaViewer(
            messages, first, protectedChat, slot,
            canExport = { export?.canExportMedia?.invoke(it) == true },
            onOpenExternal = export?.openExternal,
            onSaveToLocal = export?.saveMedia,
            onShare = export?.shareMedia,
            onShowInChat = { opened = null; onShowInChat(it.id) },
            onShown = { shown = it.id }
        ) {
            opened = null
            val index = items.indexOfFirst { it.messageId == shown }
            val inView = visit.position.layoutInfo.visibleItemsInfo.any { it.key == "${tab}:${shown}" }
            if (index >= 0 && !inView) scope.launch { visit.position.scrollToItem((if (hasTabs) 2 else 1) + index) }
        }
    }
    held?.let { item ->
        SharedItemMenu(item, export, task, { held = null }) { onShowInChat(item.messageId) }
    }
}

@Composable
private fun SharedTabs(tabs: List<SharedMediaTab>, chosen: SharedMediaTab?, counts: Map<SharedMediaTab, Int>, onChoose: (SharedMediaTab) -> Unit) = LazyRow(
    Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = PAGE_EDGE), horizontalArrangement = Arrangement.spacedBy(8.dp)
) {
    items(tabs, { it }) { tab ->
        val count = counts[tab] ?: 0
        FilterChip(chosen == tab, { onChoose(tab) }, { Text(if (count > 0) "${tab.label} · ${count}" else tab.label) }, shape = RoundedCornerShape(14.dp))
    }
}

/** What can be done with something that was shared, besides opening it. */
@Composable
private fun SharedItemMenu(item: SharedMediaItem, export: ChatMessageActions?, task: PageTask, onDismiss: () -> Unit, onShowInChat: () -> Unit) {
    val context = LocalContext.current
    val message = item.cachedMessage?.takeIf { export?.canExportMedia?.invoke(it) == true }
    ActionMenu(item.title, onDismiss) {
        ActionItem(ExpressiveIcons.Chat, SHOW_IN_CHAT) { onDismiss(); onShowInChat() }
        if (item.url.isNotBlank()) ActionItem(ExpressiveIcons.Copy, ExGroup.copyLink) { onDismiss(); task.copy(context, item.url) }
        if (message != null && export != null) {
            ActionItem(ExpressiveIcons.Share, ExProfile.share) { onDismiss(); task.run(ExProfile.shareFailed) { export.shareMedia?.invoke(message); null } }
            ActionItem(ExpressiveIcons.Download, Ex.save) { onDismiss(); task.run(ExGroup.couldnTSave) { export.saveMedia?.invoke(message)?.getOrThrow() } }
        }
    }
}

/** A photo, a video or a GIF. Until its small copy is here, it is the tiny picture that came inside the message. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PictureCell(slot: Int, item: SharedMediaItem, onOpen: () -> Unit, onHold: () -> Unit) {
    val media = item.cachedMessage?.media
    val covered = media != null && (media.spoiler || media.secretTtlSeconds > 0)
    val picture = if (covered) null else rememberSharedPicture(slot, item, 480)
    Box(
        Modifier.aspectRatio(1f).background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .semantics { contentDescription = listOf(item.title, item.subtitle).filter { it.isNotBlank() }.joinToString("，") }
            .combinedClickable(onClickLabel = Ex.open, onLongClickLabel = MORE, onLongClick = onHold, onClick = onOpen),
        Alignment.Center
    ) {
        if (picture != null) Image(picture, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Icon(
            if (covered) ExpressiveIcons.Eye else if (media?.kind == MediaKind.Video || media?.kind == MediaKind.Gif) ExpressiveIcons.Video else ExpressiveIcons.Image,
            contentDescription = null, modifier = Modifier.size(28.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (media?.kind == MediaKind.Video && media.durationSeconds > 0) {
            PictureNote(formatClock(media.durationSeconds), Modifier.align(Alignment.BottomEnd).padding(4.dp))
        }
    }
}

/** What [item] looks like, as sharp as it is here. The small copy is loaded for whatever stays in view for a moment. */
@Composable
private fun rememberSharedPicture(slot: Int, item: SharedMediaItem, maxPx: Int): ImageBitmap? {
    val message = item.cachedMessage
    val media = message?.media
    val preview = rememberInlinePreview(media?.preview)
    val picture = rememberPicture(media?.image, media?.imageStamp ?: 0L, maxPx).bitmap
    if (message != null && media?.image == null) LaunchedEffect(message.id) {
        delay(100)
        ChatAutoDownloadCoordinator.requestThumb(slot, message)
    }
    return picture ?: preview
}

/** One line of a list. [lead] stands for the item at its start. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SharedRow(
    title: String, about: String, failed: Boolean, label: String, onOpen: () -> Unit, onHold: () -> Unit,
    lead: @Composable BoxScope.() -> Unit
) = Row(
    Modifier.fillMaxWidth()
        .combinedClickable(onClickLabel = label, onLongClickLabel = MORE, onLongClick = onHold, onClick = onOpen)
        .padding(horizontal = PAGE_EDGE, vertical = 8.dp),
    Arrangement.spacedBy(12.dp), Alignment.CenterVertically
) {
    Box(
        Modifier.size(44.dp).clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.secondaryContainer),
        Alignment.Center, content = lead
    )
    Column(Modifier.weight(1f)) {
        Text(title, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (about.isNotEmpty()) Text(
            about, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun LeadIcon(icon: ImageVector) =
    Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSecondaryContainer)

@Composable
private fun LeadPicture(picture: ImageBitmap) =
    Image(picture, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)

/** How far a download is. */
@Composable
private fun LeadProgress(way: TransferState, modifier: Modifier = Modifier) {
    val fraction = way.fraction
    if (fraction == null) CircularProgressIndicator(modifier.size(36.dp), strokeWidth = 2.5.dp)
    else CircularProgressIndicator({ fraction }, modifier.size(36.dp), strokeWidth = 2.5.dp)
}

/** The first tap loads a file, and from then on a tap opens it. */
@Composable
private fun FileRow(slot: Int, item: SharedMediaItem, onOpen: () -> Unit, onHold: () -> Unit) {
    val message = item.cachedMessage
    val document = message?.source?.media?.document
    val here = message?.media?.file != null
    var way by rememberTransferState(slot, item.fileNames.firstOrNull().orEmpty()) {
        TransferState(document != null && FileLoader.getInstance(slot).isLoadingFile(FileLoader.getAttachFileName(document)))
    }
    val failed = way.error != null && !here
    val picture = rememberSharedPicture(slot, item, 160)
    SharedRow(
        item.title, if (failed) ExProfile.downloadFailedTapToRetry else item.subtitle, failed, if (here) Ex.open else Ex.download,
        onOpen = {
            if (here) onOpen()
            else if (message != null && document != null && !way.running) { startViewerDownload(slot, message); way = TransferState(running = true) }
        }, onHold
    ) {
        when {
            way.running && !here -> Box(
                Modifier.fillMaxSize().clickable(onClickLabel = ExProfile.stopDownload) {
                    FileLoader.getInstance(slot).cancelLoadFile(document)
                    way = TransferState()
                }.semantics { contentDescription = transferLabel(upload = false, way.fraction) }, Alignment.Center
            ) {
                LeadProgress(way)
                Icon(ExpressiveIcons.Close, contentDescription = null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSecondaryContainer)
            }
            picture != null -> LeadPicture(picture)
            else -> LeadIcon(ExpressiveIcons.File)
        }
    }
}

@Composable
private fun LinkRow(slot: Int, item: SharedMediaItem, onOpen: () -> Unit, onHold: () -> Unit) {
    val picture = rememberSharedPicture(slot, item, 160)
    SharedRow(item.title, item.subtitle, failed = false, Ex.open, onOpen, onHold) {
        if (picture != null) LeadPicture(picture)
        else Text(
            linkHost(item.url.substringAfter("://")).take(1).uppercase(), style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSecondaryContainer
        )
    }
}

/** A voice message or music. It is loaded when it is played, and what follows in [messages] is played after it. */
@Composable
private fun SoundRow(slot: Int, dialogId: Long, item: SharedMediaItem, messages: List<CachedMessage>, onHold: () -> Unit) {
    val source = item.cachedMessage?.source
    val global = rememberGlobalAudioState()
    // Told apart from its progress, which changes many times a second.
    val chosen by remember(slot, dialogId, item.messageId) {
        derivedStateOf { global.value.let { it.accountSlot == slot && it.messageId == item.messageId && it.dialogId == dialogId } }
    }
    val playing by remember(slot, dialogId, item.messageId) { derivedStateOf { chosen && global.value.playing } }
    val way by rememberTransferState(slot, item.fileNames.firstOrNull().orEmpty()) { TransferState() }
    SharedRow(item.title, item.subtitle, failed = false, if (playing) ExMedia.pause else ExMedia.play, onOpen = {
        val player = MediaController.getInstance()
        when {
            source == null -> Unit
            playing -> player.pauseMessage(player.playingMessageObject)
            chosen -> player.playMessage(player.playingMessageObject)
            else -> playWithQueue(slot, MessageObject(slot, source, false, false), AudioQueue(0L).also { it.messages = messages })
        }
    }, onHold) {
        if (way.running) LeadProgress(way)
        LeadIcon(if (playing) ExpressiveIcons.Pause else ExpressiveIcons.Play)
    }
}
