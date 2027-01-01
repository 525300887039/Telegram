package org.telegram.ui.expressive

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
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
    var saving by remember(first) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    TextButton(onClick = { opened = true }) { Text("有 ${replies.size} 条通知回复未发送，点击查看") }
    if (!opened) return
    fun remove() {
        store.removeLockedReply(key.copy(topicId = first.topicId), first)
        index = 0
        opened = false
        replies = load()
    }
    AlertDialog(
        onDismissRequest = { opened = false },
        title = { Text("未发送的通知回复") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!sameTopic) Text("这是另一个话题的回复，在这里只能复制。")
                SelectionContainer { Text(first.text) }
                if (replies.size > 1) TextButton(onClick = { index = (index + 1) % replies.size }) { Text("下一条") }
                if (draft.hasInput) Text("当前已有草稿。可长按复制，或处理完草稿再放入输入框。")
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(enabled = sameTopic && !draft.hasInput && !saving, onClick = {
                if (saving) return@TextButton
                saving = true
                scope.launch {
                    try {
                        check(!store.read(key).hasInput && first in store.lockedReplies(key)) { "草稿或回复已变化，请重新查看。" }
                        val restored = draft.copy(text = first.text, replyId = first.replyId, synced = false)
                        onDraft(restored)
                        check(store.read(key).sameContent(restored) && store.flushSuspend()) { "保存失败，通知回复仍在。" }
                        remove()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        error = failureText(failure, "没有放进输入框")
                    } finally {
                        saving = false
                    }
                }
            }) { Text("放入输入框") }
        },
        dismissButton = { Row {
            TextButton(onClick = ::remove) { Text("丢弃此条") }
            TextButton(onClick = { opened = false }) { Text("稍后处理") }
        } }
    )
}

internal fun LocalChatDraft.forInlineQuery(query: String): LocalChatDraft {
    check(submission.isEmpty() && nextText.isEmpty()) { "目标有待核对的提交，请先处理。" }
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
        LaunchedEffect(Unit) { onClose("无法读取目标草稿，未替换。") }
        return
    }
    val scope = rememberCoroutineScope()
    var applying by remember(source, request) { mutableStateOf(false) }
    suspend fun applyQuery() {
        if (applying) return
        applying = true
        try {
            check(target.account.isActive()) { "账号或锁定状态已变化。" }
            val current = store.read(target)
            check(current.sameContent(before) && cloud() == native) { "目标草稿已变化，请重新选择。" }
            val next = current.forInlineQuery(request.query)
            if (here) onApplyHere(next) else {
                val destination = checkNotNull(peer)
                val open = checkNotNull(onOpen)
                store.write(target, next)
                if (!store.flushSuspend()) {
                    store.write(target, current)
                    error("保存失败，已保留原稿。")
                }
                open(ChatSelection(source.account, destination.dialogId, destination.name, destination.kind,
                    destination.avatarFile, initialTopicId = destination.topicId))
            }
            onClose("已填入行内查询内容")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            onClose(failureText(failure, "没有替换草稿"))
        } finally {
            applying = false
        }
    }
    if (before.submission.isNotEmpty() || before.nextText.isNotEmpty()) {
        LaunchedEffect(Unit) { onClose("目标有待核对的提交，请先处理。") }
    } else if (!before.hasInput && native.empty) {
        LaunchedEffect(Unit) { applyQuery() }
    } else {
        AlertDialog(
            onDismissRequest = { onClose(null) },
            title = { Text("替换已有草稿？") },
            text = { Text("${peer?.name ?: "当前会话"}已有输入。替换后只填入以下查询，原有格式、附件和引用将移除。\n${request.query.take(180)}") },
            confirmButton = { TextButton(enabled = !applying, onClick = { scope.launch { applyQuery() } }) { Text("替换草稿") } },
            dismissButton = { TextButton(onClick = { onClose(null) }) { Text("保留原稿") } }
        )
    }
}
