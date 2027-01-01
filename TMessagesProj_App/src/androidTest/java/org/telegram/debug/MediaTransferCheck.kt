package org.telegram.debug

import org.telegram.ui.expressive.*

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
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
    val retries = mutableListOf<Int>()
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
    }, { message ->
        check(message.id == -31 && message.source?.random_id == 567L || message.id == -34 && message.source?.random_id == 570L)
        retries.add(message.id)
    }, mediaPermission = { permission })
    fun capture(name: String) {
        settle(); android.os.SystemClock.sleep(300); settle()
        val shot = checkNotNull(uiAutomation.takeScreenshot())
        File(targetContext.filesDir, "transfer-$name.png").outputStream().use { shot.compress(Bitmap.CompressFormat.PNG, 100, it) }; shot.recycle()
    }
    try {
        progress("content URI import, type validation, private scope, durable attachment, photo/video/document parameters")
        filePickerIntent().let { intent ->
            check(intent.action == android.content.Intent.ACTION_OPEN_DOCUMENT && intent.type == "*/*" && intent.hasCategory(android.content.Intent.CATEGORY_OPENABLE))
            check(intent.getBooleanExtra(android.content.Intent.EXTRA_ALLOW_MULTIPLE, false))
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
                store.write(key, draft); check(store.flushSuspend()); check(ChatDraftStore(prefs).read(key) == draft)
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
        check(!UserConfig.getInstance(key.account.slot).isClientActivated)
        // markAsError only updates existing rows. These IDs in a synthetic dialog are never inserted.
        val isolatedDialog = -9_000_000_000_000_903L
        val sender = object : SendMessagesHelper(key.account.slot) {
            var captured: SendMessageParams? = null
            val dispatched = mutableListOf<List<Long>>()
            val successors get() = dispatched.size
            val cancellations = mutableListOf<List<Int>>()
            val failures = mutableListOf<Int>()
            override fun sendMessage(params: SendMessageParams) { captured = params }
            override fun performSendMessageRequestMulti(
                request: org.telegram.tgnet.TLObject, msgObjs: ArrayList<MessageObject>, originalPaths: ArrayList<String>,
                parentObjects: ArrayList<Any>, delayedMessage: DelayedMessage, scheduled: Boolean
            ) {
                check(delayedMessage.groupId == 82L)
                val ids = msgObjs.map { it.messageOwner.random_id }
                check((request as TLRPC.TL_messages_sendMultiMedia).multi_media.map { it.random_id } == ids)
                dispatched.add(ids)
            }
            override fun cancelSendingMessage(objects: ArrayList<MessageObject>) {
                cancellations.add(objects.map { it.id })
                cancelPendingRequests(objects)
                cancelPreparingAlbums(objects)
                objects.forEach { stopSending(it.id) }
            }
            override fun processSentMessage(id: Int) {
                check(!isSendingMessage(id))
                failures.add(id)
            }
            fun uploading(row: MessageObject) = putToUploadingMessages(row)
            fun sending(row: MessageObject) = putToSendingMessages(row.messageOwner, false)
            fun stopSending(id: Int) { removeFromSendingMessages(id, false) }
            private fun queue(holder: DelayedMessage?, id: Long, pending: Map<Int, MessageObject>, vararg indices: Int): DelayedMessage {
                val request = TLRPC.TL_messages_sendMultiMedia()
                val group = DelayedMessage(isolatedDialog).apply { initForGroup(id); sendRequest = request }
                for (index in indices) {
                    val item = pending.getValue(index)
                    item.messageOwner.grouped_id = id
                    item.messageOwner.params["groupId"] = id.toString()
                    group.messageObjects.add(item)
                    group.messages.add(item.messageOwner)
                    group.originalPaths.add("file-$index")
                    group.parentObjects.add(index)
                    group.inputMedias.add(TLRPC.TL_inputMediaUploadedPhoto())
                    request.multi_media.add(TLRPC.TL_inputSingleMedia().apply {
                        random_id = item.messageOwner.random_id
                        media = TLRPC.TL_inputMediaPhoto()
                    })
                }
                group.finalGroupMessage = group.messages.last().id
                group.messages.last().params["final"] = "1"
                if (holder == null) trackPreparingAlbum(group)
                else holder.addDelayedRequest(request, group.messageObjects, group.originalPaths, group.parentObjects, group, false)
                return group
            }
            fun checkAwaitingMedia(member: (Int) -> MessageObject, first: Int, removeAll: Boolean) {
                val pending = (first..first + 2).associateWith(member)
                pending.values.forEach { putToSendingMessages(it.messageOwner, false, false) }
                // A still has a file in the path index. B has no paths and two outstanding uploadMedia calls.
                val path = "uploading-predecessor-$first"
                val a = DelayedMessage(isolatedDialog).apply { initForGroup(81); obj = member(first - 1) }
                putToDelayedMessages(path, a)
                val album = queue(null, 82, pending, first, first + 1, first + 2)
                val media = (album.sendRequest as TLRPC.TL_messages_sendMultiMedia).multi_media
                media.first().media = TLRPC.TL_inputMediaUploadedPhoto()
                media.last().media = TLRPC.TL_inputMediaUploadedPhoto()
                fun complete(owner: TLRPC.Message, success: Boolean): Boolean {
                    if (!ownsAlbumMember(album, owner)) return false
                    if (!success) album.markAsError() else {
                        val entry = media.single { it.random_id == owner.random_id }
                        check(entry.media is TLRPC.TL_inputMediaUploadedPhoto)
                        entry.media = TLRPC.TL_inputMediaPhoto()
                        sendReadyToSendGroup(album, false, true)
                    }
                    return true
                }
                val removed = pending.getValue(first).messageOwner
                val selected = if (removeAll) pending.keys.toList() else listOf(first)
                val sentBefore = successors
                val rows = selected.map { pending.getValue(it).messageOwner }
                check(ownsAlbumMember(album, removed))
                val release = checkNotNull(holdForDeletion(rows))
                try {
                    check(holdForDeletion(rows) == null)
                    val reloaded = selected.mapTo(arrayListOf<MessageObject>()) { index ->
                        member(index).apply { messageOwner.grouped_id = 82; messageOwner.params["groupId"] = "82" }
                    }
                    reloaded.first().messageOwner.random_id++
                    check(!cancelBeforeDispatch(reloaded))
                    reloaded.first().messageOwner.random_id--
                    check(cancelBeforeDispatch(reloaded))
                    check(!complete(removed, success = true))
                    check(!complete(removed, success = false))
                } finally { release.run(); release.run() }
                val kept = pending.filterKeys { it !in selected }.values
                val expected = kept.map { it.messageOwner.random_id }
                val last = pending.getValue(first + 2).messageOwner
                check(ownsAlbumMember(album, last) == !removeAll)
                check(complete(last, success = true) == !removeAll)
                check(!complete(last, success = false)) // Already transferred to A, or cancelled.
                check(album.messages.map { it.random_id } == expected)
                val later = (first + 3..first + 4).associateWith(member)
                later.values.forEach { putToSendingMessages(it.messageOwner, false, false) }
                val c = queue(null, 82, later, first + 3, first + 4)
                sendReadyToSendGroup(c, false, true)
                check(successors == sentBefore && getDelayedMessages(path)?.single() === a)
                a.markAsError()
                a.sendDelayedRequests()
                check(getDelayedMessages(path) == null)
                val after = later.values.map { it.messageOwner.random_id }
                check(dispatched.drop(sentBefore) == if (removeAll) listOf(after) else listOf(expected, after))
                if (!removeAll) check(holdForDeletion(kept.map { it.messageOwner }) == null)
                (kept + later.values).forEach { stopSending(it.id) }
            }
            fun checkDeletion(member: (Int) -> MessageObject, first: Int, valid: Boolean, lastOnly: Boolean = false) {
                // No rows on A: markAsError drains its queue without updating storage.
                val a = DelayedMessage(isolatedDialog).apply { initForGroup(81) }
                val pending = (first..(first + 2)).associateWith(member)
                pending.values.forEach { putToSendingMessages(it.messageOwner, false, false) }
                queue(a, 82, pending, first, first + 1, first + 2)
                val selected = if (lastOnly) listOf(first + 2) else pending.keys.toList()
                val rows = selected.map { pending.getValue(it).messageOwner }
                val sentBefore = successors
                val cancelledBefore = cancellations.size
                val release = checkNotNull(holdForDeletion(rows))
                try {
                    a.markAsError() // The first storage read is still pending.
                    check(successors == sentBefore && pending.values.all { isSendingMessage(it.id) })
                    if (valid) {
                        val reloaded = selected.mapTo(arrayListOf<MessageObject>()) { index ->
                            member(index).apply {
                                messageOwner.grouped_id = 82
                                messageOwner.params["groupId"] = "82"
                                if (index == first + 2) messageOwner.params["final"] = "1"
                            }
                        }
                        check(cancelBeforeDispatch(reloaded))
                    }
                } finally { release.run() }
                val kept = pending.filterKeys { !valid || it !in selected }.values
                val expected = kept.map { it.messageOwner.random_id }
                check(dispatched.drop(sentBefore) == if (expected.isEmpty()) emptyList() else listOf(expected))
                check(cancellations.drop(cancelledBefore) == if (valid) listOf(rows.map { it.id }) else emptyList())
                check(pending.values.filter { isSendingMessage(it.id) } == kept.toList())
                val sentAfter = successors
                a.sendDelayedRequests()
                check(successors == sentAfter)
                kept.forEach { stopSending(it.id) }
            }
            fun failAlbum(member: (Int) -> MessageObject, vararg rows: MessageObject): () -> Unit {
                val album = DelayedMessage(isolatedDialog).apply { initForGroup(81) }
                for (row in rows) {
                    album.messageObjects.add(row)
                    album.messages.add(row.messageOwner)
                }
                val pending = (3..10).associateWith(member)
                pending.values.forEach { sending(it) }
                val other = DelayedMessage(isolatedDialog).apply { initForGroup(80) }
                val deleted = queue(album, 83, pending, 3, 4)
                queue(other, 83, pending, 3, 4)
                val next = queue(album, 82, pending, 5, 6, 7, 8, 9, 10)
                next.setRetriedToSend(4, true)
                // Fresh wrappers, as in deleteBatch. Exercise only the in-memory part of cancellation.
                val cancelled = arrayListOf(member(3), member(4), member(6), member(10))
                val changed = cancelPendingRequests(cancelled)
                cancelled.forEach { stopSending(it.id) }
                check(deleted.messageObjects.isEmpty() && changed.single() === next && successors == 0)
                check(next.finalGroupMessage == pending.getValue(9).id && next.messages.last().params["final"] == "1")
                // Two more rows become ineligible after the cancellation pass, before A fails.
                pending.getValue(7).deleted = true
                stopSending(pending.getValue(8).id)
                album.markAsError()
                other.sendDelayedRequests()
                pending.values.forEach { stopSending(it.id) }
                val kept = next.messages.map { it.random_id }
                check(successors == 1 && kept == listOf(5, 9).map { pending.getValue(it).messageOwner.random_id })
                check(next.messageObjects.map { it.messageOwner.random_id } == kept)
                check((next.sendRequest as TLRPC.TL_messages_sendMultiMedia).multi_media.map { it.random_id } == kept)
                check(next.originalPaths == listOf("file-5", "file-9") && next.parentObjects == listOf(5, 9))
                check(next.inputMedias.size == 2 && next.retriedToSendArray.contentEquals(booleanArrayOf(false, true)))
                return { album.markAsError() }
            }
        }
        runBlocking(Dispatchers.Main) {
            fun member(index: Int): MessageObject {
                val msg = TLRPC.TL_message().apply {
                    id = -74 - index; dialog_id = isolatedDialog; random_id = 938L + index; out = true; grouped_id = 81
                    peer_id = TLRPC.TL_peerChannel().apply { channel_id = -isolatedDialog }
                    flags = org.telegram.tgnet.TLObject.FLAG_17; message = "说明"; send_state = MessageObject.MESSAGE_SEND_STATE_SENDING
                    params = hashMapOf("expressive_submission" to "retry", "groupId" to "81", "expressive_album_index" to index.toString())
                }
                return MessageObject(key.account.slot, msg, false, false)
            }
            val row = member(0)
            val source = row.messageOwner
            val sibling = member(1)
            val replaced = member(2)
            val replacement = member(2)
            try {
                sender.uploading(row)
                val busy = sender.isSendingMessage(row.id)
                sender.sending(row) // uploadMultiMedia has submitted uploadMedia for this member.
                sender.uploading(sibling)
                sender.sending(replacement)
                check(sender.isSendingMessageIdDialog(isolatedDialog) && sender.isUploadingMessageIdDialog(isolatedDialog))
                val lateFailure = sender.failAlbum(::member, row, sibling, replaced)
                check(row.isSendError && sibling.isSendError && !replaced.isSendError)
                check(!sender.isSendingMessage(row.id) && !sender.isSendingMessage(sibling.id))
                check(!sender.isUploadingMessageIdDialog(isolatedDialog))
                check(sender.isSendingMessage(replacement.id) && sender.isSendingMessageIdDialog(isolatedDialog))
                sender.stopSending(replacement.id)
                check(!sender.isSendingMessageIdDialog(isolatedDialog) && sender.successors == 1)
                check(sender.retrySendMessage(row, false, 0))
                val params = checkNotNull(sender.captured)
                check(params.retryMessageObject === row && source.id == -74 && source.random_id == 938L)
                check(params.params["expressive_submission"] == "retry" && params.params["expressive_album_index"] == "0")
                val detached = !params.params.containsKey("groupId") && !params.params.containsKey("final") &&
                    source.grouped_id == 0L && source.flags and org.telegram.tgnet.TLObject.FLAG_17 == 0
                check(busy && detached) { "Native retry: upload busy=$busy, detached from missing siblings=$detached" }
                // Different members of the old group can fail while the same object is being retried.
                source.send_state = MessageObject.MESSAGE_SEND_STATE_SENDING
                sender.uploading(row)
                lateFailure()
                check(sender.isSendingMessage(row.id) && sender.isUploadingMessageIdDialog(isolatedDialog))
                sender.sending(row)
                lateFailure()
                check(sender.isSendingMessage(row.id) && sender.isSendingMessageIdDialog(isolatedDialog))
                check(!row.isSendError && sender.failures == listOf(row.id, sibling.id) && sender.successors == 1)
                sender.stopSending(row.id)
                check(!sender.isSendingMessageIdDialog(isolatedDialog) && !sender.isUploadingMessageIdDialog(isolatedDialog))
                source.grouped_id = 81
                source.params["groupId"] = "81"
                source.params["final"] = "1"
                source.send_state = MessageObject.MESSAGE_SEND_STATE_SENDING
                check(sender.retrySendMessage(row, true, 0))
                check(source.grouped_id == 81L && source.params["final"] == "1" && source.params["groupId"] == "81")
                progress("A fails during deletion lookup: cancelling all of queued B dispatches nothing")
                sender.checkDeletion(::member, 11, valid = true)
                progress("A fails during deletion lookup: failed validation resumes B exactly once")
                sender.checkDeletion(::member, 14, valid = false)
                progress("A fails during deletion lookup: removing B's last member dispatches only the other two")
                sender.checkDeletion(::member, 17, valid = true, lastOnly = true)
                progress("uploadMedia gap: remove an album or one member before the final callback")
                sender.checkAwaitingMedia(::member, 21, removeAll = true)
                sender.checkAwaitingMedia(::member, 28, removeAll = false)
                progress("late uploadMedia callbacks ignored, retained rows and next album released once after A fails")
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
            val guarded = checkNotNull(nativeDownload(key, row))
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
                    LocalMultiAttachmentPicker provides { listOfNotNull(result.await()) }) {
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
        fun viewerOpen() = hasDescription(CLOSE_VIEWER)
        fun closeViewer() = tapDescription(CLOSE_VIEWER)
        var cancelPick = false
        runOnMainSync {
            checkNotNull(composeView(activity.window.decorView)).setContent {
                CompositionLocalProvider(androidx.compose.ui.platform.LocalContext provides fixtureContext, LocalMultiAttachmentPicker provides { kind -> if (cancelPick) emptyList() else listOf(uri(if (kind == MediaKind.Photo) image else file)) }) {
                    MaterialExpressiveTheme { Column(Modifier.fillMaxSize().systemBarsPadding()) {
                        CachedChatBody(key, Result.success(rows), store, business = business, confirmBeforeSend = true, onRefresh = {})
                    } }
                }
            }
        }
        await("attach button") { hasDescription("添加附件") }
        tapDescription("添加附件")
        await("picker actions") { has("照片和视频") }
        tap("照片和视频"); await("the picked image waits above the field") { hasDescription("发送附件") }
        val original = store.read(key)
        check(original.attachment?.kind == MediaKind.Photo && !viewerOpen()) { "A preview opened by itself" }
        val imageName = checkNotNull(original.attachment).name
        tapDescription("预览 $imageName"); await("selected image preview") { viewerOpen() && nodes().any { it.contentDescription?.toString() == "全屏本机图片" } }
        capture("preview"); check(sends == 0)
        closeViewer(); await("selected attachment") { hasDescription("发送附件") }
        tapDescription("添加附件"); tap("文件")
        await("replace decision") { has("替换已选的附件？") }
        tap("取消")
        check(store.read(key).sameContent(original))
        cancelPick = true
        tapDescription("添加附件"); tap("文件")
        await("confirm before selecting") { has("替换") }
        tap("替换")
        await("cancelled without replacing the photo") { hasDescription("发送附件") && !hasDescription("正在读取所选文件") }
        check(store.read(key).sameContent(original))
        tapDescription("移除 $imageName"); await("removed attachment") { store.read(key).attachment == null }
        cancelPick = true
        tapDescription("添加附件"); await("file option") { has("文件") }
        tap("文件"); await("picker cancel finished") { !hasDescription("正在读取所选文件") }; check(store.read(key).attachment == null && sends == 0)
        cancelPick = false
        tapDescription("添加附件"); await("file option 2") { has("文件") }
        tap("文件"); await("the file waits above the field") { hasDescription("预览 sample.txt") }
        check(!viewerOpen()) { "A preview opened by itself" }
        // Nothing here can show a text. An app that can gets it, and the composer stays as it is.
        val left = java.util.Collections.synchronizedList(ArrayList<Intent>())
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent) = Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null).also { left += Intent(intent) }
        }
        addMonitor(monitor)
        try {
            tapDescription("预览 sample.txt")
            await("the file goes to another app") { left.size == 1 }
        } finally { removeMonitor(monitor) }
        check(left.single().run { action == Intent.ACTION_VIEW && type == "text/plain" } && !viewerOpen() && hasDescription("发送附件")) { "$left" }
        tapDescription("发送附件"); await("file review") { has("发送这条消息？") }; capture("confirm")
        tap("取消"); await("confirmation canceled") { !has("发送这条消息？") }; check(sends == 0)
        tapDescription("发送附件"); await("confirm again") { has("发送这条消息？") }; tap("发送")
        await("media submission recorded") { sends == 1 && !has("发送这条消息？") && store.read(key).submission.isNotEmpty() }
        check(store.read(key).attachment?.name == "sample.txt")
        runOnMainSync {
            rows = listOf(CachedMessage(-31, "失败附件", 1, true, true,
                source = TLRPC.TL_message().apply { id = -31; dialog_id = key.dialogId; random_id = 567; params = hashMapOf("expressive_submission" to "failed-media") },
                media = CachedMedia(MediaKind.Document, "原附件", file = file), sendState = MessageObject.MESSAGE_SEND_STATE_SEND_ERROR))
        }
        await("failed media retry action") { has("重试") }
        tap("重试"); await("retry original media identity") { retries == listOf(-31) }; check(sends == 1)
        progress("mixed album: show both failures, retry only the chosen original message")
        fun photo(mid: Int, time: Int, failed: Boolean) = CachedMessage(mid, "", time, true, false,
            source = TLRPC.TL_message().apply {
                id = mid; dialog_id = key.dialogId; out = true; grouped_id = 1337; random_id = 567L + time
                message = if (failed) "" else "已发送的说明"
            }, media = CachedMedia(MediaKind.Photo, "原图", file = image, image = image),
            sendState = if (failed) MessageObject.MESSAGE_SEND_STATE_SEND_ERROR else MessageObject.MESSAGE_SEND_STATE_SENT)
        runOnMainSync { rows = listOf(photo(-34, 3, true), photo(-33, 2, true), photo(31, 1, false)) }
        await("per-member retry actions") { has("重试第 3 项") && has("重试第 2 项") && has("2 项失败") }
        check(!has("重试第 1 项") && !hasDescription("已读") && !hasDescription("已发送"))
        tap("重试第 3 项")
        await("only selected failed item") { retries == listOf(-31, -34) }
        check(sends == 1)
        progress("same transfer controls: start once, progress, cancel, network failure, retry, upload cancel review")
        var state by mutableStateOf(TransferState())
        var starts = 0; var cancels = 0
        var upload by mutableStateOf(false)
        var refused: String? = null
        val told = mutableListOf<String>()
        val transfer = MediaTransfer({ state }, { refused?.let { error(it) }; starts++; state = TransferState(true, .25f) }, { cancels++; state = TransferState() })
        runOnMainSync { checkNotNull(composeView(activity.window.decorView)).setContent {
            MaterialExpressiveTheme { Column(Modifier.fillMaxSize().systemBarsPadding()) { MediaTransferActions(transfer, upload, TransferBadge("1.2 MB"), {}) { told += it } } }
        } }
        await("download action") { hasDescription("下载 1.2 MB") && has("1.2 MB") }
        refused = "请先解锁"
        tapDescription("下载 1.2 MB"); await("a download that cannot start says why") { told.toList() == listOf("请先解锁") && hasDescription("下载失败，点按重试") }
        refused = null
        tapDescription("下载失败，点按重试"); await("download progress") { hasDescription("下载中 25% · 点按取消") && has("25%") }; check(starts == 1); capture("download")
        tapDescription("下载中 25% · 点按取消"); await("download stopped") { hasDescription("下载 1.2 MB") }; check(cancels == 1)
        tapDescription("下载 1.2 MB"); await("restart download") { has("25%") }
        runOnMainSync { state = TransferState(error = "离线失败，重试保留原媒体") }
        await("failure surfaced") { hasDescription("下载失败，点按重试") && has("重试") }
        tapDescription("下载失败，点按重试"); await("retry same media") { has("25%") }; check(starts == 3)
        runOnMainSync { upload = true; state = TransferState(true, .6f) }
        await("upload progress") { hasDescription("上传中 60% · 点按取消") }; capture("upload")
        tapDescription("上传中 60% · 点按取消"); await("upload cancel review") { has("停止发送？") }
        tap("取消"); await("keep upload") { !has("停止发送？") }; check(cancels == 1)
        tapDescription("上传中 60% · 点按取消"); await("upload cancel again") { has("停止发送？") }; tap("停止发送")
        await("upload canceled") { cancels == 2 && !has("停止发送？") }
        progress("unsent albums resume once after their predecessor fails")
        checkUnsentAlbumRecovery(key.account.slot)
        progress("native upload attempt: late thumbnail progress, remount and cancellation during a storage read")
        checkNativeUploadAttempt(activity, key, video)
        progress("same-path upload cancellation and superseded failure stay with their own tickets")
        checkUploadCallbacks(key.account.slot, file)
        progress("callback uploads ignore unrelated success and each report local open failure on the UI thread")
        val restoreKey = key.copy(dialogId = -904)
        val restoredAttachment = runBlocking { importAttachment(fixtureContext, restoreKey, uri(file), MediaKind.Document) }
        val restoreStore = ChatDraftStore(targetContext.getSharedPreferences("expressive-transfer-restore", Context.MODE_PRIVATE))
        val pending = LocalChatDraft("另起进程恢复附件 👋", submission = "uncertain-fixture-handoff", attachment = restoredAttachment)
        restoreStore.write(restoreKey, pending) // Pre-journal upgrade case.
        val mixed = restoreKey.copy(topicId = 15)
        val items = runBlocking { listOf(importAttachment(fixtureContext, mixed, uri(gif), MediaKind.Gif),
            importAttachment(fixtureContext, mixed, uri(image), MediaKind.Photo)) }
        runBlocking { restoreStore.beginSubmission(mixed, pending.copy(submission = "mixed", nextText = "新消息").withAttachments(items)) }
        val first = TLRPC.TL_message().apply {
            id = -43; random_id = 984; out = true; dialog_id = mixed.dialogId
            params = hashMapOf("expressive_submission" to "mixed", "expressive_album_index" to "0")
        }
        check(restoreStore.checkpoint(mixed, "mixed", listOf(first)))
        restoreStore.recordReceipt(mixed, "mixed", arrayOf(-43, 19, first, mixed.dialogId, 0L, 0, false))
        runBlocking { restoreStore.beginSubmission(restoreKey.copy(topicId = 16), pending.copy(submission = "not-started", nextText = "仍在")) }
        val seedPid = android.os.Process.myPid()
        check(targetContext.getSharedPreferences("expressive-transfer-restore", Context.MODE_PRIVATE)
            .edit().putInt("seedPid", seedPid).commit() && runBlocking { restoreStore.flushSuspend() })
        progress("seed in PID $seedPid saved legacy and partial attachments")
        progress("PASS: photo/video/file import and parameters, persisted media handoff, explicit transfer UI; no real upload/download/send")
    } catch (failure: Throwable) { capture("failure"); throw failure }
    finally {
        runOnMainSync { checkNotNull(composeView(activity.window.decorView)).setContent { Text("传输检查结束") } }
        prefs.edit().clear().commit(); inputDir.deleteRecursively(); attachmentDirectory(fixtureContext, key).deleteRecursively()
    }
}

/** Storage delivers fresh TL rows on the UI queue after a failed album releases its successor. */
private fun ReadOnlyDialogsCheck.checkUnsentAlbumRecovery(slot: Int) {
    check(!UserConfig.getInstance(slot).isClientActivated)
    val dialog = -9_000_000_000_000_905L
    fun stored(mid: Int, group: Long = 0, did: Long = dialog): TLRPC.Message = TLRPC.TL_message().apply {
        id = mid; random_id = 1000L - mid; dialog_id = did; out = true; message = "fixture"
        peer_id = TLRPC.TL_peerChannel().apply { channel_id = -did }
        send_state = MessageObject.MESSAGE_SEND_STATE_SENDING
        if (group != 0L) {
            grouped_id = group; flags = org.telegram.tgnet.TLObject.FLAG_17
            params = hashMapOf("groupId" to group.toString())
        }
    }
    val sender = object : SendMessagesHelper(slot) {
        val retried = mutableListOf<MessageObject>()
        var scans = 0
        var submissions = 0
        override fun sendMessage(params: SendMessageParams) { retried.add(params.retryMessageObject) }
        override fun performSendMessageRequestMulti(
            request: org.telegram.tgnet.TLObject, msgObjs: ArrayList<MessageObject>, originalPaths: ArrayList<String>,
            parentObjects: ArrayList<Any>, delayedMessage: DelayedMessage, scheduled: Boolean
        ) {
            check(msgObjs.map { it.id } == listOf(-103, -104))
            submissions++
        }
        fun restore(rows: ArrayList<TLRPC.Message>, scheduled: ArrayList<TLRPC.Message>? = null) =
            processUnsentMessages(rows, scheduled, arrayListOf(), arrayListOf(), arrayListOf())
        override fun checkUnsentMessages() {
            scans++
            if (scans == 1) restore(arrayListOf(stored(-103, 92), stored(-104, 92)))
        }
        fun failFirst() {
            fun album(group: Long, first: Int) = DelayedMessage(dialog).apply {
                initForGroup(group)
                for (mid in listOf(first, first - 1)) {
                    val row = stored(mid, group)
                    messages.add(row)
                    messageObjects.add(MessageObject(slot, row, false, false))
                }
            }
            val a = album(91, -101)
            for (member in a.messageObjects) check(retrySendMessage(member, true, 0))
            retried.clear()
            val b = album(92, -103)
            for (row in b.messages) putToSendingMessages(row, false, false)
            a.addDelayedRequest(TLRPC.TL_messages_sendMultiMedia(), b.messageObjects, b.originalPaths, b.parentObjects, b, false)
            a.markAsError()
        }
        fun finish(mid: Int) {
            removeFromSendingMessages(mid, false)
            processSentMessage(mid)
        }
        fun finishMixed() {
            removeFromUploadingMessages(-107, false)
            removeFromSendingMessages(-112, true)
            for (member in retried) processSentMessage(member.id)
            for (mid in listOf(-107, -112, -115)) processSentMessage(mid)
        }
        fun restoreMixed() {
            putToUploadingMessages(MessageObject(slot, stored(-107, 93), false, false))
            putToSendingMessages(stored(-112, 94), true, false)
            check(retrySendMessage(MessageObject(slot, stored(-115), false, false), true, 0))
            retried.clear()
            restore(arrayListOf(stored(-105, 93, dialog - 1), stored(-106, 93), stored(-107, 93),
                stored(-108), stored(-109, 94), stored(-110, 94), stored(-115)),
                arrayListOf(stored(-111, 94), stored(-112, 94), stored(-113, 93), stored(-114, 93)))
        }
    }
    try {
        runOnMainSync { sender.failFirst() }
        // processUnsentMessages posts its work even when called on the main thread.
        runOnMainSync {
            check(sender.scans == 1 && sender.submissions == 1 && sender.retried.isEmpty())
            sender.finish(-103)
            check(sender.scans == 1)
            sender.finish(-104)
            check(sender.scans == 2)
            sender.restoreMixed()
        }
        runOnMainSync {
            val retried = sender.retried
            check(retried.map { it.id } == listOf(-105, -108, -109, -110, -113, -114))
            check(retried.filter { it.scheduled }.map { it.id } == listOf(-113, -114))
            check(retried.filter { it.messageOwner.params?.get("final") == "1" }.map { it.id } == listOf(-105, -110, -114))
            sender.finishMixed()
            check(sender.scans == 3) // Skipped siblings -106 and -111 have no completion callbacks.
            sender.retried.clear()
            sender.restore(arrayListOf(stored(-116)), arrayListOf())
            sender.finish(-116) // The UI completed the message while the snapshot was on its way.
        }
        runOnMainSync { check(sender.scans == 4 && sender.retried.isEmpty()) }
    } finally {
        runOnMainSync { stopListening(sender, slot); sender.cleanup() }
    }
}

/** A child of a regular file cannot be opened, so both requests fail before any network IO. */
private fun ReadOnlyDialogsCheck.checkUploadCallbacks(slot: Int, file: File) {
    check(!UserConfig.getInstance(slot).isClientActivated && file.isFile)
    val path = File(file, "missing.jpg").absolutePath
    val samePath = String(path.toCharArray())
    check(path == samePath && path !== samePath)
    val loader = FileLoader.getInstance(slot)
    val results = mutableListOf<Pair<Int, Boolean>>()
    val done = java.util.concurrent.CountDownLatch(2)
    runOnMainSync {
        val main = Thread.currentThread()
        listOf(path, samePath).forEachIndexed { index, name ->
            loader.uploadFile(name) { result ->
                synchronized(results) { results.add(index to (result == null && Thread.currentThread() === main)) }
                done.countDown()
            }
        }
        // A previous attempt for this exact String object has already queued a notification.
        NotificationCenter.getInstance(slot).postNotificationName(NotificationCenter.fileUploaded,
            path, TLRPC.TL_inputFile(), null, null, null, 1L, FileLoader.UploadTicket(false))
    }
    check(done.await(8, java.util.concurrent.TimeUnit.SECONDS)) { "Missing same-path upload callback" }
    runOnMainSync {
        check(results.sortedBy { it.first } == listOf(0 to true, 1 to true)) {
            "A same-path callback consumed an unrelated result or ran more than once: $results"
        }
    }
}

/** The sender outlives a recycled Compose row. There is no native send request in this fixture. */
private fun ReadOnlyDialogsCheck.checkNativeUploadAttempt(activity: Activity, key: ChatKey, file: File) {
    val slot = key.account.slot
    val center = NotificationCenter.getInstance(slot)
    val path = file.absolutePath
    val source = TLRPC.TL_message().apply {
        id = -88; dialog_id = key.dialogId; out = true; random_id = 806L; attachPath = path
        peer_id = TLRPC.TL_peerChannel().apply { channel_id = -key.dialogId }
        message = "上传中的视频"; send_state = MessageObject.MESSAGE_SEND_STATE_SENDING
        params = hashMapOf("expressive_submission" to "isolated-upload")
    }
    val message = CachedMessage(source.id, source.message, 1, true, true, source = source,
        media = CachedMedia(MediaKind.Video, "视频", file = file), sendState = source.send_state)
    val sender = object : SendMessagesHelper(slot) {
        var cancelled = 0
        override fun cancelSendingMessage(row: MessageObject) { cancelled++ }
        var ticket = FileLoader.UploadTicket(false)
        // Record individual releases. The file queue decides when the last consumer leaves.
        val released = mutableListOf<FileLoader.UploadTicket>()
        override fun cancelUpload(location: String, upload: FileLoader.UploadTicket) { released.add(upload) }
        fun superseded(upload: FileLoader.UploadTicket) = onMessageUploadFailed(path, false, upload)
        fun start(location: String = path) {
            if (location == path) ticket = FileLoader.UploadTicket(false)
            putToUploadingMessages(MessageObject(slot, source, false, false), location, ticket)
        }
        fun waitingOn(location: String) = getDelayedMessages(location)?.size ?: 0
        fun waitForFile(location: String, upload: FileLoader.UploadTicket, converting: MessageObject? = null,
                        cancel: Boolean = false): () -> Unit {
            val album = DelayedMessage(key.dialogId).apply {
                initForGroup(83)
                sendRequest = TLRPC.TL_messages_sendMultiMedia()
                if (converting != null) messageObjects.add(converting)
                uploads[location] = upload
            }
            putToDelayedMessages(location, album)
            return { if (cancel) detachUpload(location, album) else album.markAsError() }
        }
        fun promote() = putToSendingMessages(source, false)
        fun clear() { removeFromUploadingMessages(source.id, false); removeFromSendingMessages(source.id, false) }
        fun current() = getUploadAttempt(source.id, key.dialogId, source.random_id)
    }
    fun mount() = show(activity) {
        NativeUploadActions(key, message, sender, TransferBadge(""), {})
        val download by rememberTransferState(slot, path) { TransferState() }
        if (download.running) Text("独立下载进度")
    }
    fun canCancel() = nodes().any { it.contentDescription?.endsWith("点按取消") == true }
    fun progress(done: Long, total: Long, encrypted: Boolean = false) =
        center.postNotificationName(NotificationCenter.fileUploadProgressChanged, path, done, total, encrypted, sender.ticket)
    try {
        runOnMainSync { sender.start() }
        mount()
        await("upload waiting on its own attempt") { hasDescription("等待上传进度 · 点按取消") }
        runOnMainSync {
            progress(0, 10)
            progress(8, 10, true)
            center.postNotificationName(NotificationCenter.fileLoadProgressChanged, path, 4L, 10L)
        }
        await("same-name download stays separate") { has("独立下载进度") && hasDescription("等待上传进度 · 点按取消") }
        runOnMainSync { progress(10, 10) }
        await("last bytes without upload completion") { hasDescription("等待上传确认 · 点按取消") }
        tapDescription("等待上传确认 · 点按取消")
        await("cancel pending at completion") { has("停止发送？") }
        runBlocking(Dispatchers.Main) {
            val original = checkNotNull(sender.current())
            check(sender.getUploadAttempt(source.id, key.dialogId, 807L) == null)
            check(sender.getUploadAttempt(source.id, key.dialogId - 1, source.random_id) == null)
            val stored = CompletableDeferred<CachedMessage>()
            val pending = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { cancelActiveUpload(key, message, sender, original) { stored.await() } }
            }
            center.postNotificationName(NotificationCenter.fileUploaded, path, TLRPC.TL_inputFile(), null, null, null, 10L, sender.ticket)
            sender.start("$path.thumb")
            progress(-1, -1)
            progress(3, 10)
            stored.complete(message)
            check(pending.await().isFailure && sender.cancelled == 0 && original.isUploaded && sender.current() === original)
            sender.promote()
            check(sender.current() === original)
        }
        await("uploaded file closes cancellation while the message waits") {
            hasDescription("等待确认") && !has("停止发送？") && !canCancel() && !hasDescription("已发送")
        }
        show(activity) { Text("滚出列表") }
        await("upload row disposed") { has("滚出列表") }
        mount()
        await("upload completion survives remount") { hasDescription("等待确认") && !canCancel() }
        runOnMainSync {
            val old = sender.ticket
            sender.clear()
            check(sender.current() == null)
            sender.start()
            sender.waitForFile(path, sender.ticket)
            center.postNotificationName(NotificationCenter.fileUploadProgressChanged, path, 8L, 10L, false, old)
            center.postNotificationName(NotificationCenter.fileUploadFailed, path, false, old)
            center.postNotificationName(NotificationCenter.fileUploaded, path, TLRPC.TL_inputFile(), null, null, null, 10L, old)
            val retry = checkNotNull(sender.current())
            check(!retry.isFailed && !retry.isUploaded && retry.progress == 0f && sender.waitingOn(path) == 1)
            center.postNotificationName(NotificationCenter.fileUploadFailed, path, false, sender.ticket)
            check(sender.waitingOn(path) == 0)
        }
        await("a file failure alone does not offer message retry") { !hasDescription("等待确认") && !canCancel() && !has("重试") }
        runBlocking(Dispatchers.Main) {
            sender.clear(); sender.start()
            val beforeRetry = checkNotNull(sender.current())
            check(runCatching { cancelActiveUpload(key, message, sender, beforeRetry) {
                sender.start(); message
            } }.isFailure && sender.cancelled == 0)
            cancelActiveUpload(key, message, sender, checkNotNull(sender.current())) { message }
            check(sender.cancelled == 1)
            sender.clear()
            // The first operation finished, but its terminal notification hasn't reached the UI.
            val previous = FileLoader.UploadTicket(false)
            val replacement = FileLoader.UploadTicket(false)
            sender.waitForFile(path, previous)
            val cancelReplacement = sender.waitForFile(path, replacement, cancel = true)
            cancelReplacement()
            check(sender.released == listOf(replacement) && sender.waitingOn(path) == 1) {
                "An old waiter blocked cancellation of the replacement upload"
            }
            sender.start()
            val cancelRetry = sender.waitForFile(path, sender.ticket, cancel = true)
            sender.superseded(previous)
            sender.superseded(previous)
            check(sender.waitingOn(path) == 1 && !checkNotNull(sender.current()).isFailed)
            cancelRetry()
            check(sender.waitingOn(path) == 0 && sender.released == listOf(replacement, sender.ticket))
            sender.clear()
            sender.released.clear()
            val first = FileLoader.UploadTicket(false)
            val last = FileLoader.UploadTicket(false)
            val other = FileLoader.UploadTicket(true)
            val failFirst = sender.waitForFile(path, first)
            val failLast = sender.waitForFile(path, last)
            val cancelEncrypted = sender.waitForFile(path, other, cancel = true)
            failFirst()
            check(sender.released == listOf(first) && sender.waitingOn(path) == 2)
            failLast(); failLast()
            check(sender.released == listOf(first, last) && sender.waitingOn(path) == 1)
            cancelEncrypted()
            check(sender.released == listOf(first, last, other) && sender.waitingOn(path) == 0)
            val encoder = FileLoader.UploadTicket(false)
            val converting = MessageObject(slot, source, false, false)
            sender.waitForFile(path, encoder, converting)
            sender.didReceivedNotification(NotificationCenter.filePreparingFailed, slot, converting, path)
            check(sender.released.last() === encoder && sender.waitingOn(path) == 0)
        }
    } finally {
        runOnMainSync { sender.clear(); stopListening(sender, slot) }
    }
}

internal fun ReadOnlyDialogsCheck.checkMediaTransferRestore() {
    val fixtureContext = transferFixtureContext(targetContext)
    val key = ChatKey(DialogAccount(0, 901, 902), -904)
    val prefs = targetContext.getSharedPreferences("expressive-transfer-restore", Context.MODE_PRIVATE)
    val seedPid = prefs.getInt("seedPid", 0)
    val pid = android.os.Process.myPid()
    check(seedPid > 0 && pid != seedPid) { "Transfer restoration needs a fresh process" }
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
    check(runCatching { runBlocking { store.restoreUnsubmitted(key, restored.submission) } }.isFailure)
    check(runCatching { runBlocking { store.nextDraft(key, restored.submission) } }.isFailure)
    check(ChatDraftStore(prefs).read(key) == restored && store.submittedCopies(key).isEmpty())
    check(runBlocking { store.nextDraft(key, restored.submission, confirmedDiscard = restored) }.attachment == null)
    check(store.submittedCopies(key).any { it.contains("sample.txt") })
    val mixed = key.copy(topicId = 15)
    check(store.dispatchEntries(mixed, "mixed").map { it.serverId } == listOf(19, 0))
    check(runCatching { runBlocking { store.restoreUnsubmitted(mixed, "mixed") } }.isFailure)
    val next = runBlocking { store.nextDraft(mixed, "mixed") }
    val photo = next.allAttachments.single()
    check(next.text == "新消息" && photo.kind == MediaKind.Photo && photo.name == "图片.png")
    validateAttachment(fixtureContext, mixed, photo)
    val unstarted = key.copy(topicId = 16)
    runBlocking { store.restoreUnsubmitted(unstarted, "not-started") }
    check(store.read(unstarted).text == restored.text + "\n仍在")
    check(store.read(unstarted).allAttachments == restored.allAttachments)
    attachmentDirectory(fixtureContext, mixed).deleteRecursively()
    prefs.edit().clear().commit(); attachmentDirectory(fixtureContext, key).deleteRecursively()
    sendStatus(0, Bundle().apply { putString("stream", "Transfers: restore in PID $pid after PID $seedPid verified attachment bytes, caption and submission lock; duplicate handoff rejected\n") })
}

private fun transferFixtureContext(context: Context) = object : android.content.ContextWrapper(context) {
    // Where the app may lend files to others, like the real one.
    override fun getFilesDir(): File = File(context.filesDir, "cache/expressive-transfer-fixtures").apply { mkdirs() }
}
