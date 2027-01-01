package org.telegram.ui.expressive

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.telegram.messenger.FileLoader
import org.telegram.messenger.ImageLocation
import org.telegram.tgnet.TLRPC

/** Pages about a person, a chat or an app: their picture is a face or a logo, and stands small beside the text. */
private val SMALL_PICTURE_TYPES = setOf(
    "app", "profile", "article", "telegram_bot", "telegram_user", "telegram_channel", "telegram_channel_direct", "telegram_megagroup",
    "telegram_voicechat", "telegram_videochat", "telegram_livestream", "telegram_channel_boost", "telegram_group_boost", "telegram_aicomposetone"
)

/** How large a small picture is loaded. */
private const val SMALL_PICTURE_SIDE = 320

private fun hasSmallPicture(media: TLRPC.MessageMedia, page: TLRPC.WebPage): Boolean = when {
    media.force_large_media -> false
    media.force_small_media -> true
    else -> page.document == null && page.type in SMALL_PICTURE_TYPES
}

/** The copy of the page's picture that a chat shows, if the page has one. */
internal fun linkPictureSize(media: TLRPC.MessageMedia, page: TLRPC.WebPage): TLRPC.PhotoSize? {
    val photo = page.photo?.sizes
    return if (photo != null && !hasSmallPicture(media, page)) selectDownloadPhotoSize(photo)
    else selectDownloadPhotoSize(photo ?: page.document?.thumbs, SMALL_PICTURE_SIDE)
}

internal fun linkPictureLocation(page: TLRPC.WebPage, size: TLRPC.PhotoSize): ImageLocation? =
    page.photo?.let { ImageLocation.getForPhoto(size, it) } ?: page.document?.let { ImageLocation.getForDocument(size, it) }

/** Null while the page is still being looked up, and when nothing is known of it. */
internal fun linkPreview(media: TLRPC.MessageMedia, page: TLRPC.WebPage, account: Int): CachedMedia? {
    if (page is TLRPC.TL_webPageEmpty || page is TLRPC.TL_webPagePending || page is TLRPC.TL_webPageUrlPending || page is TLRPC.TL_webPageNotModified) return null
    val site = page.site_name.orEmpty().trim()
    val title = page.title?.trim().orEmpty().ifEmpty { page.author?.trim().orEmpty() }.ifEmpty { site }
    val detail = page.description.orEmpty().trim()
    val size = linkPictureSize(media, page)
    if (title.isEmpty() && detail.isEmpty() && size == null) return null
    return CachedMedia(
        kind = MediaKind.WebPage,
        title = title,
        detail = detail,
        image = size?.let { localAttachment(account, it, FileLoader.MEDIA_DIR_IMAGE) },
        preview = inlinePreview(page.photo?.sizes ?: page.document?.thumbs),
        width = size?.w ?: 0,
        height = size?.h ?: 0,
        durationSeconds = page.duration,
        site = site.takeIf { it != title }.orEmpty(),
        link = LinkPicture(
            small = hasSmallPicture(media, page),
            video = size != null && (!page.embed_url.isNullOrBlank() || page.document?.let { inspectDocumentMedia(it).isVideo } == true)
        ).takeIf { size != null }
    )
}

/** How the picture of a link preview is shown: beside the text or below it, and whether it stands for a video. */
internal data class LinkPicture(val small: Boolean, val video: Boolean)

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun LinkPreviewCard(media: CachedMedia, onOpen: (() -> Unit)?, onLongPress: (() -> Unit)?, modifier: Modifier = Modifier) {
    val accent = MaterialTheme.colorScheme.primary
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = LocalContentColor.current.copy(alpha = 0.07f),
        contentColor = LocalContentColor.current,
        modifier = modifier
    ) {
        Column(
            Modifier
                .then(if (onOpen == null) Modifier else Modifier.combinedClickable(onClickLabel = ExChat.openWebpage, onLongClick = onLongPress, onClick = onOpen))
                .drawBehind { drawRect(accent, size = Size(3.dp.toPx(), size.height)) }
                .padding(start = 11.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    if (media.site.isNotEmpty()) Text(media.site, style = MaterialTheme.typography.labelMedium, color = accent, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (media.title.isNotEmpty()) Text(media.title, style = MaterialTheme.typography.titleSmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    if (media.detail.isNotEmpty()) Text(media.detail, style = MaterialTheme.typography.bodySmall, color = LocalContentColor.current.copy(alpha = 0.85f), maxLines = 5, overflow = TextOverflow.Ellipsis)
                }
                if (media.link?.small == true) SmallLinkPicture(media)
            }
            if (media.link?.small == false) MessagePicture(media, onOpen = null, onLongPress = null, tallest = 240.dp, video = media.link.video, description = LINK_PICTURE)
        }
    }
}

private val LINK_PICTURE: String get() = ExChat.linkPreviewImage

@Composable
private fun SmallLinkPicture(media: CachedMedia) {
    val preview = rememberInlinePreview(media.preview)
    val picture = rememberPicture(media.image, media.imageStamp, 256).bitmap ?: preview
    Surface(Modifier.size(56.dp).clip(RoundedCornerShape(10.dp)), color = MaterialTheme.colorScheme.surfaceContainerHighest) {
        if (picture != null) Image(picture, contentDescription = LINK_PICTURE, contentScale = ContentScale.Crop)
    }
}
