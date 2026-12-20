package org.telegram.debug

import org.telegram.ui.expressive.*

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.telegram.messenger.*
import org.telegram.tgnet.TLRPC
import java.io.File

/** A helper of the check's own must not hear of the files of the app any longer. On the main thread. */
internal fun stopListening(sender: SendMessagesHelper, slot: Int) {
    val center = NotificationCenter.getInstance(slot)
    for (event in intArrayOf(NotificationCenter.fileUploaded, NotificationCenter.fileUploadProgressChanged,
        NotificationCenter.fileUploadFailed, NotificationCenter.filePreparingStarted, NotificationCenter.fileNewChunkAvailable,
        NotificationCenter.filePreparingFailed, NotificationCenter.httpFileDidFailedLoad, NotificationCenter.httpFileDidLoad,
        NotificationCenter.fileLoaded, NotificationCenter.fileLoadFailed)) center.removeObserver(sender, event)
}

/** A GIF of two pictures, each of them a single pixel. */
internal fun movingGif(file: File): File {
    val picture = byteArrayOf(0x21, 0xF9.toByte(), 4, 0, 10, 0, 0, 0, 0x2C, 0, 0, 0, 0, 1, 0, 1, 0, 0, 2, 2, 0x44, 1, 0)
    file.writeBytes("GIF89a".toByteArray() + byteArrayOf(1, 0, 1, 0, 0x80.toByte(), 0, 0, 0, 0, 0, -1, -1, -1) + picture + picture + 0x3B)
    return file
}

/** Real content streams and TL parameters; transport is a counter, never a network sender/loader. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
internal fun ReadOnlyDialogsCheck.checkMediaTransfers(activity: Activity) {
    fun progress(text: String) = sendStatus(0, Bundle().apply { putString("stream", "Transfers: $text\n") })
    val fixtureContext = transferFixtureContext(activity)
    val key = ChatKey(DialogAccount(0, 901, 902), -903)
    val prefs = targetContext.getSharedPreferences("expressive-transfers-check", Context.MODE_PRIVATE)
    prefs.edit().clear().commit()
    val store = ChatDraftStore(prefs)
    val inputDir = File(targetContext.filesDir, "cache/transfers-check").apply { mkdirs() }
    val image = File(inputDir, "图片.png")
    val video = File(inputDir, "video.mp4")
    val file = File(inputDir, "sample.txt").apply { writeText("文件内容") }
    val empty = File(inputDir, "empty.txt").apply { writeBytes(byteArrayOf()) }
    val gif = movingGif(File(inputDir, "动图.gif"))
    val bitmap = Bitmap.createBitmap(320, 200, Bitmap.Config.ARGB_8888).apply { eraseColor(0xff6750a4.toInt()) }
    image.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
    context.assets.open("expressive-local-video.mp4").use { input -> video.outputStream().use { input.copyTo(it) } }
    fun uri(f: File) = Uri.Builder().scheme("content").authority(targetContext.packageName + ".provider")
        .appendPath("cache").appendPath("transfers-check").appendPath(f.name).build()
    var sends = 0
    var retries = 0
    var rows by mutableStateOf(emptyList<CachedMessage>())
    var permission: String? = null
    var native = NativeDraft()
    val business = ChatBusiness({ native }, { permission }, { draft, token, expected ->
        check(draft.attachment != null && token == draft.submission && expected == native)
        val row = TLRPC.TL_message().apply {
            id = -31; random_id = 567; out = true; dialog_id = key.dialogId
            params = hashMapOf("expressive_submission" to token, "expressive_album_index" to "0")
        }
        check(store.checkpoint(key, token, listOf(row)))
        sends++
    }, { message -> check(message.id == -31 && message.source?.random_id == 567L); retries++ }, mediaPermission = { permission })
    fun capture(name: String) {
        settle(); android.os.SystemClock.sleep(300); settle()
        val shot = checkNotNull(uiAutomation.takeScreenshot())
        File(targetContext.filesDir, "transfer-$name.png").outputStream().use { shot.compress(Bitmap.CompressFormat.PNG, 100, it) }; shot.recycle()
    }
    try {
        progress("content URI import, type validation, private scope, durable attachment, photo/video/document parameters")
        for ((kind, mime) in listOf(MediaKind.Photo to "*/*", MediaKind.Video to "video/*", MediaKind.Document to "*/*")) {
            val intent = attachmentIntent(kind)
            check(intent.action == android.content.Intent.ACTION_OPEN_DOCUMENT && intent.type == mime && intent.hasCategory(android.content.Intent.CATEGORY_OPENABLE))
            if (kind == MediaKind.Photo) {
                check(intent.getStringArrayExtra(android.content.Intent.EXTRA_MIME_TYPES)?.contentEquals(arrayOf("image/*", "video/*")) == true)
                check(intent.getBooleanExtra(android.content.Intent.EXTRA_ALLOW_MULTIPLE, false))
            }
        }
        runBlocking {
            check(runCatching { importAttachment(fixtureContext, key, Uri.fromFile(file), MediaKind.Document) }.isFailure)
            check(runCatching { importAttachment(fixtureContext, key, uri(empty), MediaKind.Document) }.isFailure)
            check(runCatching { importAttachment(fixtureContext, key, uri(file), MediaKind.Photo) }.isFailure)
            check(runCatching { importAttachment(fixtureContext, key, uri(image), MediaKind.Gif) }.isFailure)
            for ((f, kind) in listOf(image to MediaKind.Photo, video to MediaKind.Video, gif to MediaKind.Gif, file to MediaKind.Document)) {
                val imported = importAttachment(fixtureContext, key, uri(f), kind)
                check(File(imported.path).readBytes().contentEquals(f.readBytes()))
                validateAttachment(fixtureContext, key, imported)
                check(runCatching { validateAttachment(fixtureContext, key.copy(topicId = 19), imported) }.isFailure)
                check(runCatching { validateAttachment(fixtureContext, key.copy(account = key.account.copy(loginTime = 903)), imported) }.isFailure)
                val draft = LocalChatDraft("说明", attachment = imported)
                store.write(key, draft); check(store.flush()); check(ChatDraftStore(prefs).read(key) == draft)
                val params = attachmentSendParams(fixtureContext, key, draft, null, null, "test-media")
                check(params.peer == key.dialogId && params.caption == "说明" && params.message == null && params.path == imported.path && params.notify)
                check(params.params["expressive_submission"] == "test-media")
                when (kind) {
                    MediaKind.Photo -> check(params.photo != null && params.photo.sizes.isNotEmpty() && params.document == null)
                    MediaKind.Video -> check(MessageObject.isVideoDocument(params.document) && params.document.attributes.any { it is TLRPC.TL_documentAttributeVideo && it.w > 0 && it.duration > 0 })
                    MediaKind.Gif -> check(MessageObject.isGifDocument(params.document) && params.document.mime_type == "image/gif" && params.document.thumbs.isNotEmpty() && "forceDocument" !in params.params)
                    else -> check(params.document.mime_type == "text/plain" && params.document.size == file.length() && FileLoader.getDocumentFileName(params.document) == file.name)
                }
                check(runCatching { attachmentSendParams(fixtureContext, key, draft.copy(text = "x".repeat(1025)), null, null, "bad") }.isFailure)
                permission = "媒体权限已撤销"
                check(runCatching { submitChatDraft(key, native, draft, store, business) }.isFailure && sends == 0)
                permission = null
                // What another device is writing does not hold the message up.
                native = NativeDraft("另一台设备的草稿", token = "changed")
                val submitted = submitChatDraft(key, native, draft, store, business)
                native = NativeDraft()
                check(submitted.attachment == imported && submitted.submission.isNotBlank() && sends == 1)
                check(runCatching { submitChatDraft(key, native, draft, store, business) }.isFailure && sends == 1)
                val next = store.nextDraft(key, submitted.submission)
                check(next.attachment == null && store.submittedCopies(key).any { it.contains(imported.name) })
                sends = 0
                File(imported.path).delete()
                check(runCatching { attachmentSendParams(fixtureContext, key, draft, null, null, "missing") }.isFailure)
                params.photo?.sizes?.forEach { FileLoader.getInstance(key.account.slot).getPathToAttach(it, true).delete() }
            }
            progress("real photo/video preparation tags each item and preserves the native draft")
            val items = listOf(importAttachment(fixtureContext, key, uri(image), MediaKind.Photo),
                importAttachment(fixtureContext, key, uri(video), MediaKind.Video))
            val album = LocalChatDraft("相册说明").withAttachments(items)
            val infos = prepareOutgoingMedia(fixtureContext, key, album, "test-album", null, null, SendOptions(), true)
            check(infos.map { it.params["expressive_album_index"] } == listOf("0", "1"))
            check(infos.all { it.params["expressive_submission"] == "test-album" && it.params["expressive_keep_draft"] == "1" })
            check(infos.first().caption == album.text && infos.last().caption.isNullOrEmpty() && MessageObject.isVideoDocument(infos.last().document))
            check(infos.first().params["groupId"] != null && infos.first().params["groupId"] == infos.last().params["groupId"] && infos.last().params["final"] == "1")
            check(File(items.last().path).delete())
            check(runCatching { prepareOutgoingMedia(fixtureContext, key, album, "missing-member", null, null, SendOptions(), true) }.isFailure)
        }
        progress("isolated native retry: one failed album member must not wait for missing siblings")
        val sender = object : SendMessagesHelper(key.account.slot) {
            var captured: SendMessageParams? = null
            override fun sendMessage(params: SendMessageParams) { captured = params }
            fun uploading(row: MessageObject) = putToUploadingMessages(row)
            fun stopUploading(id: Int) = removeFromUploadingMessages(id, false)
        }
        runBlocking(Dispatchers.Main) {
            val source = TLRPC.TL_message().apply {
                id = -74; dialog_id = key.dialogId; random_id = 938; out = true; grouped_id = 81
                peer_id = TLRPC.TL_peerChannel().apply { channel_id = -key.dialogId }
                flags = org.telegram.tgnet.TLObject.FLAG_17; message = "说明"; send_state = 2
                params = hashMapOf("expressive_submission" to "retry", "groupId" to "81", "expressive_album_index" to "0")
            }
            val row = MessageObject(key.account.slot, source, false, false)
            try {
                sender.uploading(row)
                val busy = sender.isSendingMessage(row.id)
                sender.stopUploading(row.id)
                check(!sender.isSendingMessage(row.id))
                check(sender.retrySendMessage(row, false, 0))
                val params = checkNotNull(sender.captured)
                check(params.retryMessageObject === row && source.id == -74 && source.random_id == 938L)
                check(params.params["expressive_submission"] == "retry" && params.params["expressive_album_index"] == "0")
                val detached = !params.params.containsKey("groupId") && !params.params.containsKey("final") &&
                    source.grouped_id == 0L && source.flags and org.telegram.tgnet.TLObject.FLAG_17 == 0
                check(busy && detached) { "Native retry: upload busy=$busy, detached from missing siblings=$detached" }
                source.grouped_id = 81
                source.params["groupId"] = "81"
                source.params["final"] = "1"
                source.send_state = MessageObject.MESSAGE_SEND_STATE_SENDING
                check(sender.retrySendMessage(row, true, 0))
                check(source.grouped_id == 81L && source.params["final"] == "1" && source.params["groupId"] == "81")
            } finally { stopListening(sender, key.account.slot) }
        }
        progress("download selection excludes protected/ephemeral/unavailable sources, largest full photo selected")
        val photo = TLRPC.TL_photo().apply { id = 1; dc_id = 2 }
        photo.sizes.add(TLRPC.TL_photoSize().apply { type = "s"; w = 90; h = 90; location = TLRPC.TL_fileLocationToBeDeprecated() })
        val large = TLRPC.TL_photoSize().apply { type = "x"; w = 800; h = 600; location = TLRPC.TL_fileLocationToBeDeprecated() }
        photo.sizes.add(large)
        val source = TLRPC.TL_message().apply { id = 10; media = TLRPC.TL_messageMediaPhoto().apply { this.photo = photo } }
        val row = cachedMessage(source, 10, 1, false, 0)
        check(downloadAttachment(row) === large)
        runBlocking {
            val guarded = checkNotNull(nativeMediaTransfer(key, row, false))
            check(runCatching { guarded.start() }.isFailure)
            check(runCatching { guarded.cancel() }.isFailure)
        }
        check(downloadAttachment(cachedMessage(source, 10, 1, false, 1)) === large)
        source.media.spoiler = true
        check(downloadAttachment(cachedMessage(source, 10, 1, false, 0)) === large)
        source.media.spoiler = false
        val expiredSecret = TLRPC.TL_message().apply {
            id = 11
            media = TLRPC.TL_messageMediaPhoto().apply { ttl_seconds = 10; this.photo = TLRPC.TL_photoEmpty() }
        }
        check(downloadAttachment(cachedMessage(expiredSecret, 11, 1, false, 0)) == null)
        check(downloadAttachment(row.copy(source = null)) == null)
        progress("late picker result must not replace a draft in a different topic")
        val result = CompletableDeferred<Uri?>()
        var target by mutableStateOf(key)
        var picked by mutableStateOf(LocalChatDraft("原话题"))
        var writes = 0
        val beforePicker = attachmentDirectory(fixtureContext, key).listFiles().orEmpty().toSet()
        runOnMainSync {
            checkNotNull(composeView(activity.window.decorView)).setContent {
                CompositionLocalProvider(androidx.compose.ui.platform.LocalContext provides fixtureContext,
                    LocalAttachmentPicker provides { result.await() }) {
                    val picker = rememberAttachmentPickerController(target, picked) { writes++; picked = it }
                    Column(Modifier.fillMaxSize().systemBarsPadding()) {
                        TextButton(onClick = { picker.pick(MediaKind.Document) }) { Text("选择测试附件") }
                        Text(if (picker.selecting) "等待附件" else picked.text)
                    }
                }
            }
        }
        await("picker initially ready") { has("选择测试附件") }
        tap("选择测试附件"); await("picker pending") { has("等待附件") }
        runOnMainSync { target = key.copy(topicId = 87); picked = LocalChatDraft("新话题") }
        await("other topic") { has("新话题") }
        result.complete(uri(file)); settle()
        check(writes == 0 && !picked.hasAttachments && beforePicker == attachmentDirectory(fixtureContext, key).listFiles().orEmpty().toSet()) {
            "Late picker result escaped its original topic: writes=$writes"
        }
        prefs.edit().clear().commit(); sends = 0
        progress("same UI: choose image, preview, remove, picker cancellation, explicit confirmation, no duplicate handoff")
        fun viewerOpen() = has("关闭查看器") || hasDescription("关闭查看器")
        fun closeViewer() = if (has("关闭查看器")) tap("关闭查看器") else tapDescription("关闭查看器")
        var cancelPick = false
        runOnMainSync {
            checkNotNull(composeView(activity.window.decorView)).setContent {
                CompositionLocalProvider(androidx.compose.ui.platform.LocalContext provides fixtureContext, LocalAttachmentPicker provides { kind -> if (cancelPick) null else uri(if (kind == MediaKind.Photo) image else if (kind == MediaKind.Video) video else file) }) {
                    MaterialExpressiveTheme { Column(Modifier.fillMaxSize().systemBarsPadding()) {
                        CachedChatBody(key, Result.success(rows), store, business = business, confirmBeforeSend = true, onRefresh = {})
                    } }
                }
            }
        }
        await("tools button") { hasDescription("附件与工具") }
        tapDescription("附件与工具")
        await("picker actions") { has("选择照片/视频") }
        tap("选择照片/视频"); await("selected image preview") { viewerOpen() && nodes().any { it.contentDescription?.toString() == "全屏本机图片" } }
        capture("preview"); check(sends == 0)
        closeViewer(); await("selected attachment") { hasDescription("发送附件") }
        val original = store.read(key)
        check(original.attachment?.kind == MediaKind.Photo)
        tapDescription("附件与工具"); tap("选择文件")
        await("replace decision") { has("保留原附件") }
        tap("保留原附件")
        check(store.read(key).sameContent(original))
        cancelPick = true
        tapDescription("附件与工具"); tap("选择文件")
        await("confirm before selecting") { has("替换附件") }
        tap("替换附件")
        await("cancelled without replacing the photo") { hasDescription("发送附件") && !has("正在读取所选文件…") }
        check(store.read(key).sameContent(original))
        tap("移除附件"); await("removed attachment") { store.read(key).attachment == null }
        cancelPick = true
        tapDescription("附件与工具"); await("file option") { has("选择文件") }
        tap("选择文件"); await("picker cancel finished") { !has("正在读取所选文件…") }; check(store.read(key).attachment == null && sends == 0)
        cancelPick = false
        tapDescription("附件与工具"); await("file option 2") { has("选择文件") }
        tap("选择文件"); await("file preview") { viewerOpen() && has("此文件暂不支持内置预览。") }
        closeViewer(); await("file send action") { hasDescription("发送附件") }
        tapDescription("发送附件"); await("file review") { has("确认发送") }; capture("confirm")
        tap("取消"); await("confirmation canceled") { !has("确认发送") }; check(sends == 0)
        tapDescription("发送附件"); await("confirm again") { has("确认发送") }; tap("确认发送")
        await("media submission recorded") { sends == 1 && !has("确认发送") && store.read(key).submission.isNotEmpty() }
        check(store.read(key).attachment?.name == "sample.txt")
        runOnMainSync {
            rows = listOf(CachedMessage(-31, "失败附件", 1, true, true,
                source = TLRPC.TL_message().apply { id = -31; dialog_id = key.dialogId; random_id = 567; params = hashMapOf("expressive_submission" to "failed-media") },
                media = CachedMedia(MediaKind.Document, "原附件", file = file), sendState = MessageObject.MESSAGE_SEND_STATE_SEND_ERROR))
        }
        await("failed media retry action") { has("重试原消息") }
        tap("重试原消息"); await("retry original media identity") { retries == 1 }; check(sends == 1)
        progress("same transfer controls: start once, progress, cancel, network failure, retry, upload cancel review")
        var state by mutableStateOf(TransferState())
        var starts = 0; var cancels = 0
        var upload by mutableStateOf(false)
        val transfer = MediaTransfer({ state }, { starts++; state = TransferState(true, .25f) }, { cancels++; state = TransferState() })
        runOnMainSync { checkNotNull(composeView(activity.window.decorView)).setContent {
            MaterialExpressiveTheme { Column(Modifier.fillMaxSize().systemBarsPadding()) { MediaTransferActions(transfer, upload, {}) } }
        } }
        await("download action") { has("下载 / 重试下载") }
        tap("下载 / 重试下载"); await("download progress") { has("下载中 25%") }; check(starts == 1); capture("download")
        tap("取消下载"); await("download stopped") { has("下载 / 重试下载") }; check(cancels == 1)
        tap("下载 / 重试下载"); await("restart download") { has("下载中 25%") }
        runOnMainSync { state = TransferState(error = "离线失败，重试保留原媒体") }
        await("failure surfaced") { has("离线失败，重试保留原媒体") }
        tap("下载 / 重试下载"); await("retry same media") { has("下载中 25%") }; check(starts == 3)
        runOnMainSync { upload = true; state = TransferState(true, .6f) }
        await("upload progress") { has("上传中 60%") }; capture("upload")
        tap("取消本次发送"); await("upload cancel review") { has("确认取消发送") }
        tap("继续发送"); await("keep upload") { !has("确认取消发送") }; check(cancels == 1)
        tap("取消本次发送"); await("upload cancel again") { has("确认取消发送") }; tap("确认取消发送")
        await("upload canceled") { cancels == 2 && !has("确认取消发送") }
        val restoreKey = key.copy(dialogId = -904)
        val restoredAttachment = runBlocking { importAttachment(fixtureContext, restoreKey, uri(file), MediaKind.Document) }
        val restoreStore = ChatDraftStore(targetContext.getSharedPreferences("expressive-transfer-restore", Context.MODE_PRIVATE))
        val pending = LocalChatDraft("另起进程恢复附件 👋", submission = "uncertain-fixture-handoff", attachment = restoredAttachment)
        restoreStore.write(restoreKey, pending) // Pre-journal upgrade case.
        val mixed = restoreKey.copy(topicId = 15)
        val items = runBlocking { listOf(importAttachment(fixtureContext, mixed, uri(gif), MediaKind.Gif),
            importAttachment(fixtureContext, mixed, uri(image), MediaKind.Photo)) }
        restoreStore.beginSubmission(mixed, pending.copy(submission = "mixed", nextText = "新消息").withAttachments(items))
        val first = TLRPC.TL_message().apply {
            id = -43; random_id = 984; out = true; dialog_id = mixed.dialogId
            params = hashMapOf("expressive_submission" to "mixed", "expressive_album_index" to "0")
        }
        check(restoreStore.checkpoint(mixed, "mixed", listOf(first)))
        restoreStore.recordReceipt(mixed, "mixed", arrayOf(-43, 19, first, mixed.dialogId, 0L, 0, false))
        restoreStore.beginSubmission(restoreKey.copy(topicId = 16), pending.copy(submission = "not-started", nextText = "仍在"))
        check(restoreStore.flush())
        progress("PASS: photo/video/file import and parameters, persisted media handoff, explicit transfer UI; no real upload/download/send")
    } catch (failure: Throwable) { capture("failure"); throw failure }
    finally {
        runOnMainSync { checkNotNull(composeView(activity.window.decorView)).setContent { Text("传输检查结束") } }
        prefs.edit().clear().commit(); inputDir.deleteRecursively(); attachmentDirectory(fixtureContext, key).deleteRecursively()
    }
}

internal fun ReadOnlyDialogsCheck.checkMediaTransferRestore() {
    val fixtureContext = transferFixtureContext(targetContext)
    val key = ChatKey(DialogAccount(0, 901, 902), -904)
    val prefs = targetContext.getSharedPreferences("expressive-transfer-restore", Context.MODE_PRIVATE)
    val store = ChatDraftStore(prefs)
    val restored = store.read(key)
    check(restored.text == "另起进程恢复附件 👋" && restored.submission == "uncertain-fixture-handoff")
    val attachment = checkNotNull(restored.attachment)
    validateAttachment(fixtureContext, key, attachment)
    check(File(attachment.path).readText() == "文件内容" && attachment.name == "sample.txt")
    check(store.read(key.copy(account = key.account.copy(loginTime = 903))) == LocalChatDraft())
    runBlocking {
        var sends = 0
        val business = ChatBusiness({ NativeDraft() }, { null }, { _, _, _ -> sends++ }, {})
        check(runCatching { submitChatDraft(key, NativeDraft(), restored, store, business) }.isFailure && sends == 0)
    }
    check(store.nextDraft(key, restored.submission).attachment == null && store.submittedCopies(key).any { it.contains("sample.txt") })
    val mixed = key.copy(topicId = 15)
    check(store.dispatchEntries(mixed, "mixed").map { it.serverId } == listOf(19, 0))
    check(runCatching { store.restoreUnsubmitted(mixed, "mixed") }.isFailure)
    val next = store.nextDraft(mixed, "mixed")
    val photo = next.allAttachments.single()
    check(next.text == "新消息" && photo.kind == MediaKind.Photo && photo.name == "图片.png")
    validateAttachment(fixtureContext, mixed, photo)
    val unstarted = key.copy(topicId = 16)
    store.restoreUnsubmitted(unstarted, "not-started")
    check(store.read(unstarted).text == restored.text + "\n仍在")
    check(store.read(unstarted).allAttachments == restored.allAttachments)
    attachmentDirectory(fixtureContext, mixed).deleteRecursively()
    prefs.edit().clear().commit(); attachmentDirectory(fixtureContext, key).deleteRecursively()
    sendStatus(0, Bundle().apply { putString("stream", "Transfers: fresh process restored attachment bytes, caption and submission lock; duplicate handoff rejected\n") })
}

private fun transferFixtureContext(context: Context) = object : android.content.ContextWrapper(context) {
    override fun getFilesDir(): File = File(context.filesDir, "expressive-transfer-fixtures").apply { mkdirs() }
}
