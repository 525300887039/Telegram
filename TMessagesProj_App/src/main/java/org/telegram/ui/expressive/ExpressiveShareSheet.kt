package org.telegram.ui.expressive

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Parcelable
import android.provider.ContactsContract
import android.provider.OpenableColumns
import androidx.compose.foundation.clickable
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
            MediaKind.Photo -> "分享图片_${index + 1}"
            MediaKind.Video -> "分享视频_${index + 1}"
            MediaKind.Gif -> "分享动图_${index + 1}"
            else -> "分享文件_${index + 1}"
        }
    }
    val hasExt = base.substringAfterLast('.', "").let { it.isNotEmpty() && it.length <= 8 && it != base }
    // SendMessagesHelper knows a GIF by its name alone.
    if (kind == MediaKind.Gif) return if (base.endsWith(".gif")) base else (if (hasExt) base.substringBeforeLast('.') else base) + ".gif"
    return if (hasExt || ext.isNullOrBlank()) base else "$base.$ext"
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
        return ExpressivePendingShare("", emptyList(), type, unsupportedReason = "暂不支持分享联系人名片（vCard），请改用文本或文件方式分享。")
    }

    var rawText = intent.getStringExtra(Intent.EXTRA_TEXT)
        ?: intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
        ?: ""
    val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT).orEmpty()
    if (rawText.isNotBlank()) {
        if ((rawText.startsWith("http://") || rawText.startsWith("https://")) && subject.isNotBlank()) {
            rawText = "$subject\n$rawText"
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
    val config = UserConfig.getInstance(slot)
    val account = DialogAccount(slot, config.clientUserId, config.loginTime)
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
        attachmentIssue = if (missing) "有附件缺失或无法读取，请重新选择文件。" else null)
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
            require(uri.scheme == "content" && !AndroidUtilities.isInternalUri(uri)) { "第 ${idx + 1} 个附件无法读取，请重新选择。" }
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
                        val buffer = ByteArray(65536)
                        var total = 0L
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            total += read
                            require(total < maxBytes) { "共享文件超过 ${AndroidUtilities.formatFileSize(maxBytes)} 上限。" }
                            output.write(buffer, 0, read)
                        }
                        output.fd.sync()
                    }
                } ?: error("无法读取系统共享的内容（$displayName）。")
                require(file.length() > 0L) { "不能发送空文件（$displayName）。" }
                val quality = if (kind == MediaKind.Photo) photoQuality(file) else PhotoQuality.Standard
                out.add(StagedShareFile(file.absolutePath, displayName, mime, kind, file.length(), quality))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error("第 ${idx + 1} 个附件「$displayName」准备失败。${failure.message.orEmpty()}")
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
    if (dialogId == account.userId) return ChatSelection(account, dialogId, "收藏消息", PeerKind.Self, null)
    if (nativeForwardRestriction(account, dialogId) != null) return null
    val controller = MessagesController.getInstance(account.slot)
    val chat = if (dialogId < 0) controller.getChat(-dialogId) else null
    val peer = chat ?: controller.getUser(dialogId) ?: return null
    val kind = when {
        chat == null -> PeerKind.User
        ChatObject.isChannelAndNotMegaGroup(chat) -> PeerKind.Channel
        else -> PeerKind.Group
    }
    return ChatSelection(account, dialogId, DialogObject.getDialogTitle(peer).ifBlank { "会话 $dialogId" }, kind, localAvatarFile(account.slot, peer))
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
    var revision by remember(target) { mutableIntStateOf(0) }
    DisposableEffect(target) {
        val center = NotificationCenter.getInstance(target.account.slot)
        val observer = NotificationCenter.NotificationCenterDelegate { _, _, _ -> revision++ }
        center.addObserver(observer, NotificationCenter.topicsDidLoaded)
        preloadForumTopics(target.account.slot, target.dialogId)
        onDispose { center.removeObserver(observer, NotificationCenter.topicsDidLoaded) }
    }
    val choices = remember(target, revision) {
        topics.getTopics(-target.dialogId).orEmpty().filter { it.id > 0 && !it.closed && !it.hidden && it !is TLRPC.TL_forumTopicDeleted }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("${target.name} · 选择话题") },
        text = { LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp)) {
            if (choices.isEmpty()) item { Text("暂无可用话题，请加载后重试。") }
            items(choices, key = { it.id }) { topic ->
                val title = topic.title.orEmpty().ifBlank { "话题 #${topic.id}" }
                TextButton(onClick = {
                    onSelect(target.copy(initialTopicId = topic.id.toLong(), name = "${target.name} · $title"))
                }) { Text(title) }
            }
            if (!topics.endIsReached(-target.dialogId) || choices.isEmpty()) item {
                TextButton(onClick = { topics.loadTopics(-target.dialogId) }) { Text("加载更多话题") }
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
        Text("分享账号已变化，请返回后重新分享。")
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
    chooseTopic?.let { target ->
        ShareTopicPicker(target, onSelect = { chooseTopic = null; select(it) }, onDismiss = { chooseTopic = null })
    }
    if (discard) AlertDialog(
        onDismissRequest = { discard = false },
        title = { Text("放弃所有附件？") },
        text = { Text("之后点发送只会分享文字。") },
        confirmButton = { TextButton(onClick = {
            discard = false
            session.prepareAgain(pending.copy(uris = emptyList(), attachmentIssue = null))
        }) { Text("放弃附件，仅保留文字") } },
        dismissButton = { TextButton(onClick = { discard = false }) { Text(Ex.cancel) } }
    )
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
            session.fileError = failure.message ?: "读取分享文件失败。"
        }
        session.preparing = false
    }

    val found = rememberFound(account, query) { wanted -> findStoredChats(account, wanted).mapNotNull { shareTarget(account, it) } }
    val needle = query.trim()
    val filteredTargets = if (needle.isEmpty()) targets
        else (targets.filter { it.name.contains(needle, ignoreCase = true) } + found).distinctBy { it.dialogId }
    val listState = rememberLazyListState()
    LoadAtEnd(listState, enabled = !session.locked && needle.isEmpty()) { loadMoreChats(account) }

    Column(Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item("share-preview") {
                SettingsCard("分享内容 · 账号 ${account.slot + 1}（${account.userId}）") {
                    if (staging) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                            Text("正在准备 ${session.source.uris.size} 个共享文件…", style = MaterialTheme.typography.bodySmall)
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
                        label = { Text(if (session.source.uris.isEmpty()) "分享文本" else "附带说明（可选）") },
                        minLines = 2,
                        maxLines = 5,
                        enabled = !session.locked,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (session.caption.trim().length > 4096) Text("文字最多 4096 字符。", color = MaterialTheme.colorScheme.error)
                    else if (stagedFiles.isNotEmpty() && session.caption.trim().length > 1024) Text("说明较长，将在附件全部提交后单独发送。")
                    (pending.unsupportedReason ?: session.fileError)?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                    if (session.fileError != null && !staging && !sending) {
                        TextButton(onClick = { session.prepareAgain() }) { Text("重新准备附件") }
                        if (!session.locked) {
                            if (picker != null) TextButton(onClick = {
                                scope.launch {
                                    try {
                                        val uris = picker(MediaKind.Document)
                                        if (uris.isNotEmpty() && !session.locked) session.prepareAgain(pending.copy(
                                            uris = uris, attachmentIssue = null, mimeType = null))
                                    } catch (cancelled: CancellationException) { throw cancelled }
                                    catch (e: Exception) { session.fileError = e.message ?: "重新选择失败。" }
                                }
                            }) { Text("重新选择文件") }
                            TextButton(onClick = { discard = true }) { Text("放弃附件") }
                        }
                    }
                }
            }
            items(selected, key = { "selected:${it.shareKey.storageKey}" }) { target ->
                val status = session.results[target.shareKey]
                val state = when (status?.status) {
                    ShareStatus.Submitted -> "已提交到本机发送队列"
                    ShareStatus.Failed -> "未提交 · ${status.reason}"
                    ShareStatus.Uncertain -> "待核对，请查看会话，避免重复发送"
                    null -> if (sending) "正在核对" else "已选择"
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("${target.name}（${target.dialogId}）" +
                        (if (target.initialTopicId > 0) " · 话题 #${target.initialTopicId}" else "") + "\n$state",
                        Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    if (!session.locked) TextButton(onClick = {
                        selected.remove(target)
                        session.results.remove(target.shareKey)
                    }) { Text("移除") }
                }
            }
            if (session.locked) return@LazyColumn
            if (loadingDialogs) {
                item("share-loading") {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        Text("正在加载会话列表…", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            item("share-search") {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text("搜索目标聊天、群组或频道") },
                    leadingIcon = { Icon(ExpressiveIcons.Search, null, Modifier.size(20.dp)) },
                    trailingIcon = if (query.isNotEmpty()) ({
                        IconButton(onClick = { query = "" }) {
                            Icon(ExpressiveIcons.Close, contentDescription = "清除", modifier = Modifier.size(18.dp))
                        }
                    }) else null,
                    singleLine = true,
                    shape = RoundedCornerShape(24.dp),
                    modifier = Modifier.fillMaxWidth()
                )
            }

            items(filteredTargets, key = { it.dialogId }) { target ->
                val isPicked = selected.any { it.shareKey == target.shareKey }
                val forum = target.isForum()
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = if (isPicked) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f) else MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth().clickable(enabled = !sending) {
                        if (isPicked) {
                            selected.removeAll { it.shareKey == target.shareKey }
                            session.results.remove(target.shareKey)
                        } else select(target)
                    }
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        if (!forum) Checkbox(checked = isPicked, onCheckedChange = null)
                        ExpressiveAvatar(target.name, target.dialogId, target.kind, target.avatarFile, size = 40.dp)
                        Column(Modifier.weight(1f)) {
                            Text(target.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                when (target.kind) {
                                    PeerKind.Self -> "个人收藏"
                                    PeerKind.User -> "私聊"
                                    PeerKind.Group -> if (forum) "群组 · 选择话题" else "群组"
                                    PeerKind.Channel -> "频道"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedButton(
                onClick = onCancel,
                enabled = !sending,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.weight(1f).heightIn(min = 46.dp)
            ) { Text(if (session.locked) "关闭" else Ex.cancel) }
            val count = session.remaining.size
            Button(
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
                modifier = Modifier.weight(1.5f).heightIn(min = 46.dp)
            ) {
                Text(when {
                    sending -> "正在提交…"
                    selected.isEmpty() -> "请选择会话"
                    count == 0 -> "请到会话核对"
                    session.results.isNotEmpty() -> "重试未提交项（$count）"
                    else -> "发送（$count）"
                })
            }
        }
    }
}
