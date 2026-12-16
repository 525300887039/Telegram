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
    kind: MediaKind,
    sizeBytes: Long,
    isTtlSecret: Boolean,
    policy: AutoDownloadPolicy
): Boolean {
    if (!policy.enabled || isTtlSecret || sizeBytes < 0L) return false
    return when (kind) {
        MediaKind.Sticker -> sizeBytes <= policy.maxStickerBytes
        MediaKind.Gif -> sizeBytes <= policy.maxGifBytes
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

/** The longest side of the small copies that stand for a file. */
private const val THUMB_SIDE = 320

/** P0-2: recoverable failures (e.g. FILE_REFERENCE_EXPIRED) may retry this many times before the key stays locked. */
internal const val AUTO_DOWNLOAD_MAX_RETRIES = 2

/** Returns true when a failed request key should be released for another attempt. */
internal fun shouldReleaseFailedAutoDownload(previousFailures: Int, canceled: Boolean): Boolean =
    !canceled && previousFailures < AUTO_DOWNLOAD_MAX_RETRIES

/** The small copy of a photo, a file or the picture of a link. */
internal fun thumbSize(media: TLRPC.MessageMedia?): TLRPC.PhotoSize? = when (media) {
    is TLRPC.TL_messageMediaPhoto -> selectDownloadPhotoSize(media.photo?.sizes, THUMB_SIDE)
    is TLRPC.TL_messageMediaDocument -> selectDownloadPhotoSize(media.document?.thumbs, THUMB_SIDE)
    is TLRPC.TL_messageMediaWebPage -> media.webpage?.let { selectDownloadPhotoSize(it.photo?.sizes ?: it.document?.thumbs, THUMB_SIDE) }
    else -> null
}

internal object ChatAutoDownloadCoordinator {
    private val requestedKeys = HashSet<String>()
    private val keyByFile = HashMap<String, String>()
    private val failures = HashMap<String, Int>()
    private val observedAccounts = HashSet<Int>()
    private const val MAX_TRACKED_KEYS = 2500

    private fun markRequested(key: String, fileName: String? = null): Boolean = synchronized(requestedKeys) {
        if (requestedKeys.size > MAX_TRACKED_KEYS) {
            requestedKeys.clear()
            keyByFile.clear()
            failures.clear()
        }
        val added = requestedKeys.add(key)
        if (added && !fileName.isNullOrBlank()) keyByFile[fileName] = key
        added
    }

    private fun ensureFailureObserver(account: Int) {
        synchronized(requestedKeys) { if (!observedAccounts.add(account)) return }
        AndroidUtilities.runOnUIThread {
            val observer = NotificationCenter.NotificationCenterDelegate { id, _, args ->
                val fileName = args.firstOrNull() as? String ?: return@NotificationCenterDelegate
                synchronized(requestedKeys) {
                    val key = keyByFile[fileName] ?: return@synchronized
                    if (id == NotificationCenter.fileLoaded) {
                        keyByFile.remove(fileName); failures.remove(key)
                    } else {
                        val canceled = (args.getOrNull(1) as? Int) == 1
                        val previous = failures[key] ?: 0
                        if (shouldReleaseFailedAutoDownload(previous, canceled)) {
                            failures[key] = previous + 1
                            requestedKeys.remove(key)
                            keyByFile.remove(fileName)
                        }
                    }
                }
            }
            val center = NotificationCenter.getInstance(account)
            center.addObserver(observer, NotificationCenter.fileLoadFailed)
            center.addObserver(observer, NotificationCenter.fileLoaded)
        }
    }

    fun clear() {
        synchronized(requestedKeys) {
            requestedKeys.clear()
            keyByFile.clear()
            failures.clear()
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
        ensureFailureObserver(account)
        val key = "avatar:$account:${small.volume_id}:${small.local_id}:${small.dc_id}"
        val fileName = FileLoader.getAttachFileName(small)
        if (!markRequested(key, fileName)) return
        val location = ImageLocation.getForUserOrChat(account, peer, ImageLocation.TYPE_SMALL) ?: return
        val loader = FileLoader.getInstance(account)
        if (fileName.isNullOrBlank() || !loader.isLoadingFile(fileName)) {
            loader.loadFile(location, peer, null, FileLoader.PRIORITY_NORMAL, 1)
        }
    }

    /** Loads the small copy that a list shows of a photo, a file or a link. */
    fun requestThumb(account: Int, message: CachedMessage) {
        val source = message.source ?: return
        val media = source.media ?: return
        if (message.media?.image != null || !hasRemoteMedia(source) || isTtlSecretMedia(media)) return
        if (!UserConfig.isValidAccount(account) || !UserConfig.getInstance(account).isClientActivated) return
        val policy = currentPolicy()
        if (!policy.enabled) return
        val size = thumbSize(media) ?: return
        val location = when (media) {
            is TLRPC.TL_messageMediaPhoto -> ImageLocation.getForPhoto(size, media.photo)
            is TLRPC.TL_messageMediaDocument -> ImageLocation.getForDocument(size, media.document)
            else -> media.webpage?.let { linkPictureLocation(it, size) }
        } ?: return
        if (!shouldAutoDownloadThumb(size.size.toLong(), false, policy)) return
        ensureFailureObserver(account)
        val name = FileLoader.getAttachFileName(size)
        if (name.isNullOrBlank() || !markRequested("thumb:$account:$name", name)) return
        val loader = FileLoader.getInstance(account)
        if (!loader.isLoadingFile(name)) loader.loadFile(location, resolveFileRefParent(account, source), null, FileLoader.PRIORITY_NORMAL, 1)
    }

    fun requestMessageMediaAutoDownload(account: Int, message: CachedMessage) {
        val source = message.source ?: return
        val mediaModel = message.media ?: return
        if (!hasRemoteMedia(source) || !message.replyable) return
        if (!UserConfig.isValidAccount(account) || !UserConfig.getInstance(account).isClientActivated) return
        val tlMedia = source.media ?: return
        val policy = currentPolicy()
        if (!policy.enabled) return
        val isSecret = isTtlSecretMedia(tlMedia)
        if (isSecret) return
        ensureFailureObserver(account)
        val loader = FileLoader.getInstance(account)
        val parent = resolveFileRefParent(account, source)
        // P1-4: honour the native per-network (Wi-Fi / mobile / roaming) presets from "Data and storage".
        val nativeMode = runCatching { DownloadController.getInstance(account).canDownloadMedia(source) }.getOrDefault(0)

        when (tlMedia) {
            is TLRPC.TL_messageMediaPhoto -> {
                if (mediaModel.file != null) return
                val photo = tlMedia.photo?.takeIf { it.id != 0L || isSecretDialog(source.dialog_id) } ?: return
                if (nativeMode == 0) return
                val photoSize = selectDownloadPhotoSize(photo.sizes) ?: return
                if (!shouldAutoDownloadPhoto(photoSize.size.toLong(), isSecret, policy)) return
                val name = FileLoader.getAttachFileName(photoSize)
                if (name.isNullOrBlank() || !markRequested("photo:$account:${photo.id}:$name", name)) return
                if (!loader.isLoadingFile(name)) {
                    val loc = ImageLocation.getForPhoto(photoSize, photo) ?: return
                    loader.loadFile(loc, parent, null, FileLoader.PRIORITY_NORMAL, 0)
                }
            }
            is TLRPC.TL_messageMediaWebPage -> {
                val page = tlMedia.webpage ?: return
                if (mediaModel.image != null || (page.photo != null && nativeMode == 0)) return
                val size = linkPictureSize(tlMedia, page) ?: return
                if (!shouldAutoDownloadPhoto(size.size.toLong(), isSecret, policy)) return
                val name = FileLoader.getAttachFileName(size)
                if (name.isNullOrBlank() || !markRequested("link:$account:$name", name)) return
                if (!loader.isLoadingFile(name)) {
                    val loc = linkPictureLocation(page, size) ?: return
                    loader.loadFile(loc, parent, null, FileLoader.PRIORITY_NORMAL, 0)
                }
            }
            is TLRPC.TL_messageMediaDocument -> {
                val doc = tlMedia.document?.takeIf { it.id != 0L && it.dc_id > 0 } ?: return
                if (mediaModel.image == null && !doc.thumbs.isNullOrEmpty()) {
                    val thumb = FileLoader.getClosestPhotoSizeWithSize(doc.thumbs, THUMB_SIDE, false, null, true)
                    if (thumb != null && thumb !is TLRPC.TL_photoStrippedSize && thumb !is TLRPC.TL_photoPathSize) {
                        if (shouldAutoDownloadThumb(thumb.size.toLong(), isSecret, policy)) {
                            val thumbName = FileLoader.getAttachFileName(thumb)
                            if (!thumbName.isNullOrBlank() && markRequested("thumb:$account:${doc.id}:$thumbName", thumbName) && !loader.isLoadingFile(thumbName)) {
                                val thumbLoc = ImageLocation.getForDocument(thumb, doc)
                                if (thumbLoc != null) {
                                    loader.loadFile(thumbLoc, parent, null, FileLoader.PRIORITY_NORMAL, 1)
                                }
                            }
                        }
                    }
                }
                val allowed = nativeMode == 1 && (shouldAutoDownloadDocument(mediaModel.kind, doc.size, isSecret, policy) ||
                    mediaModel.kind == MediaKind.Voice || mediaModel.kind == MediaKind.Video || mediaModel.kind == MediaKind.Audio || mediaModel.kind == MediaKind.Document)
                if (mediaModel.file == null && allowed) {
                    val docName = FileLoader.getAttachFileName(doc)
                    if (!docName.isNullOrBlank() && markRequested("doc:$account:${doc.id}:$docName", docName) && !loader.isLoadingFile(docName)) {
                        // Voice/video/documents go to persistent dirs (cacheType 0); small stickers/GIFs stay in cache.
                        val cacheType = if (mediaModel.kind == MediaKind.Sticker || mediaModel.kind == MediaKind.Gif) 1 else 0
                        loader.loadFile(doc, parent, FileLoader.PRIORITY_NORMAL, cacheType)
                    }
                }
            }
        }
    }
}
