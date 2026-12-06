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
    val token: Long = System.nanoTime()
)

internal data class StagedShareFile(
    val path: String,
    val name: String,
    val mime: String,
    val kind: String,
    val bytes: Long
)

internal fun extractPendingShare(intent: Intent?): ExpressivePendingShare? {
    if (intent == null) return null
    val action = intent.action ?: return null
    if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return null
    val type = intent.type
    if (type == ContactsContract.Contacts.CONTENT_VCARD_TYPE) return null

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
    ) rawDialogId else 0L
    if (rawText.isBlank() && distinctUris.isEmpty()) return null
    return ExpressivePendingShare(rawText, distinctUris, type, preselectedDialogId)
}

private suspend fun stageShareUris(
    context: Context,
    pending: ExpressivePendingShare
): List<StagedShareFile> = withContext(Dispatchers.IO) {
    if (pending.uris.isEmpty()) return@withContext emptyList()
    val rootDir = File(context.cacheDir, "expressive-share").apply { mkdirs() }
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
        val kind = when {
            mime.startsWith("image/") || lowerUri.endsWith(".jpg") || lowerUri.endsWith(".jpeg") || lowerUri.endsWith(".png") || lowerUri.endsWith(".webp") -> "图片"
            mime.startsWith("video/") -> "视频"
            else -> "文件"
        }
        val rawName = runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull().orEmpty().replace(Regex("[\\p{Cntrl}/\\\\]"), "_").take(120)
        val displayName = rawName.ifBlank {
            when (kind) {
                "图片" -> "分享图片_${idx + 1}.jpg"
                "视频" -> "分享视频_${idx + 1}.mp4"
                else -> "分享文件_${idx + 1}"
            }
        }
        val file = File(batchDir, "${idx}_${UUID.randomUUID()}")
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
                        require(total < FileLoader.DEFAULT_MAX_FILE_SIZE) { "共享文件超过 2000 MiB 上限。" }
                        output.write(buffer, 0, read)
                    }
                    output.fd.sync()
                }
            } ?: error("无法读取系统共享的内容（$displayName）。")
            require(file.length() > 0L) { "不能发送空文件（$displayName）。" }
            out.add(StagedShareFile(file.absolutePath, displayName, mime, kind, file.length()))
        } catch (t: Throwable) {
            file.delete()
            throw t
        }
    }
    out
}

private fun loadShareableDialogs(account: DialogAccount): List<ChatSelection> {
    if (!account.isCurrent()) return emptyList()
    val controller = MessagesController.getInstance(account.slot)
    val dialogs = controller.getDialogs(0).orEmpty()
    val seen = HashSet<Long>()
    val result = ArrayList<ChatSelection>(dialogs.size + 1)

    val saved = ChatSelection(account, account.userId, "收藏消息", PeerKind.Self, null)
    seen.add(account.userId)
    result.add(saved)

    for (d in dialogs) {
        if (!seen.add(d.id)) continue
        if (!DialogObject.isUserDialog(d.id) && !DialogObject.isChatDialog(d.id)) continue
        if (nativeForwardRestriction(account, d.id) != null) continue
        val user = if (d.id > 0) controller.getUser(d.id) else null
        val chat = if (d.id < 0) controller.getChat(-d.id) else null
        val peerObj = user ?: chat ?: continue
        val kind = when {
            d.id == account.userId -> PeerKind.Self
            d.id > 0 -> PeerKind.User
            chat != null && ChatObject.isChannelAndNotMegaGroup(chat) -> PeerKind.Channel
            else -> PeerKind.Group
        }
        val title = if (kind == PeerKind.Self) "收藏消息"
        else DialogObject.getDialogTitle(peerObj).ifBlank { "会话 ${d.id}" }
        result.add(ChatSelection(account, d.id, title, kind, localAvatarFile(account.slot, peerObj)))
    }
    return result
}

private fun dispatchShareToTarget(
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

    val mediaFiles = staged.filter { it.kind == "图片" || it.kind == "视频" }
    val docFiles = staged.filter { it.kind == "文件" }
    var captionSent = false

    if (mediaFiles.isNotEmpty()) {
        val mediaList = ArrayList<SendMessagesHelper.SendingMediaInfo>(mediaFiles.size)
        mediaFiles.forEachIndexed { idx, file ->
            mediaList.add(
                SendMessagesHelper.SendingMediaInfo().apply {
                    path = file.path
                    isVideo = file.kind == "视频"
                    forceImage = file.kind == "图片"
                    if (idx == 0 && docFiles.isEmpty() && trimmed.isNotEmpty() && trimmed.length <= 1024) {
                        caption = trimmed
                        captionSent = true
                    }
                }
            )
        }
        SendMessagesHelper.prepareSendingMedia(
            AccountInstance.getInstance(accountSlot),
            mediaList,
            targetDialogId,
            null,
            null,
            null,
            null,
            false,
            mediaList.size > 1,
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

    if (docFiles.isNotEmpty()) {
        val paths = ArrayList<String>(docFiles.map { it.path })
        val captionArg = if (!captionSent && trimmed.isNotEmpty() && trimmed.length <= 1024) {
            captionSent = true
            trimmed
        } else null
        SendMessagesHelper.prepareSendingDocuments(
            AccountInstance.getInstance(accountSlot),
            paths,
            paths,
            null,
            captionArg,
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

    if (!captionSent && trimmed.isNotEmpty()) {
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
    val targets = remember(account, pending.token) { loadShareableDialogs(account) }
    var caption by remember(pending.token) { mutableStateOf(pending.text) }
    var query by remember(pending.token) { mutableStateOf("") }
    val selected = remember(pending.token) { mutableStateListOf<ChatSelection>() }
    var stagedFiles by remember(pending.token) { mutableStateOf<List<StagedShareFile>>(emptyList()) }
    var staging by remember(pending.token) { mutableStateOf(pending.uris.isNotEmpty()) }
    var sending by remember(pending.token) { mutableStateOf(false) }
    var error by remember(pending.token) { mutableStateOf<String?>(null) }

    LaunchedEffect(pending.token, targets) {
        if (pending.preselectedDialogId != 0L && selected.isEmpty()) {
            targets.firstOrNull { it.dialogId == pending.preselectedDialogId }?.let { selected.add(it) }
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
            stagedFiles = stageShareUris(context, pending)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            error = t.message ?: "读取分享文件失败。"
        } finally {
            staging = false
        }
    }

    val filteredTargets = remember(targets, query) {
        val needle = query.trim()
        if (needle.isEmpty()) targets
        else targets.filter { it.name.contains(needle, ignoreCase = true) }
    }

    Column(Modifier.fillMaxSize()) {
        LazyColumn(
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
                                        "图片" -> ExpressiveIcons.Image
                                        "视频" -> ExpressiveIcons.Video
                                        else -> ExpressiveIcons.File
                                    },
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    "${f.name} · ${AndroidUtilities.formatFileSize(f.bytes)}",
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
            ) { Text("取消") }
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
                enabled = !staging && !sending && selected.isNotEmpty() && (stagedFiles.isNotEmpty() || caption.isNotBlank()),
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
