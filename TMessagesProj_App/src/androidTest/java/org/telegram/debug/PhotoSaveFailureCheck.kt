package org.telegram.debug

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.telegram.messenger.*
import org.telegram.tgnet.TLRPC
import org.telegram.ui.expressive.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

private enum class PhotoFault { FalseResult, Empty, Truncated, Thumbnail, NoSpace }

/** Real JPEGs, isolated transport. The encoder can fail on the second main image of each attempt. */
private class FailingPhotoSender(slot: Int) : SendMessagesHelper(slot) {
    var fault: PhotoFault? = null
    var thumbnails = 0
    var mainImages = 0
    val submitted = mutableListOf<SendMessageParams>()
    val generated = mutableListOf<File>()
    var afterPhoto: (() -> Unit)? = null
    var interruptHandoff = false
    var refuseFirst = false
    override fun sendPreparedMessages(prepared: MutableList<SendMessageParams>): Boolean {
        if (!refuseFirst) return super.sendPreparedMessages(prepared)
        val first = prepared.first()
        check(first.document != null && first.params["groupId"] == null && prepared.last().photo != null)
        check(!first.beforeEnqueue.run(listOf(TLRPC.TL_message())))
        return false
    }
    private var writing: List<File> = emptyList()

    override fun sendMessage(params: SendMessageParams) {
        submitted.add(params)
        if (interruptHandoff) error("模拟原生交接中断")
    }

    override fun generatePhotoSizesForUpload(path: String, highQuality: Boolean, created: ArrayList<File>): TLRPC.TL_photo? {
        writing = created
        return try {
            super.generatePhotoSizesForUpload(path, highQuality, created)?.also { afterPhoto?.invoke() }
        } finally {
            writing = emptyList()
        }
    }

    override fun compressUploadJpeg(bitmap: Bitmap, quality: Int, output: FileOutputStream): Boolean {
        // Snapshot each exclusive creation, including a file whose encoder will throw.
        generated.add(writing.last())
        if (quality == 55) thumbnails++ else mainImages++
        if (quality == 55 || mainImages != 2) return super.compressUploadJpeg(bitmap, quality, output)
        return when (fault) {
            PhotoFault.FalseResult -> {
                check(super.compressUploadJpeg(bitmap, quality, output))
                false // Even a complete file must not hide the encoder's failure.
            }
            PhotoFault.Empty -> true
            PhotoFault.Truncated -> {
                val buffer = ByteArrayOutputStream()
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, quality, buffer))
                val jpeg = buffer.toByteArray()
                output.write(jpeg, 0, jpeg.size - 2)
                true
            }
            PhotoFault.Thumbnail -> {
                val small = Bitmap.createScaledBitmap(bitmap, 90, 90, true)
                try { super.compressUploadJpeg(small, quality, output) } finally { small.recycle() }
            }
            PhotoFault.NoSpace -> {
                output.write(0xff)
                throw IOException("No space left on device")
            }
            null -> super.compressUploadJpeg(bitmap, quality, output)
        }
    }
}

/** Signed-out instrumentation host, using the same isolated sender technique as checkPicturesGoOut. */
internal fun ReadOnlyDialogsCheck.checkPhotoSaveFailures() {
    check((0 until UserConfig.MAX_ACCOUNT_COUNT).none { UserConfig.getInstance(it).isClientActivated })
    val app = ApplicationLoader.applicationContext
    val slot = UserConfig.selectedAccount
    val account = DialogAccount(slot, 0, UserConfig.getInstance(slot).loginTime)
    val friend = TLRPC.TL_user().apply { id = 9_400_051; access_hash = 1; first_name = "照片测试" }
    val key = ChatKey(account, friend.id)
    val metadata = PermissionMetadata().apply { userFull = TLRPC.TL_userFull().apply { id = friend.id } }
    val group = TLRPC.TL_channel().apply {
        id = 9_400_052; access_hash = 1; title = "慢速模式测试"; megagroup = true
        photo = TLRPC.TL_chatPhotoEmpty()
        default_banned_rights = TLRPC.TL_chatBannedRights()
    }
    val groupKey = ChatKey(account, -group.id)
    runOnMainSync {
        val controller = MessagesController.getInstance(slot)
        controller.putUser(friend, false)
        controller.putChat(group, false)
        controller.putChatFull(TLRPC.TL_channelFull().apply { id = group.id })
    }
    val prefs = app.getSharedPreferences("expressive-photo-save-check", Context.MODE_PRIVATE)
    val store = ChatDraftStore(prefs)
    val sources = mutableListOf<File>()
    val shareCopies = mutableListOf<File>()
    fun photo(width: Int, height: Int, target: ChatKey = key): DraftAttachment {
        val directory = attachmentDirectory(app, target).apply { mkdirs() }
        val file = File.createTempFile("album-", ".png", directory).also { sources.add(it) }
        picture(file, width, height)
        return DraftAttachment(file.absolutePath, file.name, "image/png", MediaKind.Photo, file.length())
    }
    @Suppress("UNCHECKED_CAST")
    val senders = SendMessagesHelper::class.java.getDeclaredField("Instance").apply { isAccessible = true }.get(null) as Array<SendMessagesHelper?>
    val original = SendMessagesHelper.getInstance(slot)
    val sender = FailingPhotoSender(slot)
    try {
        senders[slot] = sender
        val business = nativeChatBusiness(key, metadata)
        val draft = LocalChatDraft("相册说明").withAttachments(listOf(photo(320, 200), photo(360, 2000)))
        val mixed = LocalChatDraft("混合相册").withAttachments(listOf(photo(320, 200, groupKey), photo(120, 1400, groupKey)))
        val originals = sources.map { it.readBytes() }
        store.write(key, draft)
        check(runBlocking { store.flushSuspend() })
        fun checkReleased(start: Int, count: Int = 4, submitted: Int = 0) {
            val created = sender.generated.drop(start)
            check(created.distinct().size == count && created.size == count)
            check(created.all { it.name.startsWith("-2147483648_") && !it.exists() }) { "未移交的相册仍有缓存文件" }
            check(sender.submitted.size == submitted && ChatDraftStore(prefs).read(key) == draft)
            originals.forEachIndexed { i, bytes -> check(sources[i].readBytes().contentEquals(bytes)) }
        }
        fun submitFailure() = runCatching {
            runBlocking(Dispatchers.Main) { submitChatDraft(key, business.readDraft(), draft, store, business) }
        }.exceptionOrNull()
        for (fault in PhotoFault.values()) {
            val start = sender.generated.size
            sender.fault = fault
            sender.mainImages = 0
            sender.thumbnails = 0
            val error = submitFailure()
            val reason = if (fault == PhotoFault.NoSpace) "设备存储空间不足" else "无法保存图片"
            check(error is NotSubmitted && error.message.orEmpty().contains(reason)) { "$fault returned $error" }
            check(sender.thumbnails == 2 && sender.mainImages == 2)
            checkReleased(start)
        }
        sender.fault = null

        // The first standalone document fails its journal checkpoint before any photo can leave.
        val refusedStart = sender.generated.size
        sender.refuseFirst = true
        val refusedDraft = draft.withAttachments(listOf(photo(100, 1600)) + draft.allAttachments)
        val refused = try {
            runCatching {
                runBlocking(Dispatchers.Main) {
                    business.sendWithOptions!!.invoke(refusedDraft, "photo-full", business.readDraft(),
                        SendOptions(beforeEnqueue = { false }))
                }
            }.exceptionOrNull()
        } finally { sender.refuseFirst = false }
        check(refused is NotSubmitted && refused.message.orEmpty().contains("保存发送记录")) { "Checkpoint rejection: $refused" }
        check(File(refusedDraft.allAttachments.first().path).isFile)
        checkReleased(refusedStart)

        // Both photos exist when the destination becomes unavailable.
        val blockedStart = sender.generated.size
        sender.afterPhoto = {
            if (sender.generated.size == blockedStart + 4) runOnMainSync { checkNotNull(metadata.userFull).blocked = true }
        }
        val blocked = submitFailure()
        runOnMainSync { checkNotNull(metadata.userFull).blocked = false }
        check(blocked is NotSubmitted && blocked.message.orEmpty().contains("屏蔽"))
        checkReleased(blockedStart)

        val slowStart = sender.generated.size
        sender.afterPhoto = { runOnMainSync { group.slowmode_enabled = true } }
        val slow = runCatching {
            runBlocking(Dispatchers.Main) {
                val inGroup = nativeChatBusiness(groupKey)
                inGroup.send(mixed, "photo-slow", inGroup.readDraft())
            }
        }.exceptionOrNull()
        runOnMainSync { group.slowmode_enabled = false }
        check(slow is NotSubmitted && slow.message.orEmpty().contains("慢速模式"))
        checkReleased(slowStart, 2)

        // Cancel from the writer, before withContext(IO) can deliver the second result to Main.
        val cancelStart = sender.generated.size
        val cancelled = runCatching {
            runBlocking(Dispatchers.Main) {
                val job = checkNotNull(coroutineContext[Job])
                sender.afterPhoto = { if (sender.generated.size == cancelStart + 4) job.cancel() }
                business.send(draft, "photo-cancel", business.readDraft())
            }
        }.exceptionOrNull()
        sender.afterPhoto = null
        check(cancelled is CancellationException)
        checkReleased(cancelStart)

        // The share sheet can lose its target after validation, before its submit callback runs.
        val stagedPhotos = draft.allAttachments.map { StagedShareFile(it.path, it.name, it.mime, it.kind, it.bytes) }
        val source = ExpressivePendingShare(draft.text, stagedPhotos.map { Uri.fromFile(File(it.path)) }, "image/png")
        fun share(replace: Boolean): ShareSession = runBlocking(Dispatchers.Main) {
            var current = true
            lateinit var plan: PreparedShare
            val session = ShareSession(source, account).apply {
                preparing = false
                staged = stagedPhotos
                targets.add(ChatSelection(account, friend.id, "照片测试"))
            }
            check(!session.send(validate = {
                plan = prepareShareMessages(app, key, draft.text, stagedPhotos, metadata) { current }
                plan.media.forEach { shareCopies.add(File(it.path)) }
                if (replace) current = false
            }, submit = { plan.submit(it.shareKey) { current } }, current = { current }))
            session
        }
        val shareStart = sender.generated.size
        share(replace = true)
        checkReleased(shareStart)
        check(shareCopies.size == 2 && shareCopies.none { it in sources })
        await("取消分享后回收目标副本") { shareCopies.none { it.exists() } }

        // Only a new manual send may hand a fresh album to the isolated sender.
        val retryStart = sender.generated.size
        val permissions = ChatPermissions({ true }, initialReady = true) {}
        val leaving = nativeChatBusiness(key, metadata, permissions)
        sender.afterPhoto = { if (sender.generated.size == retryStart + 2) runOnMainSync { permissions.close() } }
        runBlocking(Dispatchers.Main) { leaving.send(draft, "photo-retry", leaving.readDraft()) }
        sender.afterPhoto = null
        check(!permissions.ready && permissions.readyForSubmission)
        val retry = sender.submitted.toList()
        check(retry.size == 2 && retry.first().caption == draft.text && retry.last().caption.isNullOrEmpty())
        check(retry.last().sendingHighQuality && retry.first().params["groupId"] != null &&
            retry.first().params["groupId"] == retry.last().params["groupId"])
        retry.forEachIndexed { index, params ->
            val sizes = params.photo.sizes
            check(sizes.size == 2 && sizes.first().bytes.isNotEmpty())
            val main = sizes.last()
            val file = FileLoader.getInstance(slot).getPathToAttach(main, true)
            check(file.length() == main.size.toLong() && main.size > 0)
            val bitmap = checkNotNull(BitmapFactory.decodeFile(file.absolutePath))
            try {
                check(bitmap.width == main.w && bitmap.height == main.h)
                check(maxOf(main.w, main.h) == if (index == 0) 320 else 2000)
            } finally { bitmap.recycle() }
        }
        // An exception after native entry is uncertain. Preserve the entire group, including unobserved members.
        sender.interruptHandoff = true
        val uncertain = share(replace = false)
        check(uncertain.results[key]?.status == ShareStatus.Uncertain && uncertain.remaining.isEmpty())
        check(sender.submitted.size == 3 && shareCopies.size == 4 && shareCopies.takeLast(2).all { it.isFile })
        val retained = sender.generated.drop(retryStart)
        check(retained.distinct().size == 8 && retained.all { it.isFile && it.length() > 0 })

        // A later preparation of the same sources cannot reclaim either earlier batch.
        val laterStart = sender.generated.size
        sender.mainImages = 0
        sender.fault = PhotoFault.NoSpace
        val later = runCatching {
            runBlocking { prepareOutgoingMedia(app, key, draft, "photo-later", null, null, SendOptions(), true) }
        }.exceptionOrNull()
        check(later is IllegalStateException && later.message.orEmpty().contains("设备存储空间不足"))
        checkReleased(laterStart, submitted = 3)
        check(retained.all { it.isFile && it.length() > 0 } && shareCopies.takeLast(2).all { it.isFile })
    } finally {
        senders[slot] = original
        runOnMainSync { stopListening(sender, slot) }
        sender.generated.forEach { it.delete() }
        shareCopies.forEach { it.delete() }
        sources.forEach { it.delete() }
        prefs.edit().clear().commit()
    }
}
