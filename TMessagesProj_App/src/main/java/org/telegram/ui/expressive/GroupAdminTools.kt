package org.telegram.ui.expressive

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.telegram.messenger.*
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC

// ---------------------------------------------------------------------------------------------
// P2-B4: pure helpers (unit-tested)
// ---------------------------------------------------------------------------------------------

/** Slow mode values accepted by channels.toggleSlowMode. */
internal val SLOWMODE_CHOICES = listOf(0, 10, 30, 60, 300, 900, 3600)

/** Auto-delete periods accepted by messages.setHistoryTTL (0 = off, 1 day, 1 week, 1 month). */
internal val HISTORY_TTL_CHOICES = listOf(0, 86_400, 604_800, 2_678_400)

internal fun formatSlowmodeChoice(seconds: Int): String = when {
    seconds <= 0 -> Ex.close
    seconds < 60 -> ExGroup.s(seconds)
    seconds < 3600 -> ExGroup.min(seconds / 60)
    else -> ExGroup.hr(seconds / 3600)
}

internal fun formatHistoryTtlChoice(seconds: Int): String = when (seconds) {
    0 -> Ex.close
    86_400 -> ExGroup.n1Day
    604_800 -> ExSettings.n1Week
    2_678_400 -> ExSettings.n1Month
    else -> ExSettings.days(seconds / 86_400)
}

/** Public usernames: 5–32 chars, letter first, letters/digits/underscore, no trailing / double underscore. */
internal fun validatePublicUsername(raw: String): String? {
    val name = raw.trim().removePrefix("@")
    if (name.isEmpty()) return null // empty = make private
    if (name.length < 5) return ExGroup.usernameMustBeAtLeast5
    if (name.length > 32) return ExGroup.usernameCanBeAtMost32
    if (!name[0].isLetter() || name[0].code > 127) return ExGroup.usernameMustStartWithALetter
    if (!name.all { (it.isLetterOrDigit() && it.code < 128) || it == '_' }) return ExGroup.onlyEnglishLettersDigitsAndUnderscores
    if (name.endsWith("_") || name.contains("__")) return ExGroup.usernameCannotEndWithAnUnderscore
    return null
}

internal data class PollDraftInput(
    val question: String,
    val options: List<String>,
    val anonymous: Boolean = true,
    val multipleChoice: Boolean = false,
    val quiz: Boolean = false,
    val correctIndex: Int = -1,
    val solution: String = ""
)

internal fun compactPollOptions(options: List<String>, correctIndex: Int): Pair<List<String>, Int> {
    val compacted = ArrayList<String>(options.size)
    var remapped = -1
    options.forEachIndexed { idx, raw ->
        val trimmed = raw.trim()
        if (trimmed.isNotEmpty()) {
            if (idx == correctIndex) remapped = compacted.size
            compacted.add(trimmed)
        }
    }
    return compacted to remapped
}

/** Returns an error message, or null when the poll can be sent. */
internal fun validatePollDraft(draft: PollDraftInput): String? {
    val (options, mappedCorrect) = compactPollOptions(draft.options, draft.correctIndex)
    return when {
        draft.question.isBlank() -> ExGroup.enterAPollQuestion
        draft.question.trim().length > 255 -> ExGroup.questionCanBeAtMost255
        options.size < 2 -> ExGroup.atLeast2OptionsAreRequired
        options.size > 12 -> ExGroup.atMost12Options
        options.any { it.length > 100 } -> ExGroup.eachOptionCanBeAtMost
        options.distinct().size != options.size -> ExGroup.optionsCannotBeDuplicated
        draft.quiz && draft.multipleChoice -> ExGroup.quizModeAllowsOnlyOneAnswer
        draft.quiz && mappedCorrect !in options.indices -> ExGroup.pleaseSelectTheCorrectAnswerFor
        draft.solution.length > 200 -> ExGroup.explanationCanBeAtMost200
        else -> null
    }
}

internal fun buildInputMediaPoll(
    draft: PollDraftInput,
    pollId: Long = Utilities.random.nextLong()
): TLRPC.TL_inputMediaPoll {
    val (options, mappedCorrect) = compactPollOptions(draft.options, draft.correctIndex)
    val poll = TLRPC.TL_poll().apply {
        id = pollId
        question = TLRPC.TL_textWithEntities().apply { text = draft.question.trim() }
        public_voters = !draft.anonymous
        multiple_choice = draft.multipleChoice && !draft.quiz
        quiz = draft.quiz
        options.forEach { opt -> answers.add(TLRPC.TL_inputPollAnswer().apply { text = TLRPC.TL_textWithEntities().apply { this.text = opt } }) }
    }
    return TLRPC.TL_inputMediaPoll().apply {
        this.poll = poll
        if (draft.quiz && mappedCorrect in options.indices) {
            correct_answers.add(mappedCorrect)
            flags = flags or 1
            if (draft.solution.isNotBlank()) {
                solution = draft.solution.trim()
                flags = flags or 2
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// RPC helpers
// ---------------------------------------------------------------------------------------------

internal suspend fun adminRpc(slot: Int, req: TLObject): TLObject {
    val res = sendExpressiveRpc(slot, req)
    when (res) {
        is TLRPC.Updates -> MessagesController.getInstance(slot).processUpdates(res, false)
        is TLRPC.TL_messages_invitedUsers -> res.updates?.let { MessagesController.getInstance(slot).processUpdates(it, false) }
    }
    return res
}

/** Decodes, EXIF-rotates and scales a picked image into an 800px avatar PhotoSize saved in the cache dir. */
internal fun prepareAvatarPhotoSize(context: android.content.Context, uri: android.net.Uri): TLRPC.PhotoSize {
    val resolver = context.contentResolver
    val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
    resolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, bounds) }
    val sample = maxOf(1, maxOf(bounds.outWidth, bounds.outHeight) / 1024)
    val raw = resolver.openInputStream(uri)?.use {
        android.graphics.BitmapFactory.decodeStream(it, null, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
    } ?: error(ExGroup.couldnTDecodeSelectedImage)
    val orientation = runCatching { resolver.openInputStream(uri)?.use { AndroidUtilities.getImageOrientation(it) } }.getOrNull()
    val decoded = applyExifOrientation(raw, orientation?.first ?: 0, orientation?.second ?: 0)
    try {
        return ImageLoader.scaleAndSaveImage(decoded, 800f, 800f, 80, false, 320, 320) ?: error(ExGroup.failedToResizeAndSavePhoto)
    } finally {
        if (decoded !== raw) raw.recycle()
        decoded.recycle()
    }
}

/** P2-B4: uploads [photoSize] and sets it as the chat photo (channels.editPhoto / messages.editChatPhoto). */
internal suspend fun uploadChatAvatar(slot: Int, chatId: Long, photoSize: TLRPC.PhotoSize) {
    val loader = FileLoader.getInstance(slot)
    val path = loader.getPathToAttach(photoSize.location, true).absolutePath
    val inputFile = kotlinx.coroutines.suspendCancellableCoroutine<TLRPC.InputFile?> { cont ->
        AndroidUtilities.runOnUIThread { loader.uploadFile(path) { file -> if (cont.isActive) cont.resume(file) {} } }
    } ?: error(ExGroup.failedToUploadPhoto)
    val controller = MessagesController.getInstance(slot)
    val photo = TLRPC.TL_inputChatUploadedPhoto().apply { file = inputFile; flags = flags or 1 }
    if (ChatObject.isChannel(chatId, slot)) {
        adminRpc(slot, TLRPC.TL_channels_editPhoto().apply { channel = controller.getInputChannel(chatId); this.photo = photo })
    } else {
        adminRpc(slot, TLRPC.TL_messages_editChatPhoto().apply { chat_id = chatId; this.photo = photo })
    }
    NotificationCenter.getInstance(slot).postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_AVATAR)
    NotificationCenter.getInstance(slot).postNotificationName(NotificationCenter.reloadDialogPhotos)
}

internal fun refreshChat(slot: Int, chatId: Long) {
    runCatching { MessagesController.getInstance(slot).loadFullChat(chatId, 0, true) }
    NotificationCenter.getInstance(slot).postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_CHAT)
}

// ---------------------------------------------------------------------------------------------
// Settings panel: title / about / username / slow mode / auto-delete / default rights / delete
// ---------------------------------------------------------------------------------------------

@Composable
internal fun GroupSettingsPanel(selection: ChatSelection, task: PageTask, onDeleted: () -> Unit, modifier: Modifier = Modifier) {
    val slot = selection.account.slot
    val controller = MessagesController.getInstance(slot)
    val chatId = -selection.dialogId
    var revision by remember { mutableIntStateOf(0) }
    DisposableEffect(slot, chatId) {
        runCatching { controller.loadFullChat(chatId, 0, true) }
        val nc = NotificationCenter.getInstance(slot)
        val obs = NotificationCenter.NotificationCenterDelegate { id, _, args ->
            if (id == NotificationCenter.chatInfoDidLoad) {
                val loadedFull = args.firstOrNull() as? TLRPC.ChatFull
                if (loadedFull == null || loadedFull.id == chatId) revision++
            } else if (isInterfaceUpdate(id, args, PEER_INFO_UPDATE_MASK or MessagesController.UPDATE_MASK_CHAT_MEMBERS)) {
                revision++
            }
        }
        nc.addObserver(obs, NotificationCenter.chatInfoDidLoad)
        nc.addObserver(obs, NotificationCenter.updateInterfaces)
        onDispose {
            nc.removeObserver(obs, NotificationCenter.chatInfoDidLoad)
            nc.removeObserver(obs, NotificationCenter.updateInterfaces)
        }
    }
    val chat = remember(revision) { controller.getChat(chatId) }
    val full = remember(revision) { controller.getChatFull(chatId) }
    var title by remember(chat?.id) { mutableStateOf(chat?.title.orEmpty()) }
    var about by remember(chat?.id) { mutableStateOf(full?.about.orEmpty()) }
    var syncedAbout by remember(chat?.id) { mutableStateOf(full?.about.orEmpty()) }
    LaunchedEffect(full?.about) {
        val loaded = full?.about.orEmpty()
        if (about == syncedAbout && loaded != syncedAbout) {
            about = loaded
            syncedAbout = loaded
        } else if (about.isEmpty() && loaded.isNotEmpty() && syncedAbout.isEmpty()) {
            about = loaded
            syncedAbout = loaded
        }
    }
    var username by remember(chat?.id) { mutableStateOf(chat?.username.orEmpty()) }
    var deleting by remember { mutableStateOf(false) }
    if (chat == null) {
        PageNote(ExGroup.groupInfoIsnTLoadedYet, modifier)
        return
    }
    val busy = task.busy
    val isChannel = ChatObject.isChannel(chat)
    val canChangeInfo = ChatObject.canChangeChatInfo(chat)
    val isCreator = chat.creator
    // What was changed is there to see afterwards.
    fun save(done: String? = null, block: suspend () -> Unit) = task.run(ExGroup.couldnTSave) {
        block()
        refreshChat(slot, chatId)
        revision++
        done
    }
    val canSlow = isChannel && chat.megagroup && ChatObject.canBlockUsers(chat)
    val canExpire = canChangeInfo || ChatObject.canUserDoAdminAction(chat, ChatObject.ACTION_DELETE_MESSAGES)
    val canLimit = !(isChannel && !chat.megagroup) && ChatObject.canBlockUsers(chat)
    Column(modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = PAGE_EDGE, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!canChangeInfo && !canSlow && !canExpire && !canLimit) PageNote(ExGroup.youDonTHavePermissionTo3)
        // There is something to save once something was changed.
        fun tick(label: String, changed: Boolean, action: () -> Unit): (@Composable () -> Unit)? = if (!changed) null else ({
            IconButton(onClick = action, enabled = !busy) { Icon(ExpressiveIcons.Check, contentDescription = label, tint = MaterialTheme.colorScheme.primary) }
        })
        if (canChangeInfo) SettingsCard(null) {
            val pickImage = LocalImageUriPicker.current
            if (pickImage != null) {
                val appContext = LocalContext.current.applicationContext
                FilledTonalButton(enabled = !busy, shape = RoundedCornerShape(16.dp), onClick = {
                    save(ExGroup.photoUpdated) {
                        val uri = pickImage() ?: throw CancellationException(ExGroup.noImageSelected)
                        val size = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { prepareAvatarPhotoSize(appContext, uri) }
                        uploadChatAvatar(slot, chatId, size)
                    }
                }) { Text(ExProfile.changePhoto) }
            }
            OutlinedTextField(title, { title = it.take(128) }, label = { Text(ExGroup.name) }, singleLine = true, enabled = !busy, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp),
                trailingIcon = tick(ExGroup.saveName, title.isNotBlank() && title != chat.title) {
                    save {
                        if (isChannel) adminRpc(slot, TLRPC.TL_channels_editTitle().apply { channel = controller.getInputChannel(chatId); this.title = title.trim() })
                        else adminRpc(slot, TLRPC.TL_messages_editChatTitle().apply { chat_id = chatId; this.title = title.trim() })
                    }
                })
            OutlinedTextField(about, { about = it.take(255) }, label = { Text(ExProfile.bio) }, enabled = !busy, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp),
                trailingIcon = tick(ExGroup.saveBio, about != full?.about.orEmpty()) {
                    save { adminRpc(slot, TLRPC.TL_messages_editChatAbout().apply { peer = controller.getInputPeer(selection.dialogId); this.about = about.trim() }) }
                })
            if (isChannel && isCreator) {
                val usernameError = validatePublicUsername(username)
                OutlinedTextField(
                    username, { username = it.take(32) }, label = { Text(ExGroup.publicUsernameLeaveEmptyForPrivate) }, singleLine = true, shape = RoundedCornerShape(16.dp),
                    isError = usernameError != null, supportingText = usernameError?.let { { Text(it) } },
                    enabled = !busy, modifier = Modifier.fillMaxWidth(),
                    trailingIcon = tick(ExGroup.saveUsername, usernameError == null && username.removePrefix("@") != chat.username.orEmpty()) {
                        save {
                            val res = sendExpressiveRpc(slot, TLRPC.TL_channels_updateUsername().apply {
                                channel = controller.getInputChannel(chatId)
                                this.username = username.trim().removePrefix("@")
                            })
                            check(res is TLRPC.TL_boolTrue) { ExGroup.serverRejectedThisUsername }
                            chat.username = username.trim().removePrefix("@")
                            controller.putChat(chat, false)
                        }
                    }
                )
            }
        }
        if (canSlow || canExpire) SettingsCard(null) {
            if (canSlow) SettingsChoices(ExGroup.slowMode) {
                val current = full?.slowmode_seconds ?: 0
                SLOWMODE_CHOICES.forEach { sec ->
                    FilterChip(
                        selected = current == sec,
                        enabled = !busy,
                        onClick = { if (current != sec) save { adminRpc(slot, TLRPC.TL_channels_toggleSlowMode().apply { channel = controller.getInputChannel(chatId); seconds = sec }) } },
                        label = { Text(formatSlowmodeChoice(sec)) }
                    )
                }
            }
            if (canExpire) SettingsChoices(ExGroup.autoDeleteMessages) {
                val current = full?.ttl_period ?: 0
                HISTORY_TTL_CHOICES.forEach { period ->
                    FilterChip(
                        selected = current == period,
                        enabled = !busy,
                        onClick = { if (current != period) save { adminRpc(slot, TLRPC.TL_messages_setHistoryTTL().apply { peer = controller.getInputPeer(selection.dialogId); this.period = period }) } },
                        label = { Text(formatHistoryTtlChoice(period)) }
                    )
                }
            }
        }
        if (canLimit) {
            SettingsCard(ExGroup.defaultMemberPermissions) {
                val current = chat.default_banned_rights ?: TLRPC.TL_chatBannedRights()
                val toggles = listOf<Triple<String, (TLRPC.TL_chatBannedRights) -> Boolean, (TLRPC.TL_chatBannedRights, Boolean) -> Unit>>(
                    Triple(ExGroup.sendMessages, { it.send_messages || it.send_plain }, { r, v -> r.send_messages = v; r.send_plain = v }),
                    Triple(ExGroup.sendMedia, { it.send_media }, { r, v -> r.send_media = v; r.send_photos = v; r.send_videos = v; r.send_docs = v; r.send_audios = v; r.send_voices = v; r.send_roundvideos = v }),
                    Triple(ExGroup.stickersGifs, { it.send_stickers }, { r, v -> r.send_stickers = v; r.send_gifs = v; r.send_games = v; r.send_inline = v }),
                    Triple(ExChat.poll, { it.send_polls }, { r, v -> r.send_polls = v }),
                    Triple(ExGroup.webPreview, { it.embed_links }, { r, v -> r.embed_links = v }),
                    Triple(ExGroup.inviteMembers, { it.invite_users }, { r, v -> r.invite_users = v }),
                    Triple(ExGroup.pin, { it.pin_messages }, { r, v -> r.pin_messages = v }),
                    Triple(ExGroup.editGroupInfo, { it.change_info }, { r, v -> r.change_info = v })
                )
                toggles.forEach { (label, get, set) ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(label, Modifier.weight(1f))
                        Switch(
                            checked = !get(current),
                            enabled = !busy,
                            onCheckedChange = { allowed ->
                                val next = TLRPC.TL_chatBannedRights.clone(current).apply {
                                    until_date = 0
                                }
                                set(next, !allowed)
                                save {
                                    adminRpc(slot, TLRPC.TL_messages_editChatDefaultBannedRights().apply { peer = controller.getInputPeer(selection.dialogId); banned_rights = next })
                                    chat.default_banned_rights = next
                                    controller.putChat(chat, false)
                                }
                            }
                        )
                    }
                }
            }
        }
        if (isCreator) {
            OutlinedButton(
                enabled = !busy,
                onClick = { deleting = true },
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth()
            ) { Text(if (isChannel && !chat.megagroup) ExGroup.dissolveChannel else ExGroup.dissolveGroup) }
        }
    }
    if (deleting) AskDialog(
        title = ExGroup.dissolve2(chat.title),
        action = ExGroup.dissolve,
        onAction = {
            deleting = false
            task.run(ExGroup.couldnTDissolveGroup) {
                if (isChannel) adminRpc(slot, TLRPC.TL_channels_deleteChannel().apply { channel = controller.getInputChannel(chatId) })
                else sendExpressiveRpc(slot, TLRPC.TL_messages_deleteChat().apply { chat_id = chatId })
                controller.deleteDialog(selection.dialogId, 0)
                clearDialogCopies(selection.account, selection.dialogId)
                onDeleted()
                null
            }
        },
        onDismiss = { deleting = false },
        dangerous = true
    ) { Text(ExGroup.allMembersWillBeRemovedAnd) }
}

/**
 * Applies the rights that the dialog for an admin lists on top of [base]. Anything it does not list (anonymous, stories, ranks,
 * direct messages…) stays, so editing an admin here never takes away what another client granted.
 */
internal fun applyListedAdminRights(
    base: TLRPC.TL_chatAdminRights,
    broadcast: Boolean,
    granted: (String) -> Boolean
): TLRPC.TL_chatAdminRights = base.apply {
    change_info = granted(ExGroup.editGroupInfo)
    delete_messages = granted(ExGroup.deleteMessages)
    ban_users = granted(ExGroup.banUsers)
    invite_users = granted(ExGroup.inviteMembers)
    pin_messages = granted(ExGroup.pin)
    manage_call = granted(ExGroup.manageVoiceChats)
    add_admins = granted(ExGroup.addAdministrator)
    manage_topics = granted(ExGroup.manageTopics)
    if (broadcast) {
        post_messages = granted(ExGroup.postMessagesChannel)
        edit_messages = granted(ExGroup.editMessagesChannel)
    }
    other = true
}

// ---------------------------------------------------------------------------------------------
// Poll composer (chat "+" panel)
// ---------------------------------------------------------------------------------------------

internal fun checkPollSubmission(business: ChatBusiness?, destination: String?, confirmTarget: (() -> String)?) {
    val sender = business ?: throw NotSubmitted(ExGroup.reopenTheChatToSendA)
    sender.requireSendPermission(MediaKind.Poll)
    if (destination != confirmTarget?.invoke()) throw NotSubmitted(ExMedia.sendAsIdentityChangedPleaseCheck)
}

@Composable
internal fun CreatePollDialog(
    key: ChatKey, replyToId: Int, confirmTarget: (() -> String)?, onSent: (String) -> Unit, onDismiss: () -> Unit,
    business: ChatBusiness
) {
    if (key.dialogId >= 0 || isSecretDialog(key.dialogId)) return
    key(key) { PollEditor(key, replyToId, confirmTarget, onSent, onDismiss, business) }
}

@Composable
private fun PollEditor(
    key: ChatKey, replyToId: Int, confirmTarget: (() -> String)?, onSent: (String) -> Unit, onDismiss: () -> Unit,
    business: ChatBusiness
) {
    val slot = key.account.slot
    val controller = MessagesController.getInstance(slot)
    val scope = rememberCoroutineScope()
    var question by remember { mutableStateOf("") }
    val options = remember { mutableStateListOf("", "") }
    var anonymous by remember { mutableStateOf(true) }
    var multiple by remember { mutableStateOf(false) }
    var quiz by remember { mutableStateOf(false) }
    var correct by remember { mutableIntStateOf(-1) }
    var solution by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var err by remember { mutableStateOf<String?>(null) }
    val isBroadcast = remember { key.dialogId < 0 && controller.getChat(-key.dialogId)?.let { ChatObject.isChannelAndNotMegaGroup(it) } == true }
    var review by remember(key, replyToId) { mutableStateOf<Pair<PollDraftInput, String>?>(null) }
    val permissions = business.permissionState
    fun submit(draft: PollDraftInput, destination: String?) {
        if (busy) return
        err = null
        busy = true
        scope.launch {
            try {
                checkPollSubmission(business, destination, confirmTarget)
                val sender = key.outgoingIdentity()
                val peer = controller.getInputPeer(key.dialogId) ?: error(ExChat.chatPeerIsNotLoadedYet)
                adminRpc(slot, TLRPC.TL_messages_sendMedia().apply {
                    this.peer = peer
                    if (sender != null) { send_as = sender; flags = flags or TLObject.FLAG_13 }
                    media = buildInputMediaPoll(draft)
                    message = ""
                    random_id = Utilities.random.nextLong()
                    buildAssistReplyTo(replyToId, key.topicId, key.isCommentThread)?.let {
                        reply_to = it
                        flags = flags or 1
                    }
                })
                onSent(if (quiz) ExGroup.quizCreated else ExGroup.pollCreated)
            } catch (c: CancellationException) { throw c }
            catch (e: NotSubmitted) {
                err = e.message.takeIf { permissions?.sendRestriction() == null && business.mediaPermission(MediaKind.Poll) == null }
            }
            catch (e: Exception) { err = failureText(e, ExGroup.failedToSendPoll) }
            finally { busy = false }
        }
    }
    // A fast refresh can finish between frames. Controller rights themselves are not Compose state.
    @Suppress("UNUSED_EXPRESSION")
    permissions?.revision
    val verification = permissions?.sendRestriction()
    val permissionNotice = verification ?: business.mediaPermission(MediaKind.Poll)
    val status: @Composable () -> Unit = {
        (permissionNotice ?: err)?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        if (permissionNotice != null && permissions != null && !permissions.loading && !permissions.waitingForConnection &&
            (permissions.error != null || verification == null)) {
            // Keep the check owned by the chat, even if the user returns to editing or closes the dialog.
            TextButton(enabled = !busy, onClick = { err = null; permissions.requestRefresh() }) { Text(ExGroup.retryLoadingPermissions) }
        }
    }
    val confirmation = review
    if (confirmation != null) {
        val (draft, destination) = confirmation
        fun edit() {
            if (!busy) { review = null; err = null }
        }
        AskDialog(ExGroup.sendThisPoll, if (busy) ExGroup.sending else Ex.send, { submit(draft, destination) }, ::edit, enabled = !busy && permissionNotice == null) {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                status()
                Text(destination)
                Text(draft.question)
                draft.options.filter { it.isNotBlank() }.forEach { Text("• ${it}") }
            }
        }
    } else {
        fun send() {
            val draft = PollDraftInput(question, options.toList(), anonymous || isBroadcast, multiple, quiz, correct, solution)
            err = validatePollDraft(draft)
            if (err != null) return
            val destination = confirmTarget?.invoke()
            if (destination == null) submit(draft, null) else review = draft to destination
        }
        AskDialog(
            title = if (quiz) ExGroup.createQuiz else Ex.createPoll,
            action = Ex.send,
            onAction = ::send,
            onDismiss = askingToLeave(question.isNotBlank() || options.any { it.isNotBlank() }) { if (!busy) onDismiss() },
            enabled = !busy && permissionNotice == null
        ) {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                status()
                OutlinedTextField(question, { question = it.take(255) }, label = { Text(ExGroup.question) })
                options.forEachIndexed { idx, value ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (quiz) RadioButton(selected = correct == idx, onClick = { correct = idx })
                        OutlinedTextField(value, { options[idx] = it.take(100) }, label = { Text(ExGroup.option(idx + 1)) }, singleLine = true, modifier = Modifier.weight(1f))
                        if (options.size > 2) TextButton(onClick = {
                            options.removeAt(idx)
                            correct = when {
                                correct == idx -> -1
                                correct > idx -> correct - 1
                                else -> correct
                            }
                        }) { Text(Ex.delete) }
                    }
                }
                if (options.size < 12) TextButton(onClick = { options.add("") }) { Text(ExGroup.addOption) }
                if (!isBroadcast) Row(verticalAlignment = Alignment.CenterVertically) { Text(ExGroup.anonymousVoting, Modifier.weight(1f)); Switch(anonymous, { anonymous = it }) }
                Row(verticalAlignment = Alignment.CenterVertically) { Text(ExGroup.allowMultipleAnswers, Modifier.weight(1f)); Switch(multiple && !quiz, { multiple = it; if (it) quiz = false }) }
                Row(verticalAlignment = Alignment.CenterVertically) { Text(ExGroup.quizMode, Modifier.weight(1f)); Switch(quiz, { quiz = it; if (it) multiple = false }) }
                if (quiz) OutlinedTextField(solution, { solution = it.take(200) }, label = { Text(ExGroup.explanationOptional) })
            }
        }
    }
}
