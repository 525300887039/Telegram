package org.telegram.debug

import android.graphics.Bitmap
import android.os.Looper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.telegram.messenger.*
import org.telegram.tgnet.TLRPC
import org.telegram.ui.expressive.sendProtectedCopies
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

private enum class CopyFault { Encoder, Thumbnail, NoSpace, Decode, Cancelled }

/** Keep the actual JPEG writer and the media queue, but never contact the transport or replace an account singleton. */
private class ForwardPhotoSender(slot: Int) : SendMessagesHelper(slot) {
    var fault: CopyFault? = null
    var mainImages = 0
    var thumbnails = 0
    val generated = mutableListOf<TLRPC.PhotoSize>()
    val sent = mutableListOf<SendMessageParams>()

    override fun sendMessage(params: SendMessageParams) { sent.add(params) }

    override fun generatePhotoSizesForUpload(path: String, highQuality: Boolean, created: ArrayList<File>): TLRPC.TL_photo? {
        check(!highQuality && Looper.myLooper() != Looper.getMainLooper() && SendMessagesHelper.isPreparingMedia())
        if (mainImages == 1 && fault == CopyFault.Decode) return null
        return super.generatePhotoSizesForUpload(path, highQuality, created)?.also { generated.addAll(it.sizes) }
    }

    override fun compressUploadJpeg(bitmap: Bitmap, quality: Int, output: FileOutputStream): Boolean {
        if (quality == 55) thumbnails++ else mainImages++
        if (quality != 55 && mainImages == 2) when (fault) {
            CopyFault.Encoder -> return false
            CopyFault.Thumbnail -> {
                val small = Bitmap.createScaledBitmap(bitmap, 90, 90, true)
                try { return super.compressUploadJpeg(small, quality, output) } finally { small.recycle() }
            }
            CopyFault.NoSpace -> throw IOException("No space left on device")
            CopyFault.Cancelled -> throw CancellationException("cancel copy")
            else -> Unit
        }
        return super.compressUploadJpeg(bitmap, quality, output)
    }
}

internal fun ReadOnlyDialogsCheck.checkForwardPhoto() {
    check((0 until UserConfig.MAX_ACCOUNT_COUNT).none { UserConfig.getInstance(it).isClientActivated })
    val slot = UserConfig.selectedAccount
    val sender = ForwardPhotoSender(slot)
    val files = mutableListOf<File>()
    fun cached(size: TLRPC.PhotoSize) = FileLoader.getInstance(slot).getPathToAttach(size, true)
    try {
        val sources = listOf(320, 640).mapIndexed { index, width ->
            val file = File.createTempFile("forward-copy-", ".png", ApplicationLoader.applicationContext.cacheDir)
            files.add(file)
            picture(file, width, 200)
            TLRPC.TL_message().apply {
                id = index + 1
                message = "说明$id"
                attachPath = file.absolutePath
                media = TLRPC.TL_messageMediaPhoto().apply { photo = TLRPC.TL_photo(); spoiler = true }
                entities.add(TLRPC.TL_messageEntityBold().apply { offset = 0; length = 2 })
            }
        }
        val originals = files.map { it.readBytes() }
        val target = -9_411_051L
        val top = runBlocking(Dispatchers.Main) {
            MessageObject(slot, TLRPC.TL_messageService().apply {
                id = 11
                peer_id = TLRPC.TL_peerChannel().apply { channel_id = -target }
                action = TLRPC.TL_messageActionTopicCreate().apply { title = "测试" }
            }, false, false).apply { isTopicMainMessage = true }
        }
        fun forward(fault: CopyFault?, blocked: Boolean = false) = runBlocking(Dispatchers.Main.immediate) {
            sender.fault = fault
            sender.mainImages = 0
            sender.thumbnails = 0
            sendProtectedCopies(slot, sender, sources, target, "留言", false) {
                check(SendMessagesHelper.isPreparingMedia())
                check(!blocked) { "权限已变更" }
                top
            }
        }
        fun originalsIntact() = files.forEachIndexed { index, file -> check(file.readBytes().contentEquals(originals[index])) }
        for (fault in CopyFault.values()) {
            val failure = runCatching { forward(fault) }.exceptionOrNull()
            when (fault) {
                CopyFault.Encoder, CopyFault.Thumbnail -> check(failure?.message.orEmpty().contains("无法保存图片"))
                CopyFault.NoSpace -> check(failure?.message.orEmpty().contains("设备存储空间不足"))
                CopyFault.Decode -> check(failure?.message.orEmpty().contains("无法解码图片"))
                CopyFault.Cancelled -> check(failure is CancellationException)
            }
            val count = if (fault == CopyFault.Decode) 1 else 2
            check(sender.mainImages == count && sender.thumbnails == count)
            check(sender.sent.isEmpty() && sender.generated.none { cached(it).exists() })
            originalsIntact()
        }
        check(runCatching { forward(null, blocked = true) }.exceptionOrNull()?.message == "权限已变更")
        check(sender.sent.isEmpty() && sender.generated.none { cached(it).exists() })
        originalsIntact()

        // Only a fresh, explicit retry may hand off the comment and both photos.
        forward(null)
        check(sender.sent.size == 3 && sender.sent.first().message == "留言")
        check(sender.sent.all { it.peer == target && !it.notify && !it.shouldClearDraft() && it.replyToTopMsg === top && it.replyToMsg === top })
        sender.sent.drop(1).forEachIndexed { index, params ->
            check(params.document == null && params.caption == sources[index].message && params.hasMediaSpoilers)
            check(params.entities.single() is TLRPC.TL_messageEntityBold)
            val sizes = params.photo.sizes
            check(sizes.size == 2 && sizes.first().bytes.isNotEmpty())
            val main = sizes.last()
            check(main.w == if (index == 0) 320 else 640)
            check(main.size > 0 && cached(main).length() == main.size.toLong())
        }
        originalsIntact()
    } finally {
        runOnMainSync { stopListening(sender, slot) }
        sender.generated.forEach { cached(it).delete() }
        files.forEach { it.delete() }
    }
}
