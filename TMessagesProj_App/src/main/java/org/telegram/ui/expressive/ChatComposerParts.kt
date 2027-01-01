package org.telegram.ui.expressive

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.telegram.messenger.NotificationCenter

// Parts of NativeChatActions. They are functions of their own because a composable of that size runs into the limit of
// 256 registers: D8 then mixes up its last parameters, and ART refuses the whole class when the first chat opens.
// A call that takes many parameters, such as the colors of a text field, costs the most.

internal fun SendOptions.summary(): String = buildList {
    if (!notify) add("静音发送")
    if (!linkPreview) add("无网页预览")
    if (scheduleDate > 0) add("定时 · ${formatScheduleLabel(scheduleDate)}")
}.joinToString(" · ")

/** A draft with more than plain text in it is not taken over by itself, since the rest of it would be lost. */
@Composable
internal fun CloudDraftBanner(enabled: Boolean, onTake: () -> Unit, onDismiss: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.72f),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp)
    ) {
        Row(Modifier.fillMaxWidth().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "云端有一份带格式的草稿，放进输入框会去掉格式",
                Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer
            )
            TextButton(enabled = enabled, onClick = onTake) { Text("放进输入框") }
            BarButton(ExpressiveIcons.Close, "关闭提示", onClick = onDismiss)
        }
    }
}

/** Always enabled: a field that is switched off loses the focus, and the keyboard goes away after each message. */
@Composable
internal fun ComposerField(
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    visualTransformation: VisualTransformation,
    interactions: MutableInteractionSource,
    modifier: Modifier,
    placeholder: String,
    tooLong: Boolean
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        visualTransformation = visualTransformation,
        interactionSource = interactions,
        modifier = modifier,
        placeholder = { Text(placeholder) },
        maxLines = 4,
        shape = RoundedCornerShape(24.dp),
        isError = tooLong,
        colors = OutlinedTextFieldDefaults.colors(
            focusedContainerColor = MaterialTheme.colorScheme.surface,
            unfocusedContainerColor = MaterialTheme.colorScheme.surface,
            unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
        )
    )
}

@Composable
private fun confirmedFailures(key: ChatKey, token: String, review: SubmissionReview): List<SubmissionFailure> {
    if (review.attempted == 0 || key.account.userId == 0L || !key.account.isCurrent()) return emptyList()
    val revision = rememberNotificationRevision(key.account.slot, *HANDOFF_EVENTS, NotificationCenter.sendingMessagesChanged) { id, args ->
        id == NotificationCenter.sendingMessagesChanged || classifyChatEvent(id, args, key.dialogId) == ChatEventKind.Reload
    }
    var failed by remember(key, token, review, revision) { mutableStateOf(emptyList<SubmissionFailure>()) }
    LaunchedEffect(key, token, review, revision) {
        failed = submissionFailures(key, token, review.entries)
    }
    return failed
}

/** A review never sends, retries or ends a submission by itself. [onSendAgain] is there where nothing can go wrong with it. */
@Composable
internal fun UnconfirmedSendCard(
    key: ChatKey, draft: LocalChatDraft, store: ChatDraftStore, allowCopy: Boolean,
    onArrived: (confirmedDiscard: LocalChatDraft?) -> Unit, onPutBack: () -> Unit, onSendAgain: (() -> Unit)?
) {
    val review = remember(key, draft.submission, store, ChatDraftStore.dispatchRevision) { store.recovery(key, draft.submission) }
    val failed = confirmedFailures(key, draft.submission, review)
    val uncertainFiles = review.needsDiscardConfirmation(draft)
    var confirming by remember(key, draft, review, allowCopy) { mutableStateOf(false) }
    if (confirming) AskDialog(
        "移除这 ${draft.allAttachments.size} 个附件？", "移除附件",
        onAction = { confirming = false; onArrived(draft) }, onDismiss = { confirming = false }, dangerous = true
    ) {
        Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
            Text("不能确定它们都已经发出。没有发出的，移除后可能找不回来" + if (allowCopy) "，只会留下文字和文件名。" else "。")
            draft.allAttachments.forEachIndexed { index, file -> Text("${index + 1}. ${file.name}") }
        }
    }
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp)
    ) {
        Column(Modifier.padding(start = 12.dp, end = 12.dp, top = 6.dp)) {
            Text("这条可能没有发出", style = MaterialTheme.typography.labelLarge)
            review.hint(failed)?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            if (draft.text.isNotBlank()) {
                Text(draft.text, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            }
            val padding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
            @OptIn(ExperimentalLayoutApi::class)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { if (uncertainFiles) confirming = true else onArrived(null) }, contentPadding = padding) { Text("已经发出") }
                if (review.canRestore) {
                    TextButton(onClick = onPutBack, contentPadding = padding) { Text("放回输入框") }
                    if (onSendAgain != null) TextButton(onClick = onSendAgain, contentPadding = padding) { Text("再发一次") }
                }
            }
        }
    }
}

/**
 * Held down, it records for as long and then sends. Slid up, the recording goes on without the finger; slid left, nothing is left of it.
 * A tap, or the click of a screen reader, records hands-free. Where one cannot record, a tap says why.
 */
@Composable
internal fun VoiceRecordButton(key: ChatKey, controller: VoiceRecorderController) {
    val enabled = controller.wanted
    val density = LocalDensity.current
    val lockPx = with(density) { 72.dp.toPx() }
    val cancelPx = with(density) { 96.dp.toPx() }
    Surface(
        shape = CircleShape,
        color = if (controller.recording || controller.holdActive) {
            MaterialTheme.colorScheme.tertiaryContainer
        } else Color.Transparent,
        modifier = Modifier
            .size(44.dp)
            .semantics {
                contentDescription = "录制语音"
                role = Role.Button
                onClick(label = "录制语音") { controller.requestAndStartRecording(); true }
            }
            .then(
                if (!enabled) Modifier.pointerInput(key) { detectTapGestures { controller.requestAndStartRecording() } }
                else Modifier.pointerInput(key, enabled) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val downMs = android.os.SystemClock.uptimeMillis()
                        if (!controller.free) return@awaitEachGesture
                        controller.beginHold()
                        var decided = RecordGesture.None
                        var ended = false
                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                val dx = change.position.x - down.position.x
                                val dy = change.position.y - down.position.y
                                if (decided == RecordGesture.None) {
                                    decided = classifyRecordGesture(dx, dy, lockPx, cancelPx)
                                    when (decided) {
                                        RecordGesture.Lock -> controller.lockHold()
                                        RecordGesture.Cancel -> controller.cancelHold()
                                        RecordGesture.None -> Unit
                                    }
                                }
                                if (!change.pressed) break
                                change.consume()
                            }
                            ended = true
                        } finally {
                            // Turning the device takes the button away from the finger. The recording goes on without it.
                            if (!ended) { controller.lockHold(); controller.finishHold(0L) }
                        }
                        if (decided == RecordGesture.None) {
                            controller.finishHold(android.os.SystemClock.uptimeMillis() - downMs)
                        }
                    }
                }
            )
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                ExpressiveIcons.Mic,
                contentDescription = null,
                tint = when {
                    controller.recording || controller.holdActive -> MaterialTheme.colorScheme.tertiary
                    enabled -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.size(22.dp)
            )
        }
    }
}

/** The draft in the cloud, if it says something that the composer does not. */
internal fun ChatBusiness.draftElsewhere(draft: LocalChatDraft): NativeDraft? =
    runCatching { readDraft() }.getOrNull()?.takeIf { !it.empty && (it.text !in draft.composerText || it.text.isEmpty() && !it.simple) }

/** What was written in this chat and may not have arrived: a draft from another device, and messages that nobody confirmed. */
@Composable
internal fun UnsentDialog(
    key: ChatKey, draft: LocalChatDraft, store: ChatDraftStore, business: ChatBusiness, onDraft: (LocalChatDraft) -> Unit, onDismiss: () -> Unit
) {
    var cloud by remember { mutableStateOf(business.draftElsewhere(draft)) }
    var copies by remember { mutableStateOf(runCatching { store.submittedCopies(key) }.getOrDefault(emptyList())) }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("没有发出的内容") },
        text = {
            Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()), Arrangement.spacedBy(6.dp)) {
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                cloud?.let { written ->
                    Text("云端草稿", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    SelectionContainer { Text(written.text.ifEmpty { "没有文字" }) }
                    if (!written.simple) Text("放进输入框会去掉格式", style = MaterialTheme.typography.bodySmall)
                    Row {
                        TextButton(enabled = draft.submission.isEmpty(), onClick = {
                            runCatching {
                                business.checkDraft(written)
                                mergeNativeDraft(draft, written, allowPlainTextFallback = !written.simple)
                            }.onSuccess { onDraft(it); onDismiss() }.onFailure { error = failureText(it, "没有放进输入框") }
                        }) { Text("放进输入框") }
                        business.clearNativeDraft?.let { clear ->
                            TextButton(onClick = {
                                runCatching { business.checkDraft(written); clear() }
                                    .onSuccess { cloud = null; if (copies.isEmpty()) onDismiss() }.onFailure { error = failureText(it, "没有删除") }
                            }) { Text("删除", color = MaterialTheme.colorScheme.error) }
                        }
                    }
                }
                if (copies.isNotEmpty()) {
                    Text("没有确认发出的消息，保留 7 天", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    copies.forEachIndexed { index, copy ->
                        if (index > 0) HorizontalDivider()
                        SelectionContainer { Text(copy) }
                    }
                }
            }
        },
        dismissButton = if (copies.isEmpty()) null else ({
            TextButton(onClick = {
                store.clearSubmittedCopies(key)
                copies = emptyList()
                if (cloud == null) onDismiss()
            }) { Text("全部删除", color = MaterialTheme.colorScheme.error) }
        }),
        confirmButton = { TextButton(onClick = onDismiss) { Text(Ex.close) } }
    )
}

@Composable
internal fun ConfirmSendDialog(
    destination: String,
    key: ChatKey,
    draft: LocalChatDraft,
    review: PhotoReview,
    restriction: String?,
    options: SendOptions,
    busy: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    val attachments = draft.allAttachments
    val (title, action) = if (key.isCommentThread) "发布这条评论？" to "发布" else "发送这条消息？" to Ex.send
    AskDialog(
        title, if (options.scheduleDate > 0) "定时发送" else action, onAction = onConfirm, onDismiss = { if (!busy) onDismiss() },
        enabled = !busy && restriction == null && review.blockingReason == null
    ) {
        Column(Modifier.heightIn(max = 300.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(destination, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (options != SendOptions()) {
                Text(options.summary(), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
            }
            if (attachments.size == 1) {
                CachedMediaContent(attachments.first().media(review[attachments.first().path] ?: PhotoQuality.Standard), audioEnabled = false)
            } else if (attachments.size > 1) {
                Text("共 ${attachments.size} 个媒体附件：${attachments.joinToString("、") { it.name }}", style = MaterialTheme.typography.bodySmall)
            }
            if (restriction != null) Text(restriction, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            else attachmentNote(attachments, review)?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            if (draft.text.isNotEmpty()) Text(draft.text)
            if (draft.replyId != 0) Text("作为回复发送", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        }
    }
}

internal fun replyBannerFallbackText(replyId: Int): String = "回复消息 #$replyId · 点此定位"

@Composable
internal fun InlineEditBanner(
    message: CachedMessage,
    busy: Boolean,
    onJump: () -> Unit,
    onCancel: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = 10.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier
                    .width(3.dp)
                    .height(30.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(MaterialTheme.colorScheme.primary)
            )
            Spacer(Modifier.width(8.dp))
            Column(
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(role = Role.Button, onClick = onJump)
                    .padding(vertical = 1.dp)
            ) {
                Text(
                    "编辑消息",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1
                )
                Text(
                    message.preview,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            IconButton(onClick = onCancel, enabled = !busy, modifier = Modifier.size(32.dp)) {
                Icon(ExpressiveIcons.Close, contentDescription = "取消编辑", modifier = Modifier.size(16.dp))
            }
        }
    }
}

@Composable
internal fun InlineEditDiscardDialog(onDiscard: () -> Unit, onDismiss: () -> Unit) {
    AskDialog(
        "放弃修改？",
        "放弃",
        onAction = onDiscard,
        onDismiss = onDismiss,
        dangerous = true
    )
}

@Composable
internal fun InlineEditSaveButton(
    enabled: Boolean,
    busy: Boolean,
    onClick: () -> Unit
) {
    Surface(
        shape = CircleShape,
        color = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHighest,
        contentColor = if (enabled) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
            .size(44.dp)
            .clip(CircleShape)
            .semantics { contentDescription = "保存修改" }
            .clickable(enabled = enabled, role = Role.Button, onClickLabel = "保存修改", onClick = onClick)
    ) {
        Box(contentAlignment = Alignment.Center) {
            if (busy) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onPrimary
                )
            } else {
                Icon(ExpressiveIcons.Check, contentDescription = null, modifier = Modifier.size(20.dp))
            }
        }
    }
}

@Composable
internal fun ComposerReplyBanner(
    target: ChatKey,
    draft: LocalChatDraft,
    inMemory: CachedMessage?,
    onJump: (Int) -> Unit,
    onClear: () -> Unit
) {
    val cachedReply by produceState<CachedMessage?>(initialValue = null, key1 = target, key2 = draft.replyId, key3 = inMemory == null) {
        value = if (inMemory != null || draft.replyId == 0) null
        else runCatching { loadCachedMessage(target, draft.replyId) }.getOrNull()
    }
    val resolved = inMemory ?: cachedReply
    val quote = draftQuoteText(draft, resolved?.source?.message)
    val available = resolved != null && resolved.replyable
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = 10.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier
                    .width(3.dp)
                    .height(26.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(MaterialTheme.colorScheme.primary)
            )
            Spacer(Modifier.width(8.dp))
            Row(
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(role = Role.Button) { onJump(draft.replyId) }
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (available && resolved!!.sender.isNotBlank()) {
                    Text(
                        resolved.sender,
                        Modifier.widthIn(max = 120.dp).padding(end = 6.dp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Text(
                    when {
                        !available -> replyBannerFallbackText(draft.replyId)
                        quote != null -> "「$quote」"
                        else -> resolved!!.preview
                    },
                    Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer
                )
            }
            IconButton(onClick = onClear, modifier = Modifier.size(32.dp)) {
                Icon(ExpressiveIcons.Close, contentDescription = "取消回复", modifier = Modifier.size(16.dp))
            }
        }
    }
}

@Composable
internal fun InlineEditComposer(
    key: ChatKey,
    screen: ChatScreenState,
    cursor: ComposerCursorState,
    hasStickers: Boolean,
    onSaveEdit: () -> Unit
) {
    val editHasMedia = screen.editingHasMedia
    val editLimit = remember(key.account.slot, editHasMedia) { composerTextLimit(key.account.slot, editHasMedia) }
    var textFieldValue by remember(key, screen.editingMessage?.id) {
        mutableStateOf(TextFieldValue(screen.editText, TextRange(screen.editText.length)))
    }
    var textSelection by remember(key, screen.editingMessage?.id) {
        mutableStateOf(TextRange(screen.editText.length))
    }
    val fieldValue = syncComposerValue(textFieldValue, screen.editText, textSelection, cursor.pendingSelection)
    if (fieldValue !== textFieldValue) {
        SideEffect {
            textFieldValue = fieldValue
            textSelection = fieldValue.selection
            cursor.pendingSelection = null
        }
    }
    val clampedSelection = fieldValue.selection
    SideEffect { cursor.selection = clampedSelection }
    val field = remember(key) { MutableInteractionSource() }
    val focusRequester = remember(key) { FocusRequester() }
    OnePanelEffect(screen, field)
    LaunchedEffect(screen.editFocusNonce) {
        if (screen.editFocusNonce > 0 && screen.isEditing) {
            runCatching { focusRequester.requestFocus() }
        }
    }
    ComposerFormatBar(
        selection = clampedSelection,
        spans = screen.editEntitySpans,
        onToggleStyle = { range, style, url -> screen.toggleEditStyle(range.min, range.max, style, url) },
        onClearAll = { screen.clearEditFormatting() }
    )
    val trimmed = screen.editText.trim()
    val invalid = (!editHasMedia && trimmed.isEmpty()) || trimmed.length > editLimit
    val canSave = !screen.editBusy && screen.editChanged && !invalid
    if (trimmed.length > editLimit * 9 / 10) {
        Text(
            "${trimmed.length} / $editLimit",
            Modifier.padding(horizontal = 16.dp, vertical = 1.dp),
            color = if (trimmed.length > editLimit) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelSmall
        )
    }
    screen.editError?.let { ChatNote(it, failed = true, onClose = { screen.editError = null }) }
    val composerAccent = MaterialTheme.colorScheme.primary
    val spoilerBg = MaterialTheme.colorScheme.surfaceVariant
    val formatVisualTransformation = remember(screen.editEntitySpans, composerAccent, spoilerBg) {
        if (screen.editEntitySpans.isEmpty()) VisualTransformation.None
        else VisualTransformation { input ->
            TransformedText(
                buildComposerAnnotatedString(input.text, screen.editEntitySpans, composerAccent, spoilerBg),
                OffsetMapping.Identity
            )
        }
    }
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.Bottom,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (hasStickers) PanelButton(
            screen, ComposerPanel.Emoji, !screen.editBusy, ExpressiveIcons.Emoji,
            open = "打开表情与贴纸面板", close = "收起表情面板"
        )
        ComposerField(
            value = fieldValue,
            onValueChange = { nextValue ->
                if (screen.editBusy) return@ComposerField
                val nextText = nextValue.text
                if (nextText != screen.editText) {
                    screen.tooLong = nextText.length > editLimit
                    if (!screen.tooLong || nextText.length < screen.editText.length) {
                        textFieldValue = nextValue
                        textSelection = nextValue.selection
                        screen.updateEditText(nextText)
                    }
                } else {
                    textFieldValue = nextValue
                    textSelection = nextValue.selection
                }
            },
            visualTransformation = formatVisualTransformation,
            interactions = field,
            modifier = Modifier.weight(1f).focusRequester(focusRequester),
            placeholder = if (editHasMedia) "说明文字" else "消息",
            tooLong = screen.tooLong || invalid && trimmed.length > editLimit
        )
        InlineEditSaveButton(enabled = canSave, busy = screen.editBusy, onClick = onSaveEdit)
    }
}
