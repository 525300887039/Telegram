package org.telegram.ui.expressive

import androidx.compose.runtime.*
import kotlinx.coroutines.*
import org.telegram.messenger.*
import java.io.File
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal val ChatSelection.shareKey get() = ChatKey(account, dialogId, initialTopicId)

internal enum class ShareStatus { Submitted, Failed, Uncertain }
internal data class ShareResult(val status: ShareStatus, val reason: String = "")

/** The sheet validates and submits in separate callbacks. The target can disappear between the two. */
internal class ShareTargetFiles(val owner: ChatKey) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ShareTargetFiles>

    val copies = mutableListOf<DraftAttachment>()
    val uploads = UploadPhotoFiles()
    private var pending = true

    fun handOff() {
        check(pending) { ExMedia.shareWasCancelledOrSubmittedPlease }
        pending = false
    }

    suspend fun releaseIfUnsent() {
        if (!pending) return
        pending = false
        if (copies.isNotEmpty()) releaseDraftAttachmentFiles(copies)
        uploads.release()
    }
}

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
                val files = ShareTargetFiles(key)
                try {
                    withContext(files) { validate(target) }
                    currentCoroutineContext().ensureActive()
                    if (!current()) return false
                    started = true
                    results[key] = ShareResult(ShareStatus.Uncertain)
                    if (submit(target)) results[key] = ShareResult(ShareStatus.Submitted)
                } catch (cancelled: CancellationException) {
                    if (!started) results[key] = ShareResult(ShareStatus.Failed, ExMedia.verificationInterrupted)
                    throw cancelled
                } catch (failure: Exception) {
                    results[key] = ShareResult(if (started) ShareStatus.Uncertain else ShareStatus.Failed,
                        ownWords(failure) ?: ExMedia.pleaseCheckTargetAndAttachments)
                } finally {
                    files.releaseIfUnsent()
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
            ExMedia.isMissingUnreadableChangedSizeOr(item.name)
        }
    }
}

/** Each destination owns its upload files. A receipt can move one without affecting any other target. */
internal suspend fun copyShareFilesForTarget(
    files: List<StagedShareFile>, directory: File, maxBytes: Long
): List<DraftAttachment> {
    if (files.isEmpty()) return emptyList()
    validateStagedFiles(files, maxBytes)
    check(directory.mkdirs() || directory.isDirectory) { ExMedia.couldnTCreateAnIndependentCopy }
    val created = ArrayList<File>(files.size)
    return try {
        files.map { item ->
            val copy = File(directory, UUID.randomUUID().toString())
            check(copy.createNewFile()) { ExMedia.couldnTCreateAnIndependentCopy }
            created += copy
            File(item.path).inputStream().use { input ->
                copy.outputStream().use { output ->
                    val total = input.copySynced(output) { soFar -> check(soFar <= item.bytes) { ExMedia.sharedFileSizeChangedPleasePrepare } }
                    check(total == item.bytes) { ExMedia.sharedFileCopyDidnTFinish }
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
    check(key.account == account && account.isActive()) {
        ExMedia.accountOrLockStateChangedPlease
    }
    check(!isSecretDialog(key.dialogId)) { ExMedia.systemSharingIsnTSupportedFor }
}

internal suspend fun prepareShareTarget(
    context: android.content.Context, account: DialogAccount, target: ChatSelection, caption: String,
    files: List<StagedShareFile>, current: () -> Boolean
): PreparedShare {
    val key = target.shareKey
    checkShareOwner(key, account)
    val metadata = PermissionMetadata()
    val permissionTarget = PermissionTarget(key, MessagesController.getInstance(account.slot).permissionLoginGeneration)
    val loaded = withTimeoutOrNull(20_000) {
        verifyIndependentPermissions(permissionTarget, { current() && permissionTarget.isCurrent() }) { force, ticket ->
            loadPermissionMetadata(key, metadata, forceRefresh = force, ticket = ticket, stillCurrent = current)
        }
        true
    } ?: false
    check(loaded) { ExMedia.permissionCheckTimedOut }
    return prepareShareMessages(context, key, caption, files, metadata, current)
}

internal suspend fun prepareShareMessages(
    context: android.content.Context, key: ChatKey, text: String, files: List<StagedShareFile>,
    metadata: PermissionMetadata, current: () -> Boolean
): PreparedShare {
    val account = key.account
    val controller = MessagesController.getInstance(account.slot)
    fun validate() {
        check(current()) { ExMedia.shareWasReplacedPleaseConfirmAgain }
        checkShareOwner(key, account)
        val chat = if (key.dialogId < 0) controller.getChat(-key.dialogId) else null
        check((chat != null && ChatObject.isForum(chat)) == (key.topicId > 0)) { ExMedia.topicChangedPleaseSelectAgain }
        nativeForwardRestriction(account, key.dialogId, key.topicId)?.let { error(it) }
    }
    validate()
    val arguments = key.outgoingArguments(current)
    val allowFiles = nativeSendRestriction(key, MediaKind.Document, metadata) == null
    val separate = files.isNotEmpty() && text.length > 1024
    val top = resolveForwardTopMessage(controller, account.slot, ForwardTarget(key.dialogId, "", topicId = key.topicId))?.messageOwner
    val token = UUID.randomUUID().toString()
    val targetFiles = currentCoroutineContext()[ShareTargetFiles] ?: ShareTargetFiles(key)
    check(targetFiles.owner == key && targetFiles.copies.isEmpty()) { ExMedia.shareTargetChangedPleaseConfirmAgain }
    val copies = targetFiles.copies
    try {
        withContext(Dispatchers.IO) {
            copies += copyShareFilesForTarget(files, attachmentDirectory(context, key), maxAttachmentBytesForAccount(account.slot))
        }
        val options = SendOptions(keepDraft = true)
        val media = if (copies.isEmpty()) emptyList() else prepareOutgoingMedia(context, key,
            LocalChatDraft(if (separate) "" else text).withAttachments(copies), token, null, top, options, allowFiles, targetFiles.uploads)
        val plain = if (copies.isEmpty() || separate) textSendParams(key, LocalChatDraft(text), null, top,
            UUID.randomUUID().toString(), options) else null
        validate()
        check(arguments.confirmedSenderId == key.outgoingArguments().confirmedSenderId) { ExMedia.sendAsIdentityChangedPleaseCheck }
        val messages = media + listOfNotNull(plain)
        messages.forEach { message ->
            nativeSendRestriction(key, MediaKind.fromLabel(message.params["expressive_media_kind"]), metadata)?.let { error(it) }
            message.params["expressive_keep_draft"] = "1"
            message.sendMessageChatArguments = arguments
        }
        check(key.sendableAtOnce(messages)) { ExMedia.inSlowModeYouCanOnly }
        currentCoroutineContext().ensureActive()
        return PreparedShare(key, media, plain, metadata, targetFiles)
    } catch (failure: Throwable) {
        targetFiles.releaseIfUnsent()
        throw failure
    }
}

internal class PreparedShare(
    private val owner: ChatKey, val media: List<SendMessagesHelper.SendMessageParams>,
    val plain: SendMessagesHelper.SendMessageParams?, private val metadata: PermissionMetadata,
    private val files: ShareTargetFiles
) {
    suspend fun submit(key: ChatKey, current: () -> Boolean): Boolean {
        try {
            check(owner == key && current())
            if (media.isNotEmpty() && !awaitSharedRows(key, media, files)) return false
            // A separate description must never precede the durable handoff of every attachment.
            val message = plain ?: return true
            check(current())
            checkShareOwner(key, owner.account)
            nativeSendRestriction(key, metadata = metadata)?.let { error(it) }
            return awaitSharedRows(key, listOf(message), files.takeIf { media.isEmpty() })
        } finally {
            files.releaseIfUnsent()
        }
    }
}

private suspend fun awaitSharedRows(
    key: ChatKey, messages: List<SendMessagesHelper.SendMessageParams>, files: ShareTargetFiles?
): Boolean {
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
        currentCoroutineContext().ensureActive()
        files?.handOff()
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
