package org.telegram.ui.expressive

import androidx.compose.runtime.*
import kotlinx.coroutines.*
import org.telegram.messenger.*
import java.io.File
import java.util.UUID

internal val ChatSelection.shareKey get() = ChatKey(account, dialogId, initialTopicId)

internal enum class ShareStatus { Submitted, Failed, Uncertain }
internal data class ShareResult(val status: ShareStatus, val reason: String = "")

/** Lives exactly as long as its navigation entry. Never restore the ability to send by remounting the sheet. */
internal class ShareSession(pending: ExpressivePendingShare, val owner: DialogAccount? = null) {
    var source by mutableStateOf(pending)
    var caption by mutableStateOf(pending.text)
    val targets = mutableStateListOf<ChatSelection>()
    val results = mutableStateMapOf<ChatKey, ShareResult>()
    var staged by mutableStateOf<List<StagedShareFile>>(emptyList())
    var preparing by mutableStateOf(pending.uris.isNotEmpty() || pending.attachmentIssue != null)
    var fileError by mutableStateOf<String?>(null)
    var sending by mutableStateOf(false)
        private set
    var preselectionDone = false
    val locked get() = sending || results.values.any { it.status != ShareStatus.Failed }
    val remaining get() = targets.distinctBy { it.shareKey }.filter {
        val previous = results[it.shareKey]
        previous == null || previous.status == ShareStatus.Failed
    }
    val canSubmit get() = (owner == null || targets.all { it.account == owner }) && !sending && !preparing && fileError == null && source.attachmentIssue == null &&
        source.unsupportedReason == null && staged.size == source.uris.size &&
        (staged.isNotEmpty() || caption.isNotBlank()) && caption.trim().length <= 4096 && remaining.isNotEmpty()

    fun prepareAgain(next: ExpressivePendingShare = source) {
        check(!sending && (!locked || next == source))
        source = next
        staged = emptyList()
        fileError = null
        preparing = next.uris.isNotEmpty() || next.attachmentIssue != null
    }

    /** Only a failure known to precede the first native call is safe to retry. */
    suspend fun send(
        validate: suspend (ChatSelection) -> Unit,
        submit: suspend (ChatSelection) -> Boolean,
        current: () -> Boolean = { true }
    ): Boolean {
        if (!canSubmit || !current()) return false
        sending = true
        try {
            for (target in remaining) {
                currentCoroutineContext().ensureActive()
                if (!current()) return false
                val key = target.shareKey
                var started = false
                try {
                    validate(target)
                    currentCoroutineContext().ensureActive()
                    if (!current()) return false
                    started = true
                    results[key] = ShareResult(ShareStatus.Uncertain)
                    if (submit(target)) results[key] = ShareResult(ShareStatus.Submitted)
                } catch (cancelled: CancellationException) {
                    if (!started) results[key] = ShareResult(ShareStatus.Failed, "核对已中断")
                    throw cancelled
                } catch (failure: Exception) {
                    results[key] = ShareResult(if (started) ShareStatus.Uncertain else ShareStatus.Failed,
                        failure.message ?: "请检查目标和附件")
                }
            }
            return targets.isNotEmpty() && targets.all { results[it.shareKey]?.status == ShareStatus.Submitted }
        } finally {
            sending = false
        }
    }
}

internal fun validateStagedFiles(files: List<StagedShareFile>, maxBytes: Long) {
    for (item in files) {
        val file = File(item.path)
        check(item.bytes in 1 until maxBytes && file.isFile && file.length() == item.bytes && file.canRead() &&
            runCatching { file.inputStream().use { it.read() >= 0 } }.getOrDefault(false)) {
            "「${item.name}」缺失、无法读取、大小已变化或超限，请重新准备。"
        }
    }
}

/** Each destination owns its upload files. A receipt can move one without affecting any other target. */
internal suspend fun copyShareFilesForTarget(
    files: List<StagedShareFile>, directory: File, maxBytes: Long
): List<DraftAttachment> {
    if (files.isEmpty()) return emptyList()
    validateStagedFiles(files, maxBytes)
    check(directory.mkdirs() || directory.isDirectory) { "无法创建独立发送副本。" }
    val created = mutableListOf<File>()
    return try {
        files.map { item ->
            val copy = File(directory, UUID.randomUUID().toString())
            created += copy
            File(item.path).inputStream().use { input ->
                copy.outputStream().use { output ->
                    val buffer = ByteArray(65536)
                    var total = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        total += n
                        check(total <= item.bytes) { "共享文件大小已变化，请重新准备。" }
                        output.write(buffer, 0, n)
                    }
                    check(total == item.bytes) { "共享文件复制未完成，请重新准备。" }
                    output.fd.sync()
                }
            }
            DraftAttachment(copy.absolutePath, item.name, item.mime, item.kind, item.bytes)
        }
    } catch (failure: Throwable) {
        created.forEach { it.delete() }
        throw failure
    }
}

private fun checkShareOwner(key: ChatKey, account: DialogAccount) {
    check(key.account == account && permissionIdentityValid(key) && UserConfig.selectedAccount == account.slot) {
        "账号或锁定状态已变化，请重新打开分享。"
    }
    check(!isSecretDialog(key.dialogId)) { "此会话不支持系统分享。" }
}

internal suspend fun prepareShareTarget(
    context: android.content.Context, account: DialogAccount, target: ChatSelection, caption: String,
    files: List<StagedShareFile>, current: () -> Boolean
): PreparedShare {
    val key = target.shareKey
    checkShareOwner(key, account)
    val metadata = PermissionMetadata()
    val loaded = withTimeoutOrNull(20_000) { loadPermissionMetadata(key, metadata); true } ?: false
    check(loaded) { "权限核对超时。" }
    return prepareShareMessages(context, key, caption, files, metadata, current)
}

internal suspend fun prepareShareMessages(
    context: android.content.Context, key: ChatKey, text: String, files: List<StagedShareFile>,
    metadata: PermissionMetadata, current: () -> Boolean
): PreparedShare {
    val account = key.account
    val controller = MessagesController.getInstance(account.slot)
    fun validate() {
        check(current()) { "分享已被替换，请重新确认。" }
        checkShareOwner(key, account)
        val chat = if (key.dialogId < 0) controller.getChat(-key.dialogId) else null
        check((chat != null && ChatObject.isForum(chat)) == (key.topicId > 0)) { "话题已变化，请重新选择。" }
        nativeForwardRestriction(account, key.dialogId, key.topicId)?.let { error(it) }
    }
    validate()
    val arguments = key.outgoingArguments(current)
    val allowFiles = nativeSendRestriction(key, MediaKind.Document, metadata) == null
    val separate = files.isNotEmpty() && text.length > 1024
    val top = resolveForwardTopMessage(controller, account.slot, ForwardTarget(key.dialogId, "", topicId = key.topicId))?.messageOwner
    val token = UUID.randomUUID().toString()
    val copies = mutableListOf<DraftAttachment>()
    try {
        withContext(Dispatchers.IO) {
            copies += copyShareFilesForTarget(files, attachmentDirectory(context, key), maxAttachmentBytesForAccount(account.slot))
        }
        val options = SendOptions(keepDraft = true)
        val media = if (copies.isEmpty()) emptyList() else prepareOutgoingMedia(context, key,
            LocalChatDraft(if (separate) "" else text).withAttachments(copies), token, null, top, options, allowFiles)
        val plain = if (copies.isEmpty() || separate) textSendParams(key, LocalChatDraft(text), null, top,
            UUID.randomUUID().toString(), options) else null
        validate()
        check(arguments.confirmedSenderId == key.outgoingArguments().confirmedSenderId) { "发言身份已变化，请重新核对。" }
        val messages = media + listOfNotNull(plain)
        messages.forEach { message ->
            nativeSendRestriction(key, MediaKind.fromLabel(message.params["expressive_media_kind"]), metadata)?.let { error(it) }
            message.params["expressive_keep_draft"] = "1"
            message.sendMessageChatArguments = arguments
        }
        val chat = if (key.dialogId < 0) controller.getChat(-key.dialogId) else null
        if (chat?.slowmode_enabled == true && !ChatObject.hasAdminRights(chat) && messages.size > 1) {
            val group = messages.first().params["groupId"]
            check(group != null && messages.all { it.params["groupId"] == group }) { "慢速模式下一次只能分享一条消息或一组相册。" }
        }
        return PreparedShare(key, media, plain, metadata)
    } catch (failure: Throwable) {
        releaseDraftAttachmentFiles(copies)
        throw failure
    }
}

internal class PreparedShare(
    private val owner: ChatKey, val media: List<SendMessagesHelper.SendMessageParams>,
    val plain: SendMessagesHelper.SendMessageParams?, private val metadata: PermissionMetadata
) {
    suspend fun submit(key: ChatKey, current: () -> Boolean): Boolean {
        check(owner == key && current())
        if (media.isNotEmpty() && !awaitSharedRows(key, media)) return false
        // A separate description must never precede the durable handoff of every attachment.
        val message = plain ?: return true
        check(current())
        checkShareOwner(key, owner.account)
        nativeSendRestriction(key, metadata = metadata)?.let { error(it) }
        return awaitSharedRows(key, listOf(message))
    }
}

private suspend fun awaitSharedRows(key: ChatKey, messages: List<SendMessagesHelper.SendMessageParams>): Boolean {
    val token = checkNotNull(messages.first().params["expressive_submission"])
    val handoff = DraftHandoff(token, messages.size)
    val center = NotificationCenter.getInstance(key.account.slot)
    val changes = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    val observer = NotificationCenter.NotificationCenterDelegate { event, slot, args ->
        if (slot == key.account.slot) {
            handoff.observe(event, args, key)
            if (handoff.complete) changes.trySend(Unit)
        }
    }
    val events = HANDOFF_EVENTS
    events.forEach { center.addObserver(observer, it) }
    return try {
        val helper = SendMessagesHelper.getInstance(key.account.slot)
        if (!helper.sendPreparedMessages(messages)) return false
        withTimeoutOrNull(15_000) {
            for (ignored in changes) {
                if (handoff.complete && handoff.persisted(key) && handoff.complete) return@withTimeoutOrNull true
            }
            false
        } == true
    } finally {
        events.forEach { center.removeObserver(observer, it) }
    }
}
