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
import androidx.compose.ui.text.font.FontWeight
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
    val token: Long = System.nanoTime(),
    /** Non-null when the shared content cannot be sent (e.g. vCard); shown as an explicit error banner. */
    val unsupportedReason: String? = null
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

/** Android 10+ Direct Share shortcut ids are "did3_<peerId>". */
internal fun parseDirectShareShortcutId(shortcutId: String?): Long =
    shortcutId?.takeIf { it.startsWith("did3_") }?.removePrefix("did3_")?.toLongOrNull() ?: 0L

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
    if (action == Intent.ACTION_SEND) {
        @Suppress("DEPRECATION")
        val parcelable = intent.getParcelableExtra<Parcelable>(Intent.EXTRA_STREAM)
        val uri = when (parcelable) {
            is Uri -> parcelable
            null -> null
            else -> runCatching { Uri.parse(parcelable.toString()) }.getOrNull()
        }
        if (uri != null && !AndroidUtilities.isInternalUri(uri)) {
            collected.add(uri)
        } else if (uri == null && intent.clipData != null) {
            val clip = intent.clipData
            if (clip != null) {
                for (i in 0 until clip.itemCount) {
                    val itemUri = clip.getItemAt(i)?.uri
                    if (itemUri != null && !AndroidUtilities.isInternalUri(itemUri)) {
                        collected.add(itemUri)
                    }
                }
            }
        }
    } else {
        @Suppress("DEPRECATION")
        val list = intent.getParcelableArrayListExtra<Parcelable>(Intent.EXTRA_STREAM)
        if (list != null) {
            for (item in list) {
                val uri = when (item) {
                    is Uri -> item
                    else -> runCatching { Uri.parse(item.toString()) }.getOrNull()
                }
                if (uri != null && !AndroidUtilities.isInternalUri(uri)) {
                    collected.add(uri)
                }
            }
        } else if (intent.clipData != null) {
            val clip = intent.clipData
            if (clip != null) {
                for (i in 0 until clip.itemCount) {
                    val itemUri = clip.getItemAt(i)?.uri
                    if (itemUri != null && !AndroidUtilities.isInternalUri(itemUri)) {
                        collected.add(itemUri)
                    }
                }
            }
        }
    }

    val distinctUris = collected.distinct()
    val rawDialogId = intent.getLongExtra("dialogId", 0L)
    val directHash = intent.getStringExtra("hash")
    val preselectedDialogId = if (
        rawDialogId != 0L &&
        !SharedConfig.directShareHash.isNullOrEmpty() &&
        SharedConfig.directShareHash == directHash
    ) rawDialogId else parseDirectShareShortcutId(intent.getStringExtra(Intent.EXTRA_SHORTCUT_ID))
    if (rawText.isBlank() && distinctUris.isEmpty()) return null
    return ExpressivePendingShare(rawText, distinctUris, type, preselectedDialogId)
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

private suspend fun stageShareUris(
    context: Context,
    pending: ExpressivePendingShare,
    accountSlot: Int
): List<StagedShareFile> = withContext(Dispatchers.IO) {
    if (pending.uris.isEmpty()) return@withContext emptyList()
    val maxBytes = maxAttachmentBytesForAccount(accountSlot)
    val rootDir = shareStagingRoot(context)
    val cutoff = System.currentTimeMillis() - 2 * 60 * 60 * 1000L
    rootDir.listFiles()?.forEach { child ->
        if (child.lastModified() < cutoff) child.deleteRecursively()
    }
    val batchDir = File(rootDir, pending.token.toString()).apply { check(mkdirs() || isDirectory) }
    val resolver = context.contentResolver
    val out = ArrayList<StagedShareFile>(pending.uris.size)

    for ((idx, uri) in pending.uris.withIndex()) {
        currentCoroutineContext().ensureActive()
        val mime = (resolver.getType(uri) ?: pending.mimeType ?: "application/octet-stream")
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
        } catch (t: Throwable) {
            file.delete()
            throw t
        }
    }
    out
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

/** Hands everything that is shared to Telegram: pictures and videos first, then GIFs, then files. */
internal fun dispatchShareToTarget(
    accountSlot: Int,
    targetDialogId: Long,
    captionText: String,
    staged: List<StagedShareFile>
) {
    val trimmed = captionText.trim()
    if (staged.isEmpty()) {
        require(trimmed.isNotEmpty()) { "没有可发送的内容。" }
        val params = SendMessagesHelper.SendMessageParams.of(trimmed, targetDialogId).apply {
            notify = true
        }
        SendMessagesHelper.getInstance(accountSlot).sendMessage(params)
        return
    }

    val (gifs, rest) = staged.partition { it.kind == MediaKind.Gif }
    // Where files are not allowed, a long picture can only be a sharper photo.
    val chat = if (targetDialogId < 0) MessagesController.getInstance(accountSlot).getChat(-targetDialogId) else null
    val files = chat == null || ChatObject.canSendDocument(chat)
    val (mediaFiles, docFiles) = rest.partition { it.kind == MediaKind.Video || (it.kind == MediaKind.Photo && (it.quality != PhotoQuality.Original || !files)) }
    // A text that is short enough goes along with whatever is first.
    val separateText = trimmed.length > 1024
    var firstCaption = trimmed.takeIf { it.isNotEmpty() && !separateText }
    fun takeCaption(): String? = firstCaption.also { firstCaption = null }

    fun sendMedia(media: ArrayList<SendMessagesHelper.SendingMediaInfo>, album: Boolean) {
        SendMessagesHelper.prepareSendingMedia(
            AccountInstance.getInstance(accountSlot),
            media,
            targetDialogId,
            null,
            null,
            null,
            null,
            false,
            album,
            null,
            true,
            0,
            0,
            CHAT_MODE_DEFAULT,
            false,
            null,
            null,
            0L,
            false,
            0L,
            0L,
            null
        )
    }

    if (mediaFiles.isNotEmpty()) {
        val infos = mediaFiles.mapTo(ArrayList(mediaFiles.size)) { file ->
            SendMessagesHelper.SendingMediaInfo().apply {
                path = file.path
                isVideo = file.kind == MediaKind.Video
                forceImage = file.kind == MediaKind.Photo
                highQuality = file.quality != PhotoQuality.Standard
                caption = takeCaption()
            }
        }
        // The helper only looks at highQuality on its way to an album, also to one of a single photo.
        sendMedia(infos, infos.size > 1 || infos.first().highQuality)
    }
    // One by one, and not as files: in an album they would be still pictures, and as files nobody would see them move.
    gifs.forEach { file -> sendMedia(arrayListOf(SendMessagesHelper.SendingMediaInfo().apply { path = file.path; caption = takeCaption() }), false) }

    if (docFiles.isNotEmpty()) {
        val paths = ArrayList<String>(docFiles.map { it.path })
        val fileCaption = takeCaption()
        // Files are prepared apart from the pictures, and would overtake them.
        SendMessagesHelper.afterPreparedMedia {
            SendMessagesHelper.prepareSendingDocuments(
                AccountInstance.getInstance(accountSlot),
                paths,
                paths,
                null,
                fileCaption,
                docFiles.firstOrNull()?.mime,
                targetDialogId,
                null,
                null,
                null,
                null,
                null,
                true,
                0,
                null,
                null,
                0L,
                false,
                0L
            )
        }
    }

    if (separateText) {
        val params = SendMessagesHelper.SendMessageParams.of(trimmed, targetDialogId).apply {
            notify = true
        }
        SendMessagesHelper.getInstance(accountSlot).sendMessage(params)
    }
}

@Composable
internal fun ExpressiveShareSheetScreen(
    account: DialogAccount,
    pending: ExpressivePendingShare,
    onSentAndOpen: (ChatSelection) -> Unit,
    onCancel: () -> Unit
) {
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
    var caption by remember(pending.token) { mutableStateOf(pending.text) }
    var query by remember(pending.token) { mutableStateOf("") }
    val selected = remember(pending.token) { mutableStateListOf<ChatSelection>() }
    var stagedFiles by remember(pending.token) { mutableStateOf<List<StagedShareFile>>(emptyList()) }
    var staging by remember(pending.token) { mutableStateOf(pending.uris.isNotEmpty()) }
    var sending by remember(pending.token) { mutableStateOf(false) }
    var error by remember(pending.token) { mutableStateOf<String?>(pending.unsupportedReason) }

    LaunchedEffect(pending.token, targets) {
        if (pending.preselectedDialogId != 0L && selected.isEmpty() && account.isCurrent()) {
            runCatching { loadStoredChat(account, pending.preselectedDialogId) }.onFailure { if (it is CancellationException) throw it }
            if (selected.isEmpty()) shareTarget(account, pending.preselectedDialogId)?.let { selected.add(it) }
        }
    }

    LaunchedEffect(pending.token) {
        if (pending.uris.isEmpty()) {
            stagedFiles = emptyList()
            staging = false
            return@LaunchedEffect
        }
        staging = true
        error = null
        try {
            stagedFiles = stageShareUris(context, pending, account.slot)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            error = t.message ?: "读取分享文件失败。"
        } finally {
            staging = false
        }
    }

    val found = rememberFound(account, query) { wanted -> findStoredChats(account, wanted).mapNotNull { shareTarget(account, it) } }
    val needle = query.trim()
    val listed = remember(targets) { targets.mapTo(HashSet()) { it.dialogId } }
    // What was picked stays in sight, also when the list has not got to it yet.
    val filteredTargets = if (needle.isEmpty()) selected.filter { it.dialogId !in listed } + targets
        else (targets.filter { it.name.contains(needle, ignoreCase = true) } + found).distinctBy { it.dialogId }
    val listState = rememberLazyListState()
    LoadAtEnd(listState, enabled = needle.isEmpty()) { loadMoreChats(account) }

    Column(Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item("share-preview") {
                SettingsCard("分享内容") {
                    if (staging) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                            Text("正在准备 ${pending.uris.size} 个共享文件…", style = MaterialTheme.typography.bodySmall)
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
                        value = caption,
                        onValueChange = { caption = it; error = null },
                        label = { Text(if (pending.uris.isEmpty()) "分享文本" else "附带说明（可选）") },
                        minLines = 2,
                        maxLines = 5,
                        enabled = !sending,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    error?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                }
            }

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
                val isPicked = selected.any { it.dialogId == target.dialogId }
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = if (isPicked) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f) else MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth().clickable(enabled = !sending) {
                        if (isPicked) selected.removeAll { it.dialogId == target.dialogId }
                        else selected.add(target)
                    }
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Checkbox(
                            checked = isPicked,
                            enabled = !sending,
                            onCheckedChange = { next ->
                                if (next) {
                                    if (selected.none { it.dialogId == target.dialogId }) selected.add(target)
                                } else {
                                    selected.removeAll { it.dialogId == target.dialogId }
                                }
                            }
                        )
                        ExpressiveAvatar(target.name, target.dialogId, target.kind, target.avatarFile, size = 40.dp)
                        Column(Modifier.weight(1f)) {
                            Text(target.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                when (target.kind) {
                                    PeerKind.Self -> "个人收藏"
                                    PeerKind.User -> "私聊"
                                    PeerKind.Group -> "群组"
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
            ) { Text(Ex.cancel) }
            Button(
                onClick = {
                    if (!account.isCurrent() || isExpressivePasscodeLocked()) {
                        error = "当前账号或锁定状态已变化，无法发送。"
                        return@Button
                    }
                    if (selected.isEmpty()) return@Button
                    if (stagedFiles.isEmpty() && caption.isBlank()) {
                        error = "请输入要发送的文字内容。"
                        return@Button
                    }
                    sending = true
                    error = null
                    val targetsSnapshot = selected.toList()
                    scope.launch {
                        runCatching {
                            targetsSnapshot.forEach { target ->
                                dispatchShareToTarget(account.slot, target.dialogId, caption, stagedFiles)
                            }
                        }.onSuccess {
                            onSentAndOpen(targetsSnapshot.first())
                        }.onFailure { err ->
                            error = err.message ?: "发送共享内容失败。"
                        }
                        sending = false
                    }
                },
                enabled = pending.unsupportedReason == null && !staging && !sending && selected.isNotEmpty() && (stagedFiles.isNotEmpty() || caption.isNotBlank()),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.weight(1.5f).heightIn(min = 46.dp)
            ) {
                Text(
                    if (sending) "正在发送…"
                    else if (selected.isEmpty()) "请选择会话"
                    else "发送（${selected.size}）"
                )
            }
        }
    }
}
