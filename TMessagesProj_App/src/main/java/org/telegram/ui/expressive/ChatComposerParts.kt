package org.telegram.ui.expressive

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.TextFieldValue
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

@Composable
internal fun CloudDraftBanner(canImport: Boolean, onImport: () -> Unit, onClear: (() -> Unit)?, onDismiss: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.72f),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp)
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                "检测到含格式/引用的云端草稿（不阻止发新消息）",
                Modifier.weight(1f),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer
            )
            val padding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
            TextButton(enabled = canImport, onClick = onImport, contentPadding = padding) { Text("按纯文本导入") }
            if (onClear != null) {
                TextButton(onClick = onClear, contentPadding = padding) { Text("清空云端", color = MaterialTheme.colorScheme.error) }
            }
            TextButton(onClick = onDismiss, contentPadding = padding) { Text(Ex.close) }
        }
    }
}

@Composable
internal fun SendOptionsBanner(options: SendOptions, onClear: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.72f),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp)
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(options.summary(), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onTertiaryContainer)
            TextButton(onClick = onClear, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) { Text("清除") }
        }
    }
}

/** Always enabled: a field that is switched off loses the focus, and the keyboard goes away after each message. */
@Composable
internal fun ComposerField(
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    visualTransformation: VisualTransformation,
    modifier: Modifier,
    placeholder: String,
    tooLong: Boolean
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        visualTransformation = visualTransformation,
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

/** A review never sends, retries or ends a submission by itself. */
@Composable
internal fun UnconfirmedSendCard(
    key: ChatKey, draft: LocalChatDraft, store: ChatDraftStore, allowCopy: Boolean,
    onKeepCopy: (confirmedDiscard: LocalChatDraft?) -> Unit, onReturnText: () -> Unit
) {
    val review = remember(key, draft.submission, store, ChatDraftStore.dispatchRevision) { store.recovery(key, draft.submission) }
    val failed = confirmedFailures(key, draft.submission, review)
    val uncertainFiles = review.needsDiscardConfirmation(draft)
    var confirming by remember(key, draft, review, allowCopy) { mutableStateOf(false) }
    if (confirming) AlertDialog(
        onDismissRequest = { confirming = false },
        title = { Text("放弃这 ${draft.allAttachments.size} 个待核对附件？") },
        text = {
            Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                Text("无法确定哪些附件已经发出。写新草稿会移除以下附件，未发送的文件可能无法找回。")
                Text(if (allowCopy) "提交副本只保留文字和文件名，不包含文件。" else "本次不保留提交副本。")
                draft.allAttachments.forEachIndexed { index, file -> Text("${index + 1}. ${file.name}") }
            }
        },
        dismissButton = { TextButton(onClick = { confirming = false }) { Text("保留原稿") } },
        confirmButton = { TextButton(onClick = { confirming = false; onKeepCopy(draft) }) {
            Text("放弃附件，写新草稿", color = MaterialTheme.colorScheme.error)
        } }
    )
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp)
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
            Text(if (failed.isNotEmpty()) "请核对本次提交的消息。" else "这条消息不确定有没有发出，请先看看会话里有没有它。", style = MaterialTheme.typography.bodySmall)
            review.hint(failed)?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            if (draft.text.isNotBlank()) {
                Text(draft.text, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            }
            val padding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
            @OptIn(ExperimentalLayoutApi::class)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { if (uncertainFiles) confirming = true else onKeepCopy(null) }, contentPadding = padding) {
                    Text(when {
                        uncertainFiles -> "核对附件，写新草稿"
                        allowCopy -> "保留提交副本，写新草稿"
                        else -> "已核对，不留副本，写新草稿"
                    })
                }
                if (review.canRestore) {
                    TextButton(onClick = onReturnText, contentPadding = padding) { Text("没有发出，放回输入框") }
                }
            }
        }
    }
}

/** Hold to record: slide up to lock, slide left to cancel. A tap, or the click of a screen reader, records hands-free. */
@Composable
internal fun VoiceRecordButton(key: ChatKey, enabled: Boolean, controller: VoiceRecorderController) {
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
                onClick(label = "录制语音") {
                    if (enabled && controller.free) {
                        controller.requestAndStartRecording()
                        true
                    } else false
                }
            }
            .then(
                if (!enabled) Modifier else Modifier.pointerInput(key, enabled) {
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

@Composable
internal fun SubmittedCopiesDialog(copies: List<String>, onClear: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("提交副本") },
        text = {
            Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                Text("本会话有 ${copies.size} 份待核对记录，最多保留 $COPIES_PER_CHAT 份、7 天。发送结果请查看聊天记录。")
                copies.forEach { HorizontalDivider(); SelectionContainer { Text(it) } }
            }
        },
        dismissButton = { if (copies.isNotEmpty()) TextButton(onClick = onClear) { Text("清空本会话副本") } },
        confirmButton = { TextButton(onClick = onDismiss) { Text(Ex.close) } }
    )
}

@Composable
internal fun NativeDraftDialog(
    snapshot: NativeDraft?,
    localIsBlank: Boolean,
    canImport: Boolean,
    onImport: () -> Unit,
    onClear: (() -> Unit)?,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("原生草稿") },
        text = {
            Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(snapshot?.text?.ifEmpty { "暂无文字" }.orEmpty())
                if (snapshot?.replyId != 0) Text("回复消息 #${snapshot?.replyId}")
                if (snapshot?.simple == false) {
                    Text(
                        "该云端草稿含富文本、引用或特效，可按纯文本导入或清空云端草稿。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Text("复制或合并只修改本机草稿，原生草稿继续保留。")
                if (snapshot?.empty == false && onClear != null) {
                    TextButton(onClick = onClear, contentPadding = PaddingValues(horizontal = 0.dp, vertical = 2.dp)) {
                        Text("清空云端草稿", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = canImport, onClick = onImport) {
                Text(if (snapshot?.simple == false) "按纯文本导入" else if (localIsBlank) "复制到本机" else "合并到本机")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("保留双方") } }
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
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(if (key.isCommentThread) "确认发布评论" else "发送到当前会话") },
        text = {
            Column(Modifier.heightIn(max = 300.dp).verticalScroll(rememberScrollState())) {
                Text(destination)
                if (key.isCommentThread) Text("讨论串 #${key.topicId}")
                else Text("账号 ${key.account.slot + 1} · 会话 ${key.dialogId}" + if (key.topicId != 0L) " · 话题 ${key.topicId}" else "")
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
                Text(draft.text)
                if (draft.replyId != 0) Text("回复消息 #${draft.replyId}")
                Text("确认后将提交给 Telegram。发送结果请在会话中核对。")
            }
        },
        confirmButton = {
            TextButton(enabled = !busy && restriction == null && review.blockingReason == null, onClick = onConfirm) { Text("确认发送") }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text(Ex.cancel) } }
    )
}

@Composable
internal fun ComposerToolButton(label: String, onClick: () -> Unit, enabled: Boolean = true, icon: ImageVector? = null) {
    FilledTonalButton(
        enabled = enabled,
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
        modifier = Modifier.heightIn(min = 36.dp)
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(15.dp))
            Spacer(Modifier.width(4.dp))
        }
        Text(label, style = MaterialTheme.typography.labelMedium)
    }
}
