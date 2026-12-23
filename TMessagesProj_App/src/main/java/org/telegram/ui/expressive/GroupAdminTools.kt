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
    seconds <= 0 -> "关闭"
    seconds < 60 -> "${seconds}秒"
    seconds < 3600 -> "${seconds / 60}分钟"
    else -> "${seconds / 3600}小时"
}

internal fun formatHistoryTtlChoice(seconds: Int): String = when (seconds) {
    0 -> "关闭"
    86_400 -> "1 天"
    604_800 -> "1 周"
    2_678_400 -> "1 个月"
    else -> "${seconds / 86_400} 天"
}

/** Public usernames: 5–32 chars, letter first, letters/digits/underscore, no trailing / double underscore. */
internal fun validatePublicUsername(raw: String): String? {
    val name = raw.trim().removePrefix("@")
    if (name.isEmpty()) return null // empty = make private
    if (name.length < 5) return "用户名至少 5 个字符。"
    if (name.length > 32) return "用户名最多 32 个字符。"
    if (!name[0].isLetter() || name[0].code > 127) return "用户名必须以英文字母开头。"
    if (!name.all { (it.isLetterOrDigit() && it.code < 128) || it == '_' }) return "只能包含英文字母、数字和下划线。"
    if (name.endsWith("_") || name.contains("__")) return "用户名不能以下划线结尾或包含连续下划线。"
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
        draft.question.isBlank() -> "请输入投票问题。"
        draft.question.trim().length > 255 -> "问题最多 255 个字符。"
        options.size < 2 -> "至少需要 2 个选项。"
        options.size > 12 -> "最多 12 个选项。"
        options.any { it.length > 100 } -> "每个选项最多 100 个字符。"
        options.distinct().size != options.size -> "选项不能重复。"
        draft.quiz && draft.multipleChoice -> "测验模式只能单选。"
        draft.quiz && mappedCorrect !in options.indices -> "请为测验选择正确答案。"
        draft.solution.length > 200 -> "解析最多 200 个字符。"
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
    } ?: error("无法解码所选图片。")
    val orientation = runCatching { resolver.openInputStream(uri)?.use { AndroidUtilities.getImageOrientation(it) } }.getOrNull()
    val decoded = applyExifOrientation(raw, orientation?.first ?: 0, orientation?.second ?: 0)
    try {
        return ImageLoader.scaleAndSaveImage(decoded, 800f, 800f, 80, false, 320, 320) ?: error("头像缩放保存失败。")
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
    } ?: error("头像上传失败。")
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
        PageNote("群组资料还没有加载出来。", modifier)
        return
    }
    val busy = task.busy
    val isChannel = ChatObject.isChannel(chat)
    val canChangeInfo = ChatObject.canChangeChatInfo(chat)
    val isCreator = chat.creator
    // What was changed is there to see afterwards.
    fun save(done: String? = null, block: suspend () -> Unit) = task.run("没有保存成功") {
        block()
        refreshChat(slot, chatId)
        revision++
        done
    }
    val canSlow = isChannel && chat.megagroup && ChatObject.canBlockUsers(chat)
    val canExpire = canChangeInfo || ChatObject.canUserDoAdminAction(chat, ChatObject.ACTION_DELETE_MESSAGES)
    val canLimit = !(isChannel && !chat.megagroup) && ChatObject.canBlockUsers(chat)
    Column(modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = PAGE_EDGE, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!canChangeInfo && !canSlow && !canExpire && !canLimit) PageNote("你没有修改这些设置的权限。")
        // There is something to save once something was changed.
        fun tick(label: String, changed: Boolean, action: () -> Unit): (@Composable () -> Unit)? = if (!changed) null else ({
            IconButton(onClick = action, enabled = !busy) { Icon(ExpressiveIcons.Check, contentDescription = label, tint = MaterialTheme.colorScheme.primary) }
        })
        if (canChangeInfo) SettingsCard(null) {
            val pickImage = LocalImageUriPicker.current
            if (pickImage != null) {
                val appContext = LocalContext.current.applicationContext
                FilledTonalButton(enabled = !busy, shape = RoundedCornerShape(16.dp), onClick = {
                    save("已更换头像") {
                        val uri = pickImage() ?: throw CancellationException("未选择图片")
                        val size = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { prepareAvatarPhotoSize(appContext, uri) }
                        uploadChatAvatar(slot, chatId, size)
                    }
                }) { Text("更换头像") }
            }
            OutlinedTextField(title, { title = it.take(128) }, label = { Text("名称") }, singleLine = true, enabled = !busy, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp),
                trailingIcon = tick("保存名称", title.isNotBlank() && title != chat.title) {
                    save {
                        if (isChannel) adminRpc(slot, TLRPC.TL_channels_editTitle().apply { channel = controller.getInputChannel(chatId); this.title = title.trim() })
                        else adminRpc(slot, TLRPC.TL_messages_editChatTitle().apply { chat_id = chatId; this.title = title.trim() })
                    }
                })
            OutlinedTextField(about, { about = it.take(255) }, label = { Text("简介") }, enabled = !busy, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp),
                trailingIcon = tick("保存简介", about != full?.about.orEmpty()) {
                    save { adminRpc(slot, TLRPC.TL_messages_editChatAbout().apply { peer = controller.getInputPeer(selection.dialogId); this.about = about.trim() }) }
                })
            if (isChannel && isCreator) {
                val usernameError = validatePublicUsername(username)
                OutlinedTextField(
                    username, { username = it.take(32) }, label = { Text("公开用户名（留空就是私有）") }, singleLine = true, shape = RoundedCornerShape(16.dp),
                    isError = usernameError != null, supportingText = usernameError?.let { { Text(it) } },
                    enabled = !busy, modifier = Modifier.fillMaxWidth(),
                    trailingIcon = tick("保存用户名", usernameError == null && username.removePrefix("@") != chat.username.orEmpty()) {
                        save {
                            val res = sendExpressiveRpc(slot, TLRPC.TL_channels_updateUsername().apply {
                                channel = controller.getInputChannel(chatId)
                                this.username = username.trim().removePrefix("@")
                            })
                            check(res is TLRPC.TL_boolTrue) { "服务器拒绝了该用户名。" }
                            chat.username = username.trim().removePrefix("@")
                            controller.putChat(chat, false)
                        }
                    }
                )
            }
        }
        if (canSlow || canExpire) SettingsCard(null) {
            if (canSlow) SettingsChoices("慢速模式") {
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
            if (canExpire) SettingsChoices("消息自动删除") {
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
            SettingsCard("成员默认权限") {
                val current = chat.default_banned_rights ?: TLRPC.TL_chatBannedRights()
                val toggles = listOf<Triple<String, (TLRPC.TL_chatBannedRights) -> Boolean, (TLRPC.TL_chatBannedRights, Boolean) -> Unit>>(
                    Triple("发送消息", { it.send_messages || it.send_plain }, { r, v -> r.send_messages = v; r.send_plain = v }),
                    Triple("发送媒体", { it.send_media }, { r, v -> r.send_media = v; r.send_photos = v; r.send_videos = v; r.send_docs = v; r.send_audios = v; r.send_voices = v; r.send_roundvideos = v }),
                    Triple("贴纸与 GIF", { it.send_stickers }, { r, v -> r.send_stickers = v; r.send_gifs = v; r.send_games = v; r.send_inline = v }),
                    Triple("投票", { it.send_polls }, { r, v -> r.send_polls = v }),
                    Triple("网页预览", { it.embed_links }, { r, v -> r.embed_links = v }),
                    Triple("邀请成员", { it.invite_users }, { r, v -> r.invite_users = v }),
                    Triple("置顶消息", { it.pin_messages }, { r, v -> r.pin_messages = v }),
                    Triple("修改群信息", { it.change_info }, { r, v -> r.change_info = v })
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
            ) { Text(if (isChannel && !chat.megagroup) "解散频道" else "解散群组") }
        }
    }
    if (deleting) AskDialog(
        title = "解散「${chat.title}」？",
        action = "解散",
        onAction = {
            deleting = false
            task.run("没有解散成功") {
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
    ) { Text("所有成员都会被移出，全部消息永久删除，不能恢复。") }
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
    change_info = granted("修改群信息")
    delete_messages = granted("删除消息")
    ban_users = granted("封禁用户")
    invite_users = granted("邀请成员")
    pin_messages = granted("置顶消息")
    manage_call = granted("管理语音聊天")
    add_admins = granted("添加管理员")
    manage_topics = granted("管理话题")
    if (broadcast) {
        post_messages = granted("发布消息（频道）")
        edit_messages = granted("编辑消息（频道）")
    }
    other = true
}

// ---------------------------------------------------------------------------------------------
// Poll composer (chat "+" panel)
// ---------------------------------------------------------------------------------------------

internal fun checkPollSubmission(business: ChatBusiness?, destination: String?, confirmTarget: (() -> String)?) {
    val sender = business ?: throw NotSubmitted("请重新打开会话后发送投票。")
    sender.requireSendPermission(MediaKind.Poll)
    if (destination != confirmTarget?.invoke()) throw NotSubmitted("发言身份已变化，请重新核对。")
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
                val peer = controller.getInputPeer(key.dialogId) ?: error("会话地址尚未加载。")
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
                onSent(if (quiz) "已发起测验" else "已发起投票")
            } catch (c: CancellationException) { throw c }
            catch (e: NotSubmitted) {
                err = e.message.takeIf { permissions?.sendRestriction() == null && business.mediaPermission(MediaKind.Poll) == null }
            }
            catch (e: Exception) { err = failureText(e, "发送投票失败") }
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
            TextButton(enabled = !busy, onClick = { err = null; permissions.requestRefresh() }) { Text("重试加载权限") }
        }
    }
    val confirmation = review
    if (confirmation != null) {
        val (draft, destination) = confirmation
        fun edit() {
            if (!busy) { review = null; err = null }
        }
        AskDialog("发送这个投票？", if (busy) "发送中…" else Ex.send, { submit(draft, destination) }, ::edit, enabled = !busy && permissionNotice == null) {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                status()
                Text(destination)
                Text(draft.question)
                draft.options.filter { it.isNotBlank() }.forEach { Text("• $it") }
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
            title = if (quiz) "发起测验" else "发起投票",
            action = Ex.send,
            onAction = ::send,
            onDismiss = askingToLeave(question.isNotBlank() || options.any { it.isNotBlank() }) { if (!busy) onDismiss() },
            enabled = !busy && permissionNotice == null
        ) {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                status()
                OutlinedTextField(question, { question = it.take(255) }, label = { Text("问题") })
                options.forEachIndexed { idx, value ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (quiz) RadioButton(selected = correct == idx, onClick = { correct = idx })
                        OutlinedTextField(value, { options[idx] = it.take(100) }, label = { Text("选项 ${idx + 1}") }, singleLine = true, modifier = Modifier.weight(1f))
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
                if (options.size < 12) TextButton(onClick = { options.add("") }) { Text("添加选项") }
                if (!isBroadcast) Row(verticalAlignment = Alignment.CenterVertically) { Text("匿名投票", Modifier.weight(1f)); Switch(anonymous, { anonymous = it }) }
                Row(verticalAlignment = Alignment.CenterVertically) { Text("允许多选", Modifier.weight(1f)); Switch(multiple && !quiz, { multiple = it; if (it) quiz = false }) }
                Row(verticalAlignment = Alignment.CenterVertically) { Text("测验模式", Modifier.weight(1f)); Switch(quiz, { quiz = it; if (it) multiple = false }) }
                if (quiz) OutlinedTextField(solution, { solution = it.take(200) }, label = { Text("答案解析（可选）") })
            }
        }
    }
}
