package org.telegram.ui.expressive

import org.telegram.messenger.*
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC

internal data class AutoDownloadPolicy(
    val enabled: Boolean,
    val onWifi: Boolean,
    val maxPhotoBytes: Long = 5L * 1024L * 1024L,
    val maxStickerBytes: Long = 2L * 1024L * 1024L,
    val maxGifBytes: Long = if (onWifi) 6L * 1024L * 1024L else 2L * 1024L * 1024L,
    val maxThumbBytes: Long = 512L * 1024L
)

internal fun isTtlSecretMedia(media: TLRPC.MessageMedia?): Boolean = (media?.ttl_seconds ?: 0) > 0

internal fun shouldAutoDownloadPhoto(
    sizeBytes: Long,
    isTtlSecret: Boolean,
    policy: AutoDownloadPolicy
): Boolean {
    if (!policy.enabled || isTtlSecret || sizeBytes < 0L) return false
    return sizeBytes <= policy.maxPhotoBytes
}

internal fun shouldAutoDownloadDocument(
    kind: String,
    sizeBytes: Long,
    isTtlSecret: Boolean,
    policy: AutoDownloadPolicy
): Boolean {
    if (!policy.enabled || isTtlSecret || sizeBytes < 0L) return false
    return when (kind) {
        "贴纸" -> sizeBytes <= policy.maxStickerBytes
        "GIF" -> sizeBytes <= policy.maxGifBytes
        else -> false
    }
}

internal fun shouldAutoDownloadThumb(
    sizeBytes: Long,
    isTtlSecret: Boolean,
    policy: AutoDownloadPolicy
): Boolean {
    if (!policy.enabled || isTtlSecret || sizeBytes < 0L) return false
    return sizeBytes <= policy.maxThumbBytes
}

internal object ChatAutoDownloadCoordinator {
    private val requestedKeys = HashSet<String>()
    private const val MAX_TRACKED_KEYS = 2500

    private fun markRequested(key: String): Boolean = synchronized(requestedKeys) {
        if (requestedKeys.size > MAX_TRACKED_KEYS) {
            requestedKeys.clear()
        }
        requestedKeys.add(key)
    }

    fun clear() {
        synchronized(requestedKeys) {
            requestedKeys.clear()
        }
    }

    private fun isWifiConnected(): Boolean =
        runCatching { ApplicationLoader.isConnectedOrConnectingToWiFi() }.getOrDefault(true)

    private fun currentPolicy(): AutoDownloadPolicy =
        AutoDownloadPolicy(enabled = readExpressiveAutoDownload(), onWifi = isWifiConnected())

    fun requestAvatarAutoDownload(account: Int, peer: TLObject?) {
        if (peer == null || !readExpressiveAutoDownload()) return
        if (!UserConfig.isValidAccount(account) || !UserConfig.getInstance(account).isClientActivated) return
        if (localAvatarFile(account, peer) != null) return
        val small = when (peer) {
            is TLRPC.User -> peer.photo?.photo_small
            is TLRPC.Chat -> peer.photo?.photo_small
            else -> null
        } ?: return
        val key = "avatar:$account:${small.volume_id}:${small.local_id}:${small.dc_id}"
        if (!markRequested(key)) return
        val location = ImageLocation.getForUserOrChat(account, peer, ImageLocation.TYPE_SMALL) ?: return
        val loader = FileLoader.getInstance(account)
        val fileName = FileLoader.getAttachFileName(small)
        if (fileName.isNullOrBlank() || !loader.isLoadingFile(fileName)) {
            loader.loadFile(location, peer, null, FileLoader.PRIORITY_NORMAL, 1)
        }
    }

    fun requestMessageMediaAutoDownload(account: Int, message: CachedMessage) {
        val source = message.source ?: return
        val mediaModel = message.media ?: return
        if (source.id <= 0 || !message.replyable) return
        if (!UserConfig.isValidAccount(account) || !UserConfig.getInstance(account).isClientActivated) return
        val tlMedia = source.media ?: return
        val policy = currentPolicy()
        if (!policy.enabled) return
        val isSecret = isTtlSecretMedia(tlMedia)
        if (isSecret) return
        val loader = FileLoader.getInstance(account)

        when (tlMedia) {
            is TLRPC.TL_messageMediaPhoto -> {
                if (mediaModel.image != null) return
                val photo = tlMedia.photo?.takeIf { it.id != 0L } ?: return
                val photoSize = FileLoader.getClosestPhotoSizeWithSize(photo.sizes, 1280, false, null, true) ?: return
                if (photoSize is TLRPC.TL_photoStrippedSize || photoSize is TLRPC.TL_photoPathSize) return
                if (!shouldAutoDownloadPhoto(photoSize.size.toLong(), isSecret, policy)) return
                val name = FileLoader.getAttachFileName(photoSize)
                if (name.isNullOrBlank() || !markRequested("photo:$account:${photo.id}:$name")) return
                if (!loader.isLoadingFile(name)) {
                    val loc = ImageLocation.getForPhoto(photoSize, photo) ?: return
                    loader.loadFile(loc, source, null, FileLoader.PRIORITY_NORMAL, 0)
                }
            }
            is TLRPC.TL_messageMediaDocument -> {
                val doc = tlMedia.document?.takeIf { it.id != 0L && it.dc_id > 0 } ?: return
                if (mediaModel.image == null && !doc.thumbs.isNullOrEmpty()) {
                    val thumb = FileLoader.getClosestPhotoSizeWithSize(doc.thumbs, 320, false, null, true)
                    if (thumb != null && thumb !is TLRPC.TL_photoStrippedSize && thumb !is TLRPC.TL_photoPathSize) {
                        if (shouldAutoDownloadThumb(thumb.size.toLong(), isSecret, policy)) {
                            val thumbName = FileLoader.getAttachFileName(thumb)
                            if (!thumbName.isNullOrBlank() && markRequested("thumb:$account:${doc.id}:$thumbName") && !loader.isLoadingFile(thumbName)) {
                                val thumbLoc = ImageLocation.getForDocument(thumb, doc)
                                if (thumbLoc != null) {
                                    loader.loadFile(thumbLoc, source, null, FileLoader.PRIORITY_NORMAL, 1)
                                }
                            }
                        }
                    }
                }
                if (mediaModel.file == null && shouldAutoDownloadDocument(mediaModel.kind, doc.size, isSecret, policy)) {
                    val docName = FileLoader.getAttachFileName(doc)
                    if (!docName.isNullOrBlank() && markRequested("doc:$account:${doc.id}:$docName") && !loader.isLoadingFile(docName)) {
                        loader.loadFile(doc, source, FileLoader.PRIORITY_NORMAL, 1)
                    }
                }
            }
        }
    }
}
