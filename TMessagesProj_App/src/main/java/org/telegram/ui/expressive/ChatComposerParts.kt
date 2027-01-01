package org.telegram.ui.expressive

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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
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
    if (!notify) add(ExChat.sendWithoutSound)
    if (!linkPreview) add(ExChat.noWebPreview)
    if (scheduleDate > 0) add(ExChat.scheduled(formatScheduleLabel(scheduleDate)))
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
                ExChat.cloudDraftHasFormattingThatWill,
                Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer
            )
            TextButton(enabled = enabled, onClick = onTake) { Text(ExChat.insertIntoComposer) }
            BarButton(ExpressiveIcons.Close, ExChat.dismissNotice, onClick = onDismiss)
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
        ExChat.removeTheseAttachments(draft.allAttachments.size), ExChat.removeAttachments,
        onAction = { confirming = false; onArrived(draft) }, onDismiss = { confirming = false }, dangerous = true
    ) {
        Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
            Text(ExChat.cannotConfirmAllItemsWereSent + if (allowCopy) ExChat.keepingOnlyTextAndFileNames else "。")
            draft.allAttachments.forEachIndexed { index, file -> Text("${index + 1}. ${file.name}") }
        }
    }
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp)
    ) {
        Column(Modifier.padding(start = 12.dp, end = 12.dp, top = 6.dp)) {
            Text(ExChat.thisMessageMayNotHaveBeen, style = MaterialTheme.typography.labelLarge)
            review.hint(failed)?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            if (draft.text.isNotBlank()) {
                Text(draft.text, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            }
            val padding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
            @OptIn(ExperimentalLayoutApi::class)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { if (uncertainFiles) confirming = true else onArrived(null) }, contentPadding = padding) { Text(ExChat.alreadySent) }
                if (review.canRestore) {
                    TextButton(onClick = onPutBack, contentPadding = padding) { Text(ExChat.restoreToComposer) }
                    if (onSendAgain != null) TextButton(onClick = onSendAgain, contentPadding = padding) { Text(ExChat.sendAgain) }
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
                contentDescription = ExChat.recordVoice
                role = Role.Button
                onClick(label = ExChat.recordVoice) { controller.requestAndStartRecording(); true }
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
        title = { Text(ExChat.unsentItems) },
        text = {
            Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()), Arrangement.spacedBy(6.dp)) {
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                cloud?.let { written ->
                    Text(ExChat.cloudDraft, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    SelectionContainer { Text(written.text.ifEmpty { ExChat.noText }) }
                    if (!written.simple) Text(ExChat.insertingIntoTheComposerWillStrip, style = MaterialTheme.typography.bodySmall)
                    Row {
                        TextButton(enabled = draft.submission.isEmpty(), onClick = {
                            runCatching {
                                business.checkDraft(written)
                                mergeNativeDraft(draft, written, allowPlainTextFallback = !written.simple)
                            }.onSuccess { onDraft(it); onDismiss() }.onFailure { error = failureText(it, ExChat.couldnTInsertIntoComposer) }
                        }) { Text(ExChat.insertIntoComposer) }
                        business.clearNativeDraft?.let { clear ->
                            TextButton(onClick = {
                                runCatching { business.checkDraft(written); clear() }
                                    .onSuccess { cloud = null; if (copies.isEmpty()) onDismiss() }.onFailure { error = failureText(it, ExChat.notDeleted) }
                            }) { Text(Ex.delete, color = MaterialTheme.colorScheme.error) }
                        }
                    }
                }
                if (copies.isNotEmpty()) {
                    Text(ExChat.unconfirmedOutgoingMessagesAreKeptFor, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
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
            }) { Text(ExChat.deleteAll, color = MaterialTheme.colorScheme.error) }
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
    val (title, action) = if (key.isCommentThread) ExChat.postThisComment to ExChat.post else ExChat.sendThisMessage to Ex.send
    AskDialog(
        title, if (options.scheduleDate > 0) ExChat.scheduleMessage else action, onAction = onConfirm, onDismiss = { if (!busy) onDismiss() },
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
                Text(ExChat.mediaAttachments(attachments.size, attachments.joinToString("、") { it.name }), style = MaterialTheme.typography.bodySmall)
            }
            if (restriction != null) Text(restriction, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            else attachmentNote(attachments, review)?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            if (draft.text.isNotEmpty()) Text(draft.text)
            if (draft.replyId != 0) Text(ExChat.sendAsReply, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        }
    }
}
