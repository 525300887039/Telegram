package org.telegram.ui.expressive

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.telegram.messenger.AndroidUtilities
import java.io.File

private val TILE = 72.dp

/** What goes out with the next message, above the field. A tap looks at it, the cross takes it away, the rest is under a long press. */
@Composable
internal fun AttachmentStrip(
    draft: LocalChatDraft, picker: AttachmentPickerController, review: PhotoReview, onDraft: (LocalChatDraft) -> Unit
) {
    picker.error?.let { ChatNote(it, failed = true, onClose = picker.closeError) }
    val all = draft.allAttachments
    val fixed = draft.submission.isNotEmpty()
    fun keep(kept: List<DraftAttachment>) {
        onDraft(draft.withAttachments(kept))
        releaseDraftAttachmentFiles(all - kept.toSet())
    }
    val voice = all.singleOrNull()?.takeIf { it.kind == MediaKind.Voice }
    if (voice != null) Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        LocalPlayback(File(voice.path), waveform = voice.waveform, isVoice = true, modifier = Modifier.weight(1f))
        if (!fixed) BarButton(ExpressiveIcons.Close, ExMedia.removeRecording) { keep(emptyList()) }
    } else if (all.isNotEmpty() || picker.selecting) Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 4.dp),
        Arrangement.spacedBy(8.dp), Alignment.CenterVertically
    ) {
        all.forEachIndexed { index, file ->
            key(file.path) {
                AttachmentTile(
                    file, review[file.path],
                    onOpen = { picker.openPreview(index) },
                    onRemove = if (fixed) null else ({ keep(all - file) }),
                    onForward = if (fixed || index == 0) null else ({
                        onDraft(draft.withAttachments(all.toMutableList().apply { add(index - 1, removeAt(index)) }))
                    }),
                    onRemoveAll = if (fixed || all.size == 1) null else ({ keep(emptyList()) })
                )
            }
        }
        if (picker.selecting) CircularProgressIndicator(
            Modifier.padding(horizontal = 12.dp).size(24.dp).semantics { contentDescription = ExMedia.readingSelectedFile }, strokeWidth = 2.5.dp
        )
    }
    val problem = review.blockingReason
    // The formats of the pictures are known within a moment.
    val note = if (problem != null) problem.takeIf { it != CHECKING_PHOTOS } else attachmentNote(all, review.qualities)
    if (note != null) Text(
        note, Modifier.padding(horizontal = 16.dp, vertical = 2.dp), style = MaterialTheme.typography.bodySmall,
        color = if (problem != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
    )
    picker.previewIndex?.takeIf { it in all.indices }?.let { index ->
        val pages = remember(draft, review) {
            all.mapIndexed { at, file ->
                CachedMessage(at + 1, if (at == 0) draft.text else "", 0, true, false, media = file.media(review[file.path] ?: PhotoQuality.Standard))
            }
        }
        LocalMediaViewer(pages, index + 1) { picker.closePreview() }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AttachmentTile(
    file: DraftAttachment, quality: PhotoQuality?, onOpen: () -> Unit, onRemove: (() -> Unit)?, onForward: (() -> Unit)?, onRemoveAll: (() -> Unit)?
) {
    var menuOpen by remember { mutableStateOf(false) }
    val pictured = file.kind in GALLERY_KINDS
    Box(
        Modifier.height(TILE).widthIn(min = TILE, max = if (pictured) TILE else 220.dp).clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .semantics { contentDescription = ExMedia.preview2(file.name) }
            .combinedClickable(onLongClick = { menuOpen = true }, onClick = onOpen)
    ) {
        if (pictured) TilePicture(file, quality, Modifier.fillMaxSize())
        else Row(Modifier.fillMaxHeight().padding(start = 12.dp, end = 30.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
            Icon(ExpressiveIcons.File, contentDescription = null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.primary)
            Column {
                Text(file.name, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium)
                Text(AndroidUtilities.formatFileSize(file.bytes), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (onRemove != null) Box(
            Modifier.align(Alignment.TopEnd).size(32.dp).semantics { contentDescription = ExMedia.remove(file.name) }.clickable(onClick = onRemove),
            Alignment.TopEnd
        ) {
            Icon(
                ExpressiveIcons.Close, contentDescription = null,
                Modifier.padding(4.dp).size(20.dp).background(Color.Black.copy(alpha = .55f), CircleShape).padding(4.dp), tint = Color.White
            )
        }
        val ways = listOfNotNull(onForward?.let { ExMedia.moveLeft to it }, onRemoveAll?.let { ExMedia.removeAll to it })
        PageMenu(menuOpen && ways.isNotEmpty(), { menuOpen = false }) {
            ways.forEach { (label, run) -> DropdownMenuItem(text = { Text(label) }, onClick = { menuOpen = false; run() }) }
        }
    }
}

/** The picture itself or the first one of a video, and what is unusual about it. */
@Composable
private fun TilePicture(file: DraftAttachment, quality: PhotoQuality?, modifier: Modifier) = Box(modifier, Alignment.Center) {
    // Twice as large as the tile, because a part of it is cut away.
    val size = with(LocalDensity.current) { TILE.roundToPx() * 2 }
    val picture by produceState(ExpressiveBitmapCache.getCached(file.path, size), file.path, size) {
        if (value == null) value = withContext(Dispatchers.IO) {
            // Some photos begin with the same bytes as a video, so it is their kind that counts.
            if (file.kind == MediaKind.Video) ExpressiveBitmapCache.getOrDecode(File(file.path), size, decoder = ::decodePanelPreview)
            else ExpressiveBitmapCache.getOrDecode(File(file.path), size)
        }
    }
    val shown = picture
    if (shown != null) Image(shown, contentDescription = null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    if (file.kind == MediaKind.Video) Icon(
        ExpressiveIcons.Play, contentDescription = null,
        Modifier.size(28.dp).background(Color.Black.copy(alpha = .45f), CircleShape).padding(5.dp), tint = Color.White
    ) else if (shown == null) Icon(ExpressiveIcons.Image, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    val label = when {
        file.kind == MediaKind.Gif -> "GIF"
        quality == PhotoQuality.Sharp -> ExMedia.hd
        quality == PhotoQuality.Original -> ExMedia.original
        else -> null
    }
    if (label != null) Text(
        label, Modifier.align(Alignment.BottomStart).padding(4.dp).background(Color.Black.copy(alpha = .55f), RoundedCornerShape(6.dp)).padding(horizontal = 5.dp),
        color = Color.White, style = MaterialTheme.typography.labelSmall
    )
}
