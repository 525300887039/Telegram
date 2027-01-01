package org.telegram.ui.expressive

import org.telegram.messenger.*
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import java.io.File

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

private fun isOnMainThread(): Boolean = runCatching {
    android.os.Looper.getMainLooper() != null && android.os.Looper.myLooper() === android.os.Looper.getMainLooper()
}.getOrDefault(false)

/**
 * The files that were asked for, so that none is loaded twice, nor over and over while that fails. One that is gone again, as after the
 * cache was cleared, is asked for once more.
 */
internal class AutoDownloadRequests(
    private val isMainThread: () -> Boolean = ::isOnMainThread
) {
    /** Each with its file once that is here. */
    private val requested = HashMap<String, File?>()
    private val failures = HashMap<String, Int>()

    /**
     * Whether [name] is to be loaded now.
     * When [alreadyMissing] is true, the caller has already verified on IO that the file is absent on disk,
     * so no synchronous [File.exists] check is needed. On the main thread, [File.exists] is never invoked.
     */
    @Synchronized fun add(name: String, alreadyMissing: Boolean = false): Boolean {
        if (requested.size > MAX_TRACKED) clear()
        if (name in requested) {
            val existing = requested[name]
            if (existing == null) return false
            if (!alreadyMissing && (isMainThread() || existing.exists())) return false
        }
        requested[name] = null
        return true
    }

    @Synchronized fun loaded(name: String, file: File?) {
        if (name !in requested) return
        if (file?.exists() != true) return failed(name, canceled = false)
        requested[name] = file
        failures.remove(name)
    }

    @Synchronized fun failed(name: String, canceled: Boolean) {
        if (name !in requested) return
        val previous = failures[name] ?: 0
        if (!shouldReleaseFailedAutoDownload(previous, canceled)) return
        failures[name] = previous + 1
        requested.remove(name)
    }

    @Synchronized fun clear() {
        requested.clear()
        failures.clear()
    }

    private companion object { const val MAX_TRACKED = 2500 }
}

internal object ChatAutoDownloadCoordinator {
    private val requests = AutoDownloadRequests()
    private val observedAccounts = HashSet<Int>()

    /** Whether the file [name] of [account] is to be loaded now. */
    private fun ask(account: Int, name: String?, alreadyMissing: Boolean = false): Boolean {
        if (name.isNullOrBlank()) return false
        observe(account)
        return requests.add("$account:$name", alreadyMissing = alreadyMissing)
    }

    private fun observe(account: Int) {
        synchronized(observedAccounts) { if (!observedAccounts.add(account)) return }
        AndroidUtilities.runOnUIThread {
            val observer = NotificationCenter.NotificationCenterDelegate { id, _, args ->
                val name = "$account:${args.firstOrNull() as? String ?: return@NotificationCenterDelegate}"
                if (id == NotificationCenter.fileLoaded) requests.loaded(name, args.getOrNull(1) as? File)
                else requests.failed(name, canceled = (args.getOrNull(1) as? Int) == 1)
            }
            val center = NotificationCenter.getInstance(account)
            center.addObserver(observer, NotificationCenter.fileLoadFailed)
            center.addObserver(observer, NotificationCenter.fileLoaded)
        }
    }

    fun clear() = requests.clear()

    private fun isWifiConnected(): Boolean =
        runCatching { ApplicationLoader.isConnectedOrConnectingToWiFi() }.getOrDefault(true)

    /** Nothing is loaded by itself on a kind of network that this is turned off for in the settings. */
    internal fun currentPolicy(account: Int): AutoDownloadPolicy =
        AutoDownloadPolicy(enabled = DownloadController.getInstance(account).autodownloadMask != 0, onWifi = isWifiConnected())

    fun requestAvatarAutoDownload(account: Int, peer: TLObject?, skipLocalCheck: Boolean = false) {
        if (peer == null) return
        if (!UserConfig.isValidAccount(account) || !UserConfig.getInstance(account).isClientActivated) return
        if (!skipLocalCheck && localAvatarFile(account, peer) != null) return
        val small = when (peer) {
            is TLRPC.User -> peer.photo?.photo_small
            is TLRPC.Chat -> peer.photo?.photo_small
            else -> null
        } ?: return
        val fileName = FileLoader.getAttachFileName(small)
        if (!ask(account, fileName, alreadyMissing = skipLocalCheck)) return
        val location = ImageLocation.getForUserOrChat(account, peer, ImageLocation.TYPE_SMALL) ?: return
        val loader = FileLoader.getInstance(account)
        if (!loader.isLoadingFile(fileName)) loader.loadFile(location, peer, null, FileLoader.PRIORITY_NORMAL, 1)
    }

    /** Loads the small copy that a list shows of a photo, a file or a link. */
    fun requestThumb(account: Int, message: CachedMessage) {
        val source = message.source ?: return
        val media = source.media ?: return
        if (message.media?.image != null || !hasRemoteMedia(source) || isTtlSecretMedia(media)) return
        if (!UserConfig.isValidAccount(account) || !UserConfig.getInstance(account).isClientActivated) return
        val policy = currentPolicy(account)
        if (!policy.enabled) return
        val size = thumbSize(media) ?: return
        val location = when (media) {
            is TLRPC.TL_messageMediaPhoto -> ImageLocation.getForPhoto(size, media.photo)
            is TLRPC.TL_messageMediaDocument -> ImageLocation.getForDocument(size, media.document)
            else -> media.webpage?.let { linkPictureLocation(it, size) }
        } ?: return
        if (!shouldAutoDownloadThumb(size.size.toLong(), false, policy)) return
        val name = FileLoader.getAttachFileName(size)
        if (!ask(account, name)) return
        val loader = FileLoader.getInstance(account)
        if (!loader.isLoadingFile(name)) loader.loadFile(location, resolveFileRefParent(account, source), null, FileLoader.PRIORITY_NORMAL, 1)
    }

    fun requestMessageMediaAutoDownload(account: Int, message: CachedMessage) {
        val source = message.source ?: return
        val mediaModel = message.media ?: return
        if (!hasRemoteMedia(source) || !message.replyable) return
        if (!UserConfig.isValidAccount(account) || !UserConfig.getInstance(account).isClientActivated) return
        val tlMedia = source.media ?: return
        val policy = currentPolicy(account)
        if (!policy.enabled) return
        val isSecret = isTtlSecretMedia(tlMedia)
        if (isSecret) return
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
                if (!ask(account, name)) return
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
                if (!ask(account, name)) return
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
                            if (ask(account, thumbName) && !loader.isLoadingFile(thumbName)) {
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
                    if (ask(account, docName) && !loader.isLoadingFile(docName)) {
                        // Voice/video/documents go to persistent dirs (cacheType 0); small stickers/GIFs stay in cache.
                        val cacheType = if (mediaModel.kind == MediaKind.Sticker || mediaModel.kind == MediaKind.Gif) 1 else 0
                        loader.loadFile(doc, parent, FileLoader.PRIORITY_NORMAL, cacheType)
                    }
                }
            }
        }
    }
}
