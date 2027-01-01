package org.telegram.ui.expressive

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Parcelable
import android.provider.ContactsContract
import android.provider.OpenableColumns
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.telegram.messenger.*
import org.telegram.tgnet.TLRPC
import java.io.File
import java.util.Locale
import java.util.UUID

internal data class ExpressivePendingShare(
    val text: String,
    val uris: List<Uri>,
    val mimeType: String?,
    val preselectedDialogId: Long = 0L,
    /** Account identity attached to a trusted Direct Share shortcut. */
    val preselectedAccountKey: String? = null,
    val token: Long = System.nanoTime(),
    /** Non-null when the shared content cannot be sent (e.g. vCard); shown as an explicit error banner. */
    val unsupportedReason: String? = null,
    val attachmentIssue: String? = null
)

private val SHARE_MIME_EXT_FALLBACK = mapOf(
    "image/jpeg" to "jpg", "image/png" to "png", "image/webp" to "webp", "image/gif" to "gif", "image/heic" to "heic",
    "video/mp4" to "mp4", "video/quicktime" to "mov", "video/webm" to "webm", "video/3gpp" to "3gp",
    "audio/mpeg" to "mp3", "audio/mp4" to "m4a", "audio/ogg" to "ogg", "audio/flac" to "flac", "audio/wav" to "wav",
    "application/pdf" to "pdf", "application/zip" to "zip", "text/plain" to "txt",
    "application/vnd.android.package-archive" to "apk"
)

/** Strips path separators / control characters; keeps the original name and extension. */
internal fun sanitizeShareFileName(raw: String): String =
    raw.replace(Regex("[\\p{Cntrl}/\\\\:*?\"<>|]"), "_").trim().trimStart('.').take(120)

/**
 * P0-8: keeps DISPLAY_NAME (so SendMessagesHelper preserves name, extension and audio tags) and appends an
 * extension derived from the MIME type when the provider name has none.
 */
internal fun buildShareFileName(
    rawName: String?,
    mime: String,
    kind: MediaKind,
    index: Int,
    extensionFromMime: (String) -> String? = { SHARE_MIME_EXT_FALLBACK[it] }
): String {
    val ext = extensionFromMime(mime.lowercase(Locale.ROOT)) ?: SHARE_MIME_EXT_FALLBACK[mime.lowercase(Locale.ROOT)]
    val clean = sanitizeShareFileName(rawName.orEmpty())
    val base = clean.ifBlank {
        when (kind) {
            MediaKind.Photo -> ExMedia.sharedPhoto(index + 1)
            MediaKind.Video -> ExMedia.sharedVideo(index + 1)
            MediaKind.Gif -> ExMedia.sharedGif(index + 1)
            else -> ExMedia.sharedFile(index + 1)
        }
    }
    val hasExt = base.substringAfterLast('.', "").let { it.isNotEmpty() && it.length <= 8 && it != base }
    // SendMessagesHelper knows a GIF by its name alone.
    if (kind == MediaKind.Gif) return if (base.endsWith(".gif")) base else (if (hasExt) base.substringBeforeLast('.') else base) + ".gif"
    return if (hasExt || ext.isNullOrBlank()) base else "${base}.${ext}"
}

/** Old shortcut ids name a peer but cannot prove which login selected it. */
internal fun parseDirectShareShortcutId(shortcutId: String?, account: DialogAccount): Long {
    val prefix = "did4_${account.key}_"
    return shortcutId?.takeIf { it.startsWith(prefix) }?.removePrefix(prefix)?.toLongOrNull() ?: 0L
}

internal fun classifyShareKind(mime: String, lowerUri: String): MediaKind = when {
    mime == "image/gif" || lowerUri.endsWith(".gif") -> MediaKind.Gif
    mime.startsWith("image/") || lowerUri.endsWith(".jpg") || lowerUri.endsWith(".jpeg") || lowerUri.endsWith(".png") || lowerUri.endsWith(".webp") -> MediaKind.Photo
    mime.startsWith("video/") -> MediaKind.Video
    else -> MediaKind.Document
}

internal data class StagedShareFile(
    val path: String,
    val name: String,
    val mime: String,
    val kind: MediaKind,
    val bytes: Long,
    /** Of a photo: how it goes out. */
    val quality: PhotoQuality = PhotoQuality.Standard
)

internal fun extractPendingShare(intent: Intent?): ExpressivePendingShare? {
    if (intent == null) return null
    val action = intent.action ?: return null
    if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return null
    val type = intent.type
    if (type == ContactsContract.Contacts.CONTENT_VCARD_TYPE || type == "text/x-vcard") {
        return ExpressivePendingShare("", emptyList(), type, unsupportedReason = ExMedia.sharingContactCardsVcardIsnT)
    }

    var rawText = intent.getStringExtra(Intent.EXTRA_TEXT)
        ?: intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
        ?: ""
    val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT).orEmpty()
    if (rawText.isNotBlank()) {
        if ((rawText.startsWith("http://") || rawText.startsWith("https://")) && subject.isNotBlank()) {
            rawText = "${subject}\n${rawText}"
        }
    } else if (subject.isNotBlank()) {
        rawText = subject
    }

    val collected = ArrayList<Uri>()
    var missing = false
    fun collect(value: Any?) {
        if (value is Uri && value.scheme == "content" && !AndroidUtilities.isInternalUri(value)) collected.add(value)
        else missing = true
    }
    if (intent.hasExtra(Intent.EXTRA_STREAM)) {
        @Suppress("DEPRECATION")
        if (action == Intent.ACTION_SEND) collect(intent.getParcelableExtra<Parcelable>(Intent.EXTRA_STREAM))
        else {
            val list = intent.getParcelableArrayListExtra<Parcelable>(Intent.EXTRA_STREAM)
            if (list.isNullOrEmpty()) missing = true else list.forEach(::collect)
        }
    }
    intent.clipData?.let { clip ->
        for (i in 0 until clip.itemCount) {
            val item = clip.getItemAt(i)
            if (item.uri != null || item.text == null && item.htmlText == null) collect(item.uri)
        }
    }
    if (collected.isEmpty() && (action == Intent.ACTION_SEND_MULTIPLE ||
            !type.isNullOrBlank() && !type.startsWith("text/"))) missing = true
    val distinctUris = collected.distinct()
    val rawDialogId = intent.getLongExtra("dialogId", 0L)
    val directHash = intent.getStringExtra("hash")
    val slot = UserConfig.selectedAccount
    val account = DialogAccount.of(slot)
    val preselectedDialogId = when {
        account.userId == 0L -> 0L
        intent.hasExtra(Intent.EXTRA_SHORTCUT_ID) -> parseDirectShareShortcutId(intent.getStringExtra(Intent.EXTRA_SHORTCUT_ID), account)
        !directHash.isNullOrEmpty() && directHash == SharedConfig.directShareHash &&
            intent.getStringExtra("expressiveAccountKey") == account.key && intent.getIntExtra("currentAccount", -1) == slot -> rawDialogId
        else -> 0L
    }
    if (!missing && rawText.isBlank() && distinctUris.isEmpty()) return null
    return ExpressivePendingShare(rawText, distinctUris, type, preselectedDialogId,
        preselectedAccountKey = account.key.takeIf { preselectedDialogId != 0L },
        attachmentIssue = if (missing) ExMedia.someAttachmentsAreMissingOrUnreadable else null)
}

/** Staging root that AndroidUtilities.isInternalUri() accepts (Telegram cache dir, then external cache). */
internal fun shareStagingRoot(context: Context): File {
    val candidates = listOfNotNull(
        runCatching { FileLoader.getDirectory(FileLoader.MEDIA_DIR_CACHE) }.getOrNull(),
        context.externalCacheDir,
        File(context.filesDir, "cache")
    )
    for (base in candidates) {
        val root = File(base, "expressive-share")
        if (!(root.mkdirs() || root.isDirectory)) continue
        val internal = runCatching { AndroidUtilities.isInternalUri(Uri.fromFile(File(root, "probe"))) }.getOrDefault(false)
        if (!internal) return root
    }
    return File(context.filesDir, "cache/expressive-share").apply { mkdirs() }
}

internal suspend fun stageShareUris(
    context: Context,
    pending: ExpressivePendingShare,
    accountSlot: Int
): List<StagedShareFile> = withContext(Dispatchers.IO) {
    check(pending.attachmentIssue == null) { pending.attachmentIssue.orEmpty() }
    if (pending.uris.isEmpty()) return@withContext emptyList()
    val maxBytes = maxAttachmentBytesForAccount(accountSlot)
    val rootDir = shareStagingRoot(context)
    val cutoff = System.currentTimeMillis() - 2 * 60 * 60 * 1000L
    rootDir.listFiles()?.forEach { child ->
        if (child.lastModified() < cutoff) child.deleteRecursively()
    }
    val batchDir = File(rootDir, "${pending.token}-${UUID.randomUUID()}").apply { check(mkdirs()) }
    val resolver = context.contentResolver
    val out = ArrayList<StagedShareFile>(pending.uris.size)

    try {
        for ((idx, uri) in pending.uris.withIndex()) {
            currentCoroutineContext().ensureActive()
            require(uri.scheme == "content" && !AndroidUtilities.isInternalUri(uri)) { ExMedia.couldnTReadAttachmentPleaseSelect(idx + 1) }
            val mime = (runCatching { resolver.getType(uri) }.getOrNull() ?: pending.mimeType ?: "application/octet-stream")
                .lowercase(Locale.ROOT)
            val lowerUri = uri.toString().lowercase(Locale.ROOT)
            val kind = classifyShareKind(mime, lowerUri)
            val rawName = runCatching {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
            }.getOrNull()
            val displayName = buildShareFileName(rawName, mime, kind, idx) { m ->
                android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(m)
            }
            // One sub directory per item so equal display names never collide.
            val itemDir = File(batchDir, idx.toString()).apply { check(mkdirs() || isDirectory) }
            val file = File(itemDir, displayName)
            try {
                resolver.openInputStream(uri)?.use { input ->
                    file.outputStream().use { output ->
                        input.copySynced(output) { soFar -> require(soFar < maxBytes) { ExMedia.sharedFileExceedsTheLimit(AndroidUtilities.formatFileSize(maxBytes)) } }
                    }
                } ?: error(ExMedia.couldnTReadSharedContent(displayName))
                require(file.length() > 0L) { ExMedia.cannotSendAnEmptyFile2(displayName) }
                val quality = if (kind == MediaKind.Photo) photoQuality(file) else PhotoQuality.Standard
                out.add(StagedShareFile(file.absolutePath, displayName, mime, kind, file.length(), quality))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error(ExMedia.attachmentIsnTReady(idx + 1, displayName, ownWords(failure).orEmpty()))
            }
        }
        out
    } catch (failure: Throwable) {
        batchDir.deleteRecursively()
        throw failure
    }
}

/** Null for a chat that nothing can be sent to. */
private fun shareTarget(account: DialogAccount, dialogId: Long): ChatSelection? {
    if (dialogId == account.userId) return ChatSelection(account, dialogId, Ex.savedMessages, PeerKind.Self, null)
    if (nativeForwardRestriction(account, dialogId) != null) return null
    val controller = MessagesController.getInstance(account.slot)
    val chat = if (dialogId < 0) controller.getChat(-dialogId) else null
    val peer = chat ?: controller.getUser(dialogId) ?: return null
    val kind = when {
        chat == null -> PeerKind.User
        ChatObject.isChannelAndNotMegaGroup(chat) -> PeerKind.Channel
        else -> PeerKind.Group
    }
    return ChatSelection(account, dialogId, DialogObject.getDialogTitle(peer).ifBlank { ExCommon.chat(dialogId) }, kind, localAvatarFile(account.slot, peer))
}

private fun loadShareableDialogs(account: DialogAccount): List<ChatSelection> {
    if (!account.isCurrent()) return emptyList()
    val dialogs = MessagesController.getInstance(account.slot).getDialogs(0).orEmpty().map { it.id }
    return (listOf(account.userId) + dialogs).distinct().mapNotNull { shareTarget(account, it) }
}

private fun ChatSelection.isForum() = dialogId < 0 &&
    ChatObject.isForum(MessagesController.getInstance(account.slot).getChat(-dialogId))

@Composable
private fun ShareTopicPicker(target: ChatSelection, onSelect: (ChatSelection) -> Unit, onDismiss: () -> Unit) {
    val topics = MessagesController.getInstance(target.account.slot).topicsController
    val revision = rememberNotificationRevision(target.account.slot, NotificationCenter.topicsDidLoaded)
    LaunchedEffect(target) { preloadForumTopics(target.account.slot, target.dialogId) }
    val choices = remember(target, revision) {
        topics.getTopics(-target.dialogId).orEmpty().filter { it.id > 0 && !it.closed && !it.hidden && it !is TLRPC.TL_forumTopicDeleted }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(ExMedia.chooseTopic(target.name)) },
        text = { LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp)) {
            if (choices.isEmpty()) item { Text(ExMedia.noTopicsAvailableLoadTopicsAnd) }
            items(choices, key = { it.id }) { topic ->
                val title = topic.title.orEmpty().ifBlank { ExChat.topic(topic.id) }
                TextButton(onClick = {
                    onSelect(target.copy(initialTopicId = topic.id.toLong(), name = "${target.name} · ${title}"))
                }) { Text(title) }
            }
            if (!topics.endIsReached(-target.dialogId) || choices.isEmpty()) item {
                TextButton(onClick = { topics.loadTopics(-target.dialogId) }) { Text(ExMedia.loadMoreTopics) }
            }
        } },
        confirmButton = { TextButton(onClick = onDismiss) { Text(Ex.cancel) } }
    )
}

@Composable
internal fun ExpressiveShareSheetScreen(
    account: DialogAccount,
    pending: ExpressivePendingShare,
    session: ShareSession,
    current: () -> Boolean,
    onSentAndOpen: (ChatSelection) -> Unit,
    onCancel: () -> Unit
) {
    if (session.owner != account) {
        Text(ExMedia.shareAccountChangedPleaseGoBack)
        return
    }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // P0-8: a cold start lands here before the dialog list is loaded; observe reloads and kick a load.
    var dialogsRevision by remember(account) { mutableIntStateOf(0) }
    var loadingDialogs by remember(account) { mutableStateOf(false) }
    DisposableEffect(account) {
        val center = NotificationCenter.getInstance(account.slot)
        // Typing / online pulses do not change the share targets; only names, pictures and chat info do.
        val observer = NotificationCenter.NotificationCenterDelegate { id, _, args ->
            if (id != NotificationCenter.updateInterfaces || isInterfaceUpdate(id, args, PEER_INFO_UPDATE_MASK)) dialogsRevision++
        }
        center.addObserver(observer, NotificationCenter.dialogsNeedReload)
        center.addObserver(observer, NotificationCenter.updateInterfaces)
        onDispose {
            center.removeObserver(observer, NotificationCenter.dialogsNeedReload)
            center.removeObserver(observer, NotificationCenter.updateInterfaces)
        }
    }
    LaunchedEffect(account) {
        if (account.isCurrent()) {
            val controller = MessagesController.getInstance(account.slot)
            if (controller.getDialogs(0).isNullOrEmpty()) {
                loadingDialogs = true
                controller.loadDialogs(0, 0, 100, true)
                kotlinx.coroutines.delay(8000)
                loadingDialogs = false
            }
        }
    }
    val targets = remember(account, pending.token, dialogsRevision) { loadShareableDialogs(account) }
    LaunchedEffect(targets.size) { if (targets.size > 1) loadingDialogs = false }
    var query by remember(session) { mutableStateOf("") }
    val selected = session.targets
    val stagedFiles = session.staged
    val sending = session.sending
    val staging = session.preparing
    val picker = LocalMultiAttachmentPicker.current
    var chooseTopic by remember(session) { mutableStateOf<ChatSelection?>(null) }
    var discard by remember(session) { mutableStateOf(false) }
    fun select(target: ChatSelection) {
        if (session.locked) return
        if (target.isForum() && target.initialTopicId == 0L) chooseTopic = target
        else if (selected.none { it.shareKey == target.shareKey }) selected.add(target)
    }
    fun unselect(target: ChatSelection) {
        selected.removeAll { it.shareKey == target.shareKey }
        session.results.remove(target.shareKey)
    }
    chooseTopic?.let { target ->
        ShareTopicPicker(target, onSelect = { chooseTopic = null; select(it) }, onDismiss = { chooseTopic = null })
    }
    if (discard) AskDialog(
        ExMedia.discardAllAttachments, ExMedia.discardAttachments, dangerous = true, onDismiss = { discard = false },
        onAction = {
            discard = false
            session.prepareAgain(pending.copy(uris = emptyList(), attachmentIssue = null))
        }
    ) { Text(ExMedia.sendingWillOnlyShareTheText) }
    LaunchedEffect(pending.token) {
        if (pending.preselectedDialogId != 0L && pending.preselectedAccountKey == account.key && !session.preselectionDone && account.isCurrent()) {
            runCatching { loadStoredChat(account, pending.preselectedDialogId) }.onFailure { if (it is CancellationException) throw it }
            if (selected.isEmpty()) shareTarget(account, pending.preselectedDialogId)?.let(::select)
            session.preselectionDone = true
        }
    }
    LaunchedEffect(session, session.source, staging) {
        if (!staging) return@LaunchedEffect
        try {
            session.staged = stageShareUris(context, session.source, account.slot)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            session.fileError = failureText(failure, ExMedia.couldnTReadFileToShare)
        }
        session.preparing = false
    }

    val found = rememberFound(account, query) { wanted -> findStoredChats(account, wanted).mapNotNull { shareTarget(account, it) } }
    val needle = query.trim()
    val filteredTargets = if (needle.isEmpty()) targets
        else (targets.filter { it.name.contains(needle, ignoreCase = true) } + found).distinctBy { it.dialogId }
    val listState = rememberLazyListState()
    HideKeyboardWhileMoving(listState)
    LoadAtEnd(listState, enabled = !session.locked && needle.isEmpty()) { loadMoreChats(account) }

    Column(Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp)
        ) {
            item("share-preview") {
                // It matters who sends it if there is more than one.
                val sender = remember(account) {
                    if (UserConfig.getActivatedAccountsCount() > 1) UserObject.getUserName(UserConfig.getInstance(account.slot).currentUser) else null
                }
                Box(Modifier.padding(horizontal = 8.dp)) { SettingsCard(sender?.let { ExMedia.sendAs(it) }) {
                    if (staging) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                            Text(ExMedia.preparingSharedFiles(session.source.uris.size), style = MaterialTheme.typography.bodySmall)
                        }
                    } else if (stagedFiles.isNotEmpty()) {
                        stagedFiles.forEach { f ->
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Icon(
                                    when (f.kind) {
                                        MediaKind.Photo, MediaKind.Gif -> ExpressiveIcons.Image
                                        MediaKind.Video -> ExpressiveIcons.Video
                                        else -> ExpressiveIcons.File
                                    },
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    "${f.name} · ${AndroidUtilities.formatFileSize(f.bytes)}" + if (f.quality != PhotoQuality.Standard) " · ${f.quality.label}" else "",
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                    OutlinedTextField(
                        value = session.caption,
                        onValueChange = { session.caption = it },
                        label = { Text(if (session.source.uris.isEmpty()) ExMedia.shareText else ExMedia.addACaptionOptional) },
                        maxLines = 5,
                        enabled = !session.locked,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (session.caption.trim().length > 4096) Text(ExMedia.textCanBeAtMost4096, color = MaterialTheme.colorScheme.error)
                    else if (stagedFiles.isNotEmpty() && session.caption.trim().length > 1024) Text(ExMedia.captionIsLongAndWillBe)
                    (pending.unsupportedReason ?: session.fileError)?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                    if (session.fileError != null && !staging && !sending) {
                        TextButton(onClick = { session.prepareAgain() }) { Text(ExMedia.rePrepareAttachments) }
                        if (!session.locked) {
                            if (picker != null) TextButton(onClick = {
                                scope.launch {
                                    try {
                                        val uris = picker(MediaKind.Document)
                                        if (uris.isNotEmpty() && !session.locked) session.prepareAgain(pending.copy(
                                            uris = uris, attachmentIssue = null, mimeType = null))
                                    } catch (cancelled: CancellationException) { throw cancelled }
                                    catch (e: Exception) { session.fileError = failureText(e, ExMedia.couldnTReplaceWithSelectedFile) }
                                }
                            }) { Text(ExMedia.selectFileAgain) }
                            TextButton(onClick = { discard = true }) { Text(ExMedia.discardAttachments) }
                        }
                    }
                } }
            }
            // How it went with each of them. Until then their names stand above the button.
            if (session.locked || session.results.isNotEmpty()) items(selected, key = { "selected:${it.shareKey.storageKey}" }) { target ->
                val status = session.results[target.shareKey]
                val state = when (status?.status) {
                    ShareStatus.Submitted -> ExMedia.submitted
                    ShareStatus.Failed -> ExMedia.notSubmitted(status.reason)
                    ShareStatus.Uncertain -> ExMedia.pendingCheckReviewTheChatTo
                    null -> if (sending) ExMedia.checking else ExMedia.notSentYet
                }
                Text("${target.name} · ${state}", Modifier.padding(horizontal = 8.dp, vertical = 6.dp), style = MaterialTheme.typography.bodyMedium)
            }
            if (session.locked) return@LazyColumn
            if (loadingDialogs) {
                item("share-loading") {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp) }
                }
            }
            item("share-search") {
                SearchField(query, { query = it }, Modifier.padding(horizontal = 8.dp, vertical = 8.dp), ExSettings.searchChats)
            }

            items(filteredTargets, key = { it.dialogId }) { target ->
                // Of a forum it is a topic that is chosen, in a window of its own.
                val forum = target.isForum()
                val isPicked = selected.any { it.shareKey == target.shareKey }
                PeerRow(
                    target.name, target.dialogId, target.kind, if (forum) ExMedia.chooseTopic2 else "", chosen = if (forum) null else isPicked,
                    enabled = !sending, avatarFile = target.avatarFile, onClick = { if (isPicked) unselect(target) else select(target) }
                )
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        if (!session.locked && selected.isNotEmpty()) ChosenNames(selected.map { it.name }, Modifier.padding(top = 6.dp)) { unselect(selected[it]) }
        Row(Modifier.fillMaxWidth().padding(horizontal = PAGE_EDGE, vertical = 10.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
            val count = session.remaining.size
            // All of it was handed over, one way or another. What is left to do is to leave.
            if (session.locked && !sending && count == 0) Button(onClick = onCancel, shape = RoundedCornerShape(16.dp), modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text(Ex.close) }
            else Button(
                onClick = {
                    if (!session.canSubmit) return@Button
                    val text = session.caption.trim()
                    val files = session.staged
                    scope.launch {
                        var prepared: PreparedShare? = null
                        val complete = session.send(validate = { target ->
                            prepared = prepareShareTarget(context, account, target, text, files, current)
                        }, submit = { target ->
                            checkNotNull(prepared).submit(target.shareKey, current)
                        }, current = current)
                        if (complete && current() && account.isCurrent() && UserConfig.selectedAccount == account.slot && !isExpressivePasscodeLocked()) onSentAndOpen(selected.first())
                        else {
                            if (files.isNotEmpty()) {
                                try { withContext(Dispatchers.IO) { validateStagedFiles(files, maxAttachmentBytesForAccount(account.slot)) } }
                                catch (failure: IllegalStateException) { session.fileError = failure.message }
                            }
                            listState.scrollToItem(0)
                        }
                    }
                },
                enabled = session.canSubmit,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.weight(1f).heightIn(min = 48.dp)
            ) {
                Text(when {
                    sending -> ExMedia.submitting
                    session.results.isNotEmpty() -> ExMedia.retryUnsubmitted(count)
                    count > 1 -> ExMedia.send2(count)
                    else -> Ex.send
                })
            }
        }
    }
}
