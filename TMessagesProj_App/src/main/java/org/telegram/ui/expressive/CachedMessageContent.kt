package org.telegram.ui.expressive

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.telegram.messenger.*
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import java.io.File
import java.net.URI
import java.util.Locale

internal sealed interface MessageEntityClick {
    data class Url(val url: String) : MessageEntityClick
    data class Username(val username: String) : MessageEntityClick
    data class Hashtag(val tag: String) : MessageEntityClick
    data class BotCommand(val command: String) : MessageEntityClick
}

@Immutable
internal data class MessageReactionChip(val emoji: String, val count: Int, val chosen: Boolean = false)
@Immutable
internal data class CachedMessage(val id: Int, val text: String, val date: Int, val mine: Boolean, val replyable: Boolean,
    val senderId: Long = 0, val sender: String = "", val source: TLRPC.Message? = null,
    val replyPreview: String = "", val forwarded: String = "", val edited: Boolean = false,
    val service: Boolean = false, val media: CachedMedia? = null, val olderGap: Boolean = false, val sendState: Int = 0,
    val reactions: List<MessageReactionChip> = emptyList(),
    val replyToMsgId: Int = 0,
    val antiDeleted: Boolean = false,
    val hasComments: Boolean = false,
    val commentsCount: Int = 0,
    val commentsChannelId: Long = 0L)
@Immutable
internal data class CachedMedia(val kind: String, val title: String, val detail: String = "", val file: File? = null, val image: File? = null,
    val imageStamp: Long = image?.lastModified() ?: 0, val waveform: ByteArray? = null)

internal fun extractReactions(message: TLRPC.Message): List<MessageReactionChip> =
    message.reactions?.results.orEmpty().mapNotNull { rc ->
        val emoji = (rc.reaction as? TLRPC.TL_reactionEmoji)?.emoticon?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        if (rc.count <= 0) null else MessageReactionChip(emoji, rc.count, rc.chosen)
    }

internal fun ignoredRestrictionReasonsForAccount(account: Int): Set<String> {
    if (account < 0 || ApplicationLoader.applicationContext == null) return emptySet()
    return runCatching {
        MessagesController.getInstance(account).ignoreRestrictionReasons?.toSet() ?: emptySet()
    }.getOrDefault(emptySet())
}

internal fun resolveEffectiveRestrictionReason(
    reasons: List<TLRPC.RestrictionReason>?,
    ignoredReasons: Set<String> = emptySet(),
    enforcePlayStoreAndroid: Boolean = false
): String? {
    if (reasons.isNullOrEmpty()) return null
    val ignored = if (ignoredReasons.isEmpty()) emptySet()
    else ignoredReasons.mapTo(HashSet()) { it.trim().lowercase(Locale.ROOT) }
    for (entry in reasons) {
        val reasonKey = entry.reason?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (reasonKey == "sensitive" || (reasonKey.isNotEmpty() && reasonKey in ignored)) continue
        val platform = entry.platform?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val applies = platform == "all" ||
            platform == "android-all" ||
            (platform == "android" && enforcePlayStoreAndroid)
        if (applies) {
            return entry.text?.trim()?.takeIf { it.isNotEmpty() } ?: "此消息受限"
        }
    }
    return null
}

internal fun cachedMessage(
    message: TLRPC.Message,
    id: Int,
    date: Int,
    mine: Boolean,
    ttl: Int,
    ignoredRestrictionReasons: Set<String> = emptySet()
): CachedMessage {
    val restrictionText = resolveEffectiveRestrictionReason(message.restriction_reason, ignoredRestrictionReasons)
    val hidden = when {
        ttl > 0 || message.ttl_period > 0 || (message.media?.ttl_seconds ?: 0) > 0 -> "限时消息，请在原会话查看"
        message.entities.any { it is TLRPC.TL_messageEntitySpoiler } || message.media?.spoiler == true -> "剧透消息，请在原会话查看"
        restrictionText != null -> restrictionText
        message is TLRPC.TL_messageEmpty -> "消息不可用"
        else -> null
    }
    val service = message is TLRPC.TL_messageService
    if (hidden != null) return CachedMessage(id, hidden, date, mine, false, service = service, sendState = message.send_state)
    val fallback = when (message.media) {
        is TLRPC.TL_messageMediaPhoto -> "图片"
        is TLRPC.TL_messageMediaDocument -> if (MessageObject.isVoiceDocument(message.media.document)) "语音" else FileLoader.getDocumentFileName(message.media.document).orEmpty().ifBlank { "文件" }
        is TLRPC.TL_messageMediaContact -> "联系人"
        is TLRPC.TL_messageMediaGeo, is TLRPC.TL_messageMediaGeoLive, is TLRPC.TL_messageMediaVenue -> "位置"
        else -> "媒体消息，请在原会话查看"
    }
    val replies = if (hidden == null && !service) message.replies else null
    val hasComments = replies != null && replies.comments && replies.channel_id != 0L
    return CachedMessage(id, hidden ?: message.message.orEmpty().ifBlank { if (service) "服务消息" else fallback }, date, mine,
        hidden == null && !service, DialogObject.getPeerDialogId(message.from_id), source = if (hidden == null) message else null,
        edited = hidden == null && message.edit_date > 0 && !message.edit_hide, service = service, sendState = message.send_state,
        reactions = if (hidden == null && !service) extractReactions(message) else emptyList(),
        replyToMsgId = if (hidden == null) (message.reply_to?.reply_to_msg_id ?: 0) else 0,
        hasComments = hasComments,
        commentsCount = if (hasComments) replies!!.replies else 0,
        commentsChannelId = if (hasComments) -replies!!.channel_id else 0L)
}

internal fun enrichCachedMessage(row: CachedMessage, account: Int): CachedMessage {
    val controller = MessagesController.getInstance(account)
    fun name(id: Long): String = DialogObject.getDialogTitle(if (id > 0) controller.getUser(id) else controller.getChat(-id))
        .ifBlank { if (id > 0) "用户 $id" else if (id < 0) "会话 ${-id}" else "未加载姓名" }
    val source = row.source
    val forwarded = source?.fwd_from?.let { header ->
        header.from_name?.takeIf { it.isNotBlank() } ?: name(DialogObject.getPeerDialogId(header.from_id))
    }.orEmpty()
    // Only pure service formatting branches: topic emoji / billing branches can start other subsystems.
    val text = if (row.service && source != null) runCatching {
        when (val action = source.action) {
            is TLRPC.TL_messageActionTopicCreate -> "创建话题：${action.title}"
            is TLRPC.TL_messageActionTopicEdit -> listOfNotNull(
                if (action.flags and 1 != 0) "话题改名为 ${action.title}" else null,
                if (action.flags and 2 != 0) "话题图标已更新" else null,
                if (action.flags and 4 != 0) if (action.closed) "话题已关闭" else "话题已重新打开" else null,
                if (action.flags and 8 != 0) if (action.hidden) "话题已隐藏" else "话题已显示" else null
            ).joinToString(" · ")
            is TLRPC.TL_messageActionChatCreate, is TLRPC.TL_messageActionChatAddUser,
            is TLRPC.TL_messageActionChatDeleteUser, is TLRPC.TL_messageActionChatEditTitle,
            is TLRPC.TL_messageActionChatEditPhoto, is TLRPC.TL_messageActionChatDeletePhoto,
            is TLRPC.TL_messageActionChatJoinedByLink, is TLRPC.TL_messageActionChatJoinedByRequest,
            is TLRPC.TL_messageActionChannelCreate, is TLRPC.TL_messageActionChatMigrateTo,
            is TLRPC.TL_messageActionChannelMigrateFrom, is TLRPC.TL_messageActionPinMessage,
            is TLRPC.TL_messageActionHistoryClear, is TLRPC.TL_messageActionSetMessagesTTL,
            is TLRPC.TL_messageActionPhoneCall, is TLRPC.TL_messageActionGroupCall,
            is TLRPC.TL_messageActionGroupCallScheduled, is TLRPC.TL_messageActionInviteToGroupCall,
            is TLRPC.TL_messageActionContactSignUp, is TLRPC.TL_messageActionScreenshotTaken,
            is TLRPC.TL_messageActionCustomAction -> MessageObject(account, source, false, false).messageText.toString()
            else -> "服务消息，请在原会话查看"
        }.ifBlank { "服务消息" }
    }.getOrDefault("服务消息无法呈现，请在原会话查看") else row.text
    return row.copy(text = text, sender = if (row.mine) "我" else name(row.senderId), forwarded = forwarded)
}

/** Resolve the selected account's path database explicitly: getPathToAttach uses selectedAccount internally. */
internal fun localAttachment(account: Int, attachment: TLObject, type: Int): File? {
    val (id, dc) = when (attachment) {
        is TLRPC.Document -> attachment.id to attachment.dc_id
        is TLRPC.PhotoSize -> attachment.location?.let { it.volume_id to (it.dc_id + (it.local_id shl 16)) } ?: return null
        else -> return null
    }
    val loader = FileLoader.getInstance(account)
    val mapped = loader.fileDatabase.getPath(id, dc, type, true)?.let(::File)
    val standard = File(FileLoader.getDirectory(type), FileLoader.getAttachFileName(attachment))
    val cache = loader.getPathToAttach(attachment, true)
    return listOfNotNull(mapped, standard, cache).firstOrNull { it.isFile && it.length() > 0 }
}

internal fun cachedMedia(message: TLRPC.Message, account: Int): CachedMedia? {
    val media = message.media ?: return null
    fun photo(sizes: List<TLRPC.PhotoSize>): File? = sizes.sortedByDescending { maxOf(it.w, it.h) }
        .asSequence().mapNotNull { localAttachment(account, it, FileLoader.MEDIA_DIR_IMAGE) }.firstOrNull()
    return when (media) {
        is TLRPC.TL_messageMediaPhoto -> {
            val image = photo(media.photo?.sizes.orEmpty())
            CachedMedia("图片", if (message.grouped_id != 0L) "相册图片" else "图片", file = image, image = image)
        }
        is TLRPC.TL_messageMediaDocument -> {
            val document = media.document ?: return CachedMedia("文件", "文件信息不可用")
            val voice = MessageObject.isVoiceDocument(document)
            val video = MessageObject.isVideoDocument(document)
            val audio = document.attributes.firstOrNull { it is TLRPC.TL_documentAttributeAudio } as? TLRPC.TL_documentAttributeAudio
            val duration = document.attributes.firstOrNull { it is TLRPC.TL_documentAttributeAudio || it is TLRPC.TL_documentAttributeVideo }?.duration?.toInt() ?: 0
            val kind = if (voice) "语音" else if (video) "视频" else if (audio != null) "音频" else "文件"
            val file = localAttachment(account, document, if (voice) FileLoader.MEDIA_DIR_AUDIO else if (video) FileLoader.MEDIA_DIR_VIDEO else FileLoader.MEDIA_DIR_DOCUMENT)
                ?: message.attachPath?.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isFile && it.length() > 0 }
            val title = FileLoader.getDocumentFileName(document).ifBlank { kind }
            val detail = listOfNotNull(if (duration > 0) String.format(Locale.ROOT, "%d:%02d", duration / 60, duration % 60) else null,
                AndroidUtilities.formatFileSize(document.size), document.mime_type).joinToString(" · ")
            CachedMedia(
                kind = kind,
                title = title,
                detail = detail,
                file = file,
                image = if (document.mime_type?.startsWith("image/") == true) file else photo(document.thumbs),
                waveform = audio?.waveform
            )
        }
        is TLRPC.TL_messageMediaContact -> CachedMedia("联系人", listOfNotNull(media.first_name, media.last_name).joinToString(" "), media.phone_number.orEmpty())
        is TLRPC.TL_messageMediaGeo, is TLRPC.TL_messageMediaGeoLive, is TLRPC.TL_messageMediaVenue ->
            CachedMedia("位置", media.title?.takeIf { it.isNotBlank() } ?: "位置", media.address?.takeIf { it.isNotBlank() } ?: media.geo?.let { "${it.lat}, ${it._long}" }.orEmpty())
        is TLRPC.TL_messageMediaWebPage -> media.webpage?.let { CachedMedia("网页", it.title?.takeIf { t -> t.isNotBlank() } ?: it.site_name.orEmpty(), it.description.orEmpty()) }
        else -> null
    }
}

/** Telegram entity offsets are UTF-16, just like Kotlin/Compose; malformed ranges remain plain text. */
internal fun cachedRichText(
    text: String,
    entities: List<TLRPC.MessageEntity>,
    accent: Color,
    onEntityClick: ((MessageEntityClick) -> Unit)? = null
): AnnotatedString = buildAnnotatedString {
    append(text)
    for (entity in entities) {
        val start = entity.offset
        val end = start.toLong() + entity.length.toLong()
        if (start < 0 || entity.length <= 0 || end > text.length || end <= start) continue
        val stop = end.toInt()
        if ((start > 0 && text[start].isLowSurrogate() && text[start - 1].isHighSurrogate()) ||
            (stop < text.length && text[stop].isLowSurrogate() && text[stop - 1].isHighSurrogate())) continue
        val style = when (entity) {
            is TLRPC.TL_messageEntityBold -> SpanStyle(fontWeight = FontWeight.Bold)
            is TLRPC.TL_messageEntityItalic -> SpanStyle(fontStyle = FontStyle.Italic)
            is TLRPC.TL_messageEntityUnderline -> SpanStyle(textDecoration = TextDecoration.Underline)
            is TLRPC.TL_messageEntityStrike -> SpanStyle(textDecoration = TextDecoration.LineThrough)
            is TLRPC.TL_messageEntityCode, is TLRPC.TL_messageEntityPre -> SpanStyle(fontFamily = FontFamily.Monospace, background = accent.copy(alpha = .10f))
            is TLRPC.TL_messageEntityBlockquote -> SpanStyle(fontStyle = FontStyle.Italic, background = accent.copy(alpha = .08f))
            is TLRPC.TL_messageEntityUrl, is TLRPC.TL_messageEntityTextUrl -> SpanStyle(color = accent, textDecoration = TextDecoration.Underline)
            is TLRPC.TL_messageEntityMention, is TLRPC.TL_messageEntityMentionName, is TLRPC.TL_messageEntityHashtag,
            is TLRPC.TL_messageEntityBotCommand, is TLRPC.TL_messageEntityEmail, is TLRPC.TL_messageEntityPhone -> SpanStyle(color = accent)
            else -> null
        }
        if (style != null) addStyle(style, start, stop)
        when (entity) {
            is TLRPC.TL_messageEntityUrl, is TLRPC.TL_messageEntityTextUrl -> {
                val url = if (entity is TLRPC.TL_messageEntityTextUrl) entity.url else text.substring(start, stop)
                val uri = runCatching { URI(url) }.getOrNull()
                if (uri?.scheme?.lowercase(Locale.ROOT) in listOf("http", "https") && !uri?.host.isNullOrBlank()) {
                    if (onEntityClick != null) {
                        addLink(LinkAnnotation.Clickable("url:$url") { onEntityClick(MessageEntityClick.Url(url)) }, start, stop)
                    } else {
                        addLink(LinkAnnotation.Url(url), start, stop)
                    }
                }
            }
            is TLRPC.TL_messageEntityMention -> if (onEntityClick != null) {
                val username = text.substring(start, stop).removePrefix("@").trim()
                if (username.isNotEmpty()) {
                    addLink(LinkAnnotation.Clickable("mention:$username") { onEntityClick(MessageEntityClick.Username(username)) }, start, stop)
                }
            }
            is TLRPC.TL_messageEntityHashtag -> if (onEntityClick != null) {
                val tag = text.substring(start, stop).trim()
                if (tag.isNotEmpty()) {
                    addLink(LinkAnnotation.Clickable("hashtag:$tag") { onEntityClick(MessageEntityClick.Hashtag(tag)) }, start, stop)
                }
            }
            is TLRPC.TL_messageEntityBotCommand -> if (onEntityClick != null) {
                val cmd = text.substring(start, stop).trim()
                if (cmd.isNotEmpty()) {
                    addLink(LinkAnnotation.Clickable("command:$cmd") { onEntityClick(MessageEntityClick.BotCommand(cmd)) }, start, stop)
                }
            }
        }
    }
}

@Composable internal fun CachedMessageContent(
    message: CachedMessage,
    onOpenMedia: (() -> Unit)? = null,
    audioEnabled: Boolean = true,
    onClickReply: ((Int) -> Unit)? = null,
    onEntityClick: ((MessageEntityClick) -> Unit)? = null
) {
    if (message.forwarded.isNotBlank()) {
        Text("转发自 ${message.forwarded}", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
    }
    if (message.replyPreview.isNotBlank()) {
        Surface(
            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.78f),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth().then(
                if (message.replyToMsgId > 0 && onClickReply != null) {
                    Modifier.clickable(onClickLabel = "跳转到原消息") { onClickReply(message.replyToMsgId) }
                } else Modifier
            )
        ) {
            Row(Modifier.padding(horizontal = 10.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.width(3.dp).height(24.dp).clip(RoundedCornerShape(2.dp)).background(MaterialTheme.colorScheme.primary))
                Spacer(Modifier.width(8.dp))
                Text("回复：${message.replyPreview}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSecondaryContainer, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
    message.media?.let { CachedMediaContent(it, onOpenMedia, audioEnabled) }
    val accent = MaterialTheme.colorScheme.primary
    val text = remember(message.text, message.source, accent, onEntityClick) {
        cachedRichText(message.text, if (message.service) emptyList() else message.source?.entities.orEmpty(), accent, onEntityClick)
    }
    if (message.media == null || !message.source?.message.isNullOrBlank()) Text(text, style = MaterialTheme.typography.bodyLarge)
}

internal fun decodeCachedImage(file: File, maxSize: Int = 1024): android.graphics.Bitmap? {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, options)
    if (options.outWidth <= 0 || options.outHeight <= 0) return null
    options.inSampleSize = 1
    while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > maxSize) options.inSampleSize *= 2
    options.inJustDecodeBounds = false
    val bitmap = BitmapFactory.decodeFile(file.absolutePath, options) ?: return null
    val orientation = AndroidUtilities.getImageOrientation(file.absolutePath)
    if (orientation.first == 0 && orientation.second == 0) return bitmap
    val matrix = android.graphics.Matrix().apply {
        if (orientation.second != 0) postScale(if (orientation.second == 1) -1f else 1f, if (orientation.second == 2) -1f else 1f)
        if (orientation.first != 0) postRotate(orientation.first.toFloat())
    }
    return android.graphics.Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        .also { if (it !== bitmap) bitmap.recycle() }
}

@Composable internal fun CachedMediaContent(media: CachedMedia, onOpen: (() -> Unit)? = null, audioEnabled: Boolean = true) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.65f),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val icon = when (media.kind) {
                    "图片" -> ExpressiveIcons.Image
                    "视频" -> ExpressiveIcons.Video
                    else -> ExpressiveIcons.File
                }
                Surface(shape = RoundedCornerShape(10.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
                    Box(Modifier.size(30.dp), contentAlignment = Alignment.Center) {
                        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.size(16.dp))
                    }
                }
                Column(Modifier.weight(1f)) {
                    Text(media.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (media.detail.isNotBlank()) {
                        Text(media.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            if (media.image != null) {
                var attempt by remember(media.image) { mutableIntStateOf(0) }
                val fileLen = media.image.length()
                val cached = remember(media.image, media.imageStamp, fileLen, attempt) {
                    if (attempt == 0) ExpressiveBitmapCache.get(media.image, 1024) else null
                }
                val result by produceState<Result<androidx.compose.ui.graphics.ImageBitmap?>?>(
                    if (cached != null) Result.success(cached) else null,
                    media.image, media.imageStamp, fileLen, attempt
                ) {
                    if (attempt == 0) {
                        val hit = ExpressiveBitmapCache.get(media.image, 1024)
                        if (hit != null) {
                            value = Result.success(hit)
                            return@produceState
                        }
                    }
                    value = null
                    value = runCatching { ExpressiveBitmapCache.getOrDecode(media.image, 1024, bypassCache = attempt > 0) }
                }
                val bitmap = result?.getOrNull()
                if (bitmap != null) {
                    Image(
                        bitmap,
                        contentDescription = media.title,
                        modifier = Modifier.fillMaxWidth().heightIn(max = 220.dp).clip(RoundedCornerShape(12.dp)),
                        contentScale = ContentScale.Fit
                    )
                } else if (result == null) {
                    Text("正在读取图片…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    TextButton(onClick = { attempt++ }) { Text("图片缓存不可用，点击重试") }
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                if (media.kind in listOf("图片", "文件", "语音", "音频", "视频")) {
                    Text(
                        if (media.file == null) "未下载到本机" else "本机文件",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (onOpen != null && media.kind in listOf("图片", "文件", "视频", "语音", "音频")) {
                    TextButton(onClick = onOpen, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) { Text("打开本机媒体") }
                }
            }
            if (audioEnabled && (media.kind == "语音" || media.kind == "音频")) {
                media.file?.let { LocalPlayback(it, waveform = media.waveform, isVoice = media.kind == "语音") }
            }
        }
    }
}
