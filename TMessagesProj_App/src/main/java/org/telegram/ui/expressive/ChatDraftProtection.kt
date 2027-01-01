package org.telegram.ui.expressive

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.telegram.messenger.MediaDataController
import org.telegram.messenger.UserConfig

/** A notification reply is never merged into an unrelated draft or sent on unlock. */
@Composable
internal fun LockedReplyBanner(
    key: ChatKey, store: ChatDraftStore, draft: LocalChatDraft, active: Boolean, onDraft: (LocalChatDraft) -> Unit
) {
    if (!active || key.isCommentThread || isSecretDialog(key.dialogId)) return
    fun load() = store.lockedReplies(key, allTopics = key.dialogId > 0 && key.topicId == 0L)
    var replies by remember(key, store) { mutableStateOf(load()) }
    var index by remember(key, store) { mutableIntStateOf(0) }
    val first = replies.getOrNull(index) ?: return
    val sameTopic = first.topicId == key.topicId
    var opened by remember(key, store) { mutableStateOf(false) }
    var error by remember(first) { mutableStateOf<String?>(null) }
    TextButton(onClick = { opened = true }) { Text(ExChat.unsentNotificationRepliesTapToView(replies.size)) }
    if (!opened) return
    fun remove() {
        store.removeLockedReply(key.copy(topicId = first.topicId), first)
        index = 0
        opened = false
        replies = load()
    }
    AlertDialog(
        onDismissRequest = { opened = false },
        title = { Text(ExChat.unsentNotificationReply) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!sameTopic) Text(ExChat.thisReplyBelongsToAnotherTopic)
                SelectionContainer { Text(first.text) }
                if (replies.size > 1) TextButton(onClick = { index = (index + 1) % replies.size }) { Text(ExChat.next) }
                if (draft.hasInput) Text(ExChat.youAlreadyHaveADraftLong)
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(enabled = sameTopic && !draft.hasInput, onClick = {
                runCatching {
                    check(!store.read(key).hasInput && first in store.lockedReplies(key)) { ExChat.draftOrReplyChangedPleaseCheck }
                    val restored = draft.copy(text = first.text, replyId = first.replyId, synced = false)
                    onDraft(restored)
                    check(store.read(key).sameContent(restored) && store.flush()) { ExChat.saveFailedNotificationReplyKept }
                    remove()
                }.onFailure { error = failureText(it, ExChat.couldnTInsertIntoComposer) }
            }) { Text(ExChat.insertIntoComposer2) }
        },
        dismissButton = { Row {
            TextButton(onClick = ::remove) { Text(ExChat.discardThisItem) }
            TextButton(onClick = { opened = false }) { Text(ExMedia.handleLater) }
        } }
    )
}

internal fun LocalChatDraft.forInlineQuery(query: String): LocalChatDraft {
    check(submission.isEmpty() && nextText.isEmpty()) { ExChat.targetHasAPendingSubmissionPlease }
    return LocalChatDraft(text = query, anchor = anchor, offset = offset)
}

internal data class InlineQueryRequest(val destination: ForwardTarget?, val query: String)

/** Keep both snapshots until the user decides. A stale confirmation has no write authority. */
@Composable
internal fun InlineQueryReplacement(
    request: InlineQueryRequest, source: ChatKey, store: ChatDraftStore, business: ChatBusiness?,
    onApplyHere: (LocalChatDraft) -> Unit, onOpen: ((ChatSelection) -> Unit)?, onClose: (String?) -> Unit
) {
    val peer = request.destination
    val target = if (peer == null) source else ChatKey(source.account, peer.dialogId, peer.topicId)
    val here = target == source
    fun cloud(): NativeDraft = if (here) business?.readDraft?.invoke() ?: NativeDraft()
        else nativeDraftSnapshot(MediaDataController.getInstance(target.account.slot).getDraft(target.dialogId, target.topicId))
    val snapshots = remember(source, request) { runCatching { store.read(target) to cloud() } }
    val (before, native) = snapshots.getOrNull() ?: run {
        LaunchedEffect(Unit) { onClose(ExChat.couldnTReadTargetDraftNot) }
        return
    }
    fun applyQuery() {
        runCatching {
            check(target.account.isActive()) { ExGroup.accountOrLockStateChanged }
            val current = store.read(target)
            check(current.sameContent(before) && cloud() == native) { ExChat.targetDraftChangedPleaseSelectAgain }
            val next = current.forInlineQuery(request.query)
            if (here) onApplyHere(next) else {
                val destination = checkNotNull(peer)
                val open = checkNotNull(onOpen)
                store.write(target, next)
                if (!store.flush()) {
                    store.write(target, current)
                    error(ExChat.saveFailedOriginalDraftKept)
                }
                open(ChatSelection(source.account, destination.dialogId, destination.name, destination.kind,
                    destination.avatarFile, initialTopicId = destination.topicId))
            }
        }.fold({ onClose(ExChat.insertedInlineQuery) }, { onClose(failureText(it, ExChat.couldnTReplaceDraft)) })
    }
    if (before.submission.isNotEmpty() || before.nextText.isNotEmpty()) {
        LaunchedEffect(Unit) { onClose(ExChat.targetHasAPendingSubmissionPlease) }
    } else if (!before.hasInput && native.empty) {
        LaunchedEffect(Unit) { applyQuery() }
    } else {
        AlertDialog(
            onDismissRequest = { onClose(null) },
            title = { Text(ExChat.replaceExistingDraft) },
            text = { Text(ExChat.alreadyHasInputReplacingItWill(peer?.name ?: ExChat.currentChat, request.query.take(180))) },
            confirmButton = { TextButton(onClick = ::applyQuery) { Text(ExChat.replaceDraft) } },
            dismissButton = { TextButton(onClick = { onClose(null) }) { Text(ExChat.keepDraft) } }
        )
    }
}
