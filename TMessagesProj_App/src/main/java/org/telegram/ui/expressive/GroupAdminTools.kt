package org.telegram.ui.expressive

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import org.telegram.messenger.*
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_forum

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

private suspend fun adminRpc(slot: Int, req: TLObject): TLObject {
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

private fun refreshChat(slot: Int, chatId: Long) {
    runCatching { MessagesController.getInstance(slot).loadFullChat(chatId, 0, true) }
    NotificationCenter.getInstance(slot).postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_CHAT)
}

// ---------------------------------------------------------------------------------------------
// Settings panel: title / about / username / slow mode / auto-delete / default rights / delete
// ---------------------------------------------------------------------------------------------

@Composable
internal fun GroupSettingsPanel(selection: ChatSelection, onDeleted: () -> Unit, modifier: Modifier = Modifier) {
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
    val scope = rememberCoroutineScope()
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
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var deleteConfirm by remember { mutableStateOf(false) }
    if (chat == null) {
        Text("群组资料尚未加载。", modifier.padding(16.dp))
        return
    }
    val isChannel = ChatObject.isChannel(chat)
    val canChangeInfo = ChatObject.canChangeChatInfo(chat)
    val isCreator = chat.creator
    fun run(label: String, block: suspend () -> Unit) {
        busy = true
        message = null
        scope.launch {
            try {
                block()
                message = "$label 成功"
                refreshChat(slot, chatId)
                revision++
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                message = formatExpressiveRpcError(e, "$label 失败")
            } finally {
                busy = false
            }
        }
    }
    Column(modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        message?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary) }
        if (!canChangeInfo) {
            Text("当前角色无权修改群组资料。", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        // There is something to save once something was changed.
        fun save(label: String, changed: Boolean, action: () -> Unit): (@Composable () -> Unit)? = if (!changed) null else ({
            IconButton(onClick = action, enabled = !busy) { Icon(ExpressiveIcons.Check, contentDescription = label, tint = MaterialTheme.colorScheme.primary) }
        })
        SettingsCard(null) {
            val pickImage = LocalImageUriPicker.current
            if (pickImage != null) {
                val appContext = LocalContext.current.applicationContext
                FilledTonalButton(enabled = canChangeInfo && !busy, onClick = {
                    run("更换头像") {
                        val uri = pickImage() ?: throw CancellationException("未选择图片")
                        val size = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { prepareAvatarPhotoSize(appContext, uri) }
                        uploadChatAvatar(slot, chatId, size)
                    }
                }) { Text("更换群头像") }
            }
            OutlinedTextField(title, { title = it.take(128) }, label = { Text("名称") }, singleLine = true, enabled = canChangeInfo && !busy, modifier = Modifier.fillMaxWidth(),
                trailingIcon = save("保存名称", canChangeInfo && title.isNotBlank() && title != chat.title) {
                    run("修改名称") {
                        if (isChannel) adminRpc(slot, TLRPC.TL_channels_editTitle().apply { channel = controller.getInputChannel(chatId); this.title = title.trim() })
                        else adminRpc(slot, TLRPC.TL_messages_editChatTitle().apply { chat_id = chatId; this.title = title.trim() })
                    }
                })
            OutlinedTextField(about, { about = it.take(255) }, label = { Text("简介") }, enabled = canChangeInfo && !busy, modifier = Modifier.fillMaxWidth(),
                trailingIcon = save("保存简介", canChangeInfo && about != full?.about.orEmpty()) {
                    run("修改简介") { adminRpc(slot, TLRPC.TL_messages_editChatAbout().apply { peer = controller.getInputPeer(selection.dialogId); this.about = about.trim() }) }
                })
            if (isChannel && isCreator) {
                val usernameError = validatePublicUsername(username)
                OutlinedTextField(
                    username, { username = it.take(32) }, label = { Text("公开用户名（留空 = 私有）") }, singleLine = true,
                    isError = usernameError != null, supportingText = usernameError?.let { { Text(it) } },
                    enabled = !busy, modifier = Modifier.fillMaxWidth(),
                    trailingIcon = save("保存用户名", usernameError == null && username.removePrefix("@") != chat.username.orEmpty()) {
                        run("修改用户名") {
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
        val canSlow = isChannel && chat.megagroup && ChatObject.canBlockUsers(chat)
        val canExpire = canChangeInfo || ChatObject.canUserDoAdminAction(chat, ChatObject.ACTION_DELETE_MESSAGES)
        if (canSlow || canExpire) SettingsCard(null) {
            if (canSlow) SettingsChoices("慢速模式") {
                SLOWMODE_CHOICES.forEach { sec ->
                    FilterChip(
                        selected = (full?.slowmode_seconds ?: 0) == sec,
                        enabled = !busy,
                        onClick = { run("设置慢速模式") { adminRpc(slot, TLRPC.TL_channels_toggleSlowMode().apply { channel = controller.getInputChannel(chatId); seconds = sec }) } },
                        label = { Text(formatSlowmodeChoice(sec)) }
                    )
                }
            }
            if (canExpire) SettingsChoices("消息自动删除") {
                HISTORY_TTL_CHOICES.forEach { period ->
                    FilterChip(
                        selected = (full?.ttl_period ?: 0) == period,
                        enabled = !busy,
                        onClick = { run("设置自动删除") { adminRpc(slot, TLRPC.TL_messages_setHistoryTTL().apply { peer = controller.getInputPeer(selection.dialogId); this.period = period }) } },
                        label = { Text(formatHistoryTtlChoice(period)) }
                    )
                }
            }
        }
        if (!(isChannel && !chat.megagroup) && ChatObject.canBlockUsers(chat)) {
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
                                run("更新默认权限") {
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
                onClick = { deleteConfirm = true },
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                modifier = Modifier.fillMaxWidth()
            ) { Text(if (isChannel && !chat.megagroup) "解散频道" else "解散群组") }
        }
    }
    if (deleteConfirm) {
        AlertDialog(
            onDismissRequest = { if (!busy) deleteConfirm = false },
            title = { Text("确认解散？") },
            text = { Text("所有成员将被移出，全部消息永久删除，此操作不可撤销。") },
            confirmButton = {
                TextButton(enabled = !busy, onClick = {
                    busy = true
                    scope.launch {
                        try {
                            if (isChannel) adminRpc(slot, TLRPC.TL_channels_deleteChannel().apply { channel = controller.getInputChannel(chatId) })
                            else sendExpressiveRpc(slot, TLRPC.TL_messages_deleteChat().apply { chat_id = chatId })
                            controller.deleteDialog(selection.dialogId, 0)
                            clearDialogCopies(selection.account, selection.dialogId)
                            deleteConfirm = false
                            onDeleted()
                        } catch (c: CancellationException) { throw c }
                        catch (e: Exception) { message = formatExpressiveRpcError(e, "解散失败") }
                        finally { busy = false }
                    }
                }) { Text("解散", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { deleteConfirm = false }) { Text(Ex.cancel) } }
        )
    }
}

// ---------------------------------------------------------------------------------------------
// Invite links
// ---------------------------------------------------------------------------------------------

@Composable
internal fun InviteLinksPanel(selection: ChatSelection, modifier: Modifier = Modifier) {
    val slot = selection.account.slot
    val controller = MessagesController.getInstance(slot)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var links by remember { mutableStateOf<List<TLRPC.TL_chatInviteExported>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var createOpen by remember { mutableStateOf(false) }
    var editingInvite by remember { mutableStateOf<TLRPC.TL_chatInviteExported?>(null) }
    LaunchedEffect(reload) {
        loading = true
        try {
            val me = UserConfig.getInstance(slot).currentUser ?: error("账号未就绪。")
            fun invitesRequest(revokedLinks: Boolean) = TLRPC.TL_messages_getExportedChatInvites().apply {
                peer = controller.getInputPeer(selection.dialogId)
                admin_id = controller.getInputUser(me)
                revoked = revokedLinks
                limit = 50
            }
            // Active and revoked lists are independent: fetch both in one round trip.
            val (activeOrNull, revokedRes) = kotlinx.coroutines.coroutineScope {
                val active = async { sendExpressiveRpc(slot, invitesRequest(false)) as? TLRPC.TL_messages_exportedChatInvites }
                val revoked = async { runCatching { sendExpressiveRpc(slot, invitesRequest(true)) as? TLRPC.TL_messages_exportedChatInvites }.getOrNull() }
                active.await() to revoked.await()
            }
            val activeRes = activeOrNull ?: error("邀请链接格式异常。")
            controller.putUsers(activeRes.users, false)
            revokedRes?.users?.let { controller.putUsers(it, false) }
            val activeList = activeRes.invites.filterIsInstance<TLRPC.TL_chatInviteExported>()
            val revokedList = revokedRes?.invites.orEmpty().filterIsInstance<TLRPC.TL_chatInviteExported>()
            links = (activeList + revokedList).distinctBy { it.link }
        } catch (c: CancellationException) { throw c }
        catch (e: Exception) { message = formatExpressiveRpcError(e, "加载邀请链接失败") }
        finally { loading = false }
    }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton(onClick = { createOpen = true }) { Text("新建链接") }
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        message?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary) }
        LazyColumn(Modifier.fillMaxWidth().weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            items(links, key = { it.link }) { invite ->
                Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
                    // On a narrow screen the buttons go below.
                    FlowRow(Modifier.padding(start = 12.dp, end = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                        Column(Modifier.align(Alignment.CenterVertically).padding(vertical = 6.dp)) {
                            Text(invite.title?.takeIf { it.isNotBlank() } ?: invite.link, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                            Text(
                                listOfNotNull(
                                    if (invite.permanent) "主链接" else null,
                                    if (invite.revoked) "已吊销" else null,
                                    if (invite.request_needed) "需审批" else null,
                                    if (invite.usage_limit > 0) "已用 ${invite.usage}/${invite.usage_limit}" else "已用 ${invite.usage}",
                                    if (invite.expire_date > 0) "到期 ${formatDialogTime(invite.expire_date)}" else null
                                ).joinToString(" · "),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Row {
                            TextButton(onClick = { runCatching { copyTextToClipboard(context, invite.link) }; message = "已复制链接" }) { Text(Ex.copy) }
                            if (!invite.revoked && !invite.permanent) {
                                TextButton(onClick = { editingInvite = invite }) { Text(Ex.edit) }
                            }
                            if (!invite.revoked) TextButton(onClick = {
                                scope.launch {
                                    try {
                                        sendExpressiveRpc(slot, TLRPC.TL_messages_editExportedChatInvite().apply {
                                            peer = controller.getInputPeer(selection.dialogId)
                                            link = invite.link
                                            revoked = true
                                        })
                                        message = "链接已吊销"
                                        reload++
                                    } catch (c: CancellationException) { throw c }
                                    catch (e: Exception) { message = formatExpressiveRpcError(e, "吊销失败") }
                                }
                            }) { Text("吊销", color = MaterialTheme.colorScheme.error) }
                            if (invite.revoked) TextButton(onClick = {
                                scope.launch {
                                    try {
                                        sendExpressiveRpc(slot, TLRPC.TL_messages_deleteExportedChatInvite().apply {
                                            peer = controller.getInputPeer(selection.dialogId)
                                            link = invite.link
                                        })
                                        message = "已删除吊销的链接"
                                        reload++
                                    } catch (c: CancellationException) { throw c }
                                    catch (e: Exception) { message = formatExpressiveRpcError(e, "删除失败") }
                                }
                            }) { Text(Ex.delete, color = MaterialTheme.colorScheme.error) }
                        }
                    }
                }
            }
        }
    }
    editingInvite?.let { invite ->
        var linkTitle by remember(invite.link) { mutableStateOf(invite.title.orEmpty()) }
        var expireDays by remember(invite.link) { mutableIntStateOf(-1) }
        var usageLimit by remember(invite.link) { mutableStateOf(if (invite.usage_limit > 0) invite.usage_limit.toString() else "") }
        var needApproval by remember(invite.link) { mutableStateOf(invite.request_needed) }
        var busy by remember(invite.link) { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { if (!busy) editingInvite = null },
            title = { Text("编辑邀请链接") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(linkTitle, { linkTitle = it.take(32) }, label = { Text("名称（可选）") }, singleLine = true)
                    Text("有效期", style = MaterialTheme.typography.labelMedium)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(-1 to "保持不变", 0 to "永久", 1 to "1 天", 7 to "7 天", 30 to "30 天").forEach { (d, label) ->
                            FilterChip(selected = expireDays == d, onClick = { expireDays = d }, label = { Text(label) })
                        }
                    }
                    OutlinedTextField(usageLimit, { usageLimit = it.filter(Char::isDigit).take(5) }, label = { Text("人数上限（留空不限）") }, singleLine = true, enabled = !needApproval)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("需管理员审批", Modifier.weight(1f))
                        Switch(needApproval, { needApproval = it })
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = !busy, onClick = {
                    busy = true
                    scope.launch {
                        try {
                            sendExpressiveRpc(slot, TLRPC.TL_messages_editExportedChatInvite().apply {
                                peer = controller.getInputPeer(selection.dialogId)
                                link = invite.link
                                revoked = false
                                title = linkTitle.trim()
                                flags = flags or 16
                                request_needed = needApproval
                                flags = flags or 8
                                if (expireDays == 0) {
                                    expire_date = 0
                                    flags = flags or 1
                                } else if (expireDays > 0) {
                                    expire_date = org.telegram.tgnet.ConnectionsManager.getInstance(slot).currentTime + expireDays * 86_400
                                    flags = flags or 1
                                }
                                if (!needApproval) {
                                    usage_limit = usageLimit.toIntOrNull() ?: 0
                                    flags = flags or 2
                                }
                            })
                            editingInvite = null
                            message = "已更新邀请链接"
                            reload++
                        } catch (c: CancellationException) { throw c }
                        catch (e: Exception) { message = formatExpressiveRpcError(e, "编辑失败") }
                        finally { busy = false }
                    }
                }) { Text(Ex.save) }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { editingInvite = null }) { Text(Ex.cancel) } }
        )
    }
    if (createOpen) {
        var linkTitle by remember { mutableStateOf("") }
        var expireDays by remember { mutableIntStateOf(0) }
        var usageLimit by remember { mutableStateOf("") }
        var needApproval by remember { mutableStateOf(false) }
        var busy by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { if (!busy) createOpen = false },
            title = { Text("新建邀请链接") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(linkTitle, { linkTitle = it.take(32) }, label = { Text("名称（可选）") }, singleLine = true)
                    Text("有效期", style = MaterialTheme.typography.labelMedium)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(0 to "永久", 1 to "1 天", 7 to "7 天", 30 to "30 天").forEach { (d, label) ->
                            FilterChip(selected = expireDays == d, onClick = { expireDays = d }, label = { Text(label) })
                        }
                    }
                    OutlinedTextField(usageLimit, { usageLimit = it.filter(Char::isDigit).take(5) }, label = { Text("人数上限（可选）") }, singleLine = true, enabled = !needApproval)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("需管理员审批", Modifier.weight(1f))
                        Switch(needApproval, { needApproval = it })
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = !busy, onClick = {
                    busy = true
                    scope.launch {
                        try {
                            sendExpressiveRpc(slot, TLRPC.TL_messages_exportChatInvite().apply {
                                peer = controller.getInputPeer(selection.dialogId)
                                request_needed = needApproval
                                if (expireDays > 0) {
                                    expire_date = org.telegram.tgnet.ConnectionsManager.getInstance(slot).currentTime + expireDays * 86_400
                                    flags = flags or 1
                                }
                                val limit = usageLimit.toIntOrNull() ?: 0
                                if (limit > 0 && !needApproval) {
                                    usage_limit = limit
                                    flags = flags or 2
                                }
                                if (linkTitle.isNotBlank()) {
                                    title = linkTitle.trim()
                                    flags = flags or 16
                                }
                            })
                            createOpen = false
                            message = "已创建邀请链接"
                            reload++
                        } catch (c: CancellationException) { throw c }
                        catch (e: Exception) { message = formatExpressiveRpcError(e, "创建失败") }
                        finally { busy = false }
                    }
                }) { Text(Ex.create) }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { createOpen = false }) { Text(Ex.cancel) } }
        )
    }
}

// ---------------------------------------------------------------------------------------------
// Promote admin / add members / create topic
// ---------------------------------------------------------------------------------------------

/**
 * Applies the rights the dialog below lists on top of [base]. Anything it does not list (anonymous, stories, ranks,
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

@Composable
internal fun PromoteAdminDialog(selection: ChatSelection, member: ManagedMember, onDone: (String) -> Unit, onDismiss: () -> Unit) {
    val slot = selection.account.slot
    val controller = MessagesController.getInstance(slot)
    val chat = remember { controller.getChat(-selection.dialogId) }
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var err by remember { mutableStateOf<String?>(null) }
    val initialRights = member.adminRights
    var rank by remember(member.userId) { mutableStateOf(member.adminRank) }
    val rights = remember(member.userId) {
        mutableStateMapOf(
            "修改群信息" to (initialRights?.change_info ?: true),
            "删除消息" to (initialRights?.delete_messages ?: true),
            "封禁用户" to (initialRights?.ban_users ?: true),
            "邀请成员" to (initialRights?.invite_users ?: true),
            "置顶消息" to (initialRights?.pin_messages ?: true),
            "管理语音聊天" to (initialRights?.manage_call ?: true),
            "添加管理员" to (initialRights?.add_admins ?: false),
            "管理话题" to (initialRights?.manage_topics ?: false),
            "发布消息（频道）" to (initialRights?.post_messages ?: true),
            "编辑消息（频道）" to (initialRights?.edit_messages ?: true)
        )
    }
    val broadcast = chat != null && ChatObject.isChannelAndNotMegaGroup(chat)
    val isEditingAdmin = member.role == ManageRole.Admin
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(if (isEditingAdmin) "管理管理员：${member.name}" else "设为管理员：${member.name}") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                OutlinedTextField(rank, { rank = it.take(16) }, label = { Text("头衔（可选）") }, singleLine = true)
                rights.keys.filter { broadcast || !it.endsWith("（频道）") }.forEach { key ->
                    Row(Modifier.fillMaxWidth().clickable { rights[key] = !(rights[key] ?: false) }, verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(rights[key] == true, { rights[key] = it })
                        Text(key)
                    }
                }
                if (isEditingAdmin) {
                    OutlinedButton(
                        enabled = !busy && chat != null,
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                        onClick = {
                            busy = true
                            scope.launch {
                                try {
                                    val c = chat ?: error("群组未加载。")
                                    val user = controller.getUser(member.userId) ?: error("用户资料未就绪。")
                                    if (ChatObject.isChannel(c)) {
                                        adminRpc(slot, TLRPC.TL_channels_editAdmin().apply {
                                            channel = controller.getInputChannel(c.id)
                                            user_id = controller.getInputUser(user)
                                            admin_rights = TLRPC.TL_chatAdminRights()
                                            this.rank = ""
                                        })
                                    } else {
                                        sendExpressiveRpc(slot, TLRPC.TL_messages_editChatAdmin().apply {
                                            chat_id = c.id
                                            user_id = controller.getInputUser(user)
                                            is_admin = false
                                        })
                                    }
                                    refreshChat(slot, c.id)
                                    onDone("已撤销 ${member.name} 的管理员身份")
                                } catch (c: CancellationException) { throw c }
                                catch (e: Exception) { err = formatExpressiveRpcError(e, "撤销管理员失败") }
                                finally { busy = false }
                            }
                        }
                    ) { Text("撤销管理员") }
                }
                err?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy && chat != null, onClick = {
                busy = true
                scope.launch {
                    try {
                        val c = chat ?: error("群组未加载。")
                        val user = controller.getUser(member.userId) ?: error("用户资料未就绪。")
                        val adminRights = applyListedAdminRights(
                            TLRPC.TL_chatAdminRights.clone(initialRights) ?: TLRPC.TL_chatAdminRights(),
                            broadcast
                        ) { rights[it] == true }
                        if (ChatObject.isChannel(c)) {
                            adminRpc(slot, TLRPC.TL_channels_editAdmin().apply {
                                channel = controller.getInputChannel(c.id)
                                user_id = controller.getInputUser(user)
                                admin_rights = adminRights
                                this.rank = rank.trim()
                                if (rank.isNotBlank()) flags = flags or 1
                            })
                        } else {
                            sendExpressiveRpc(slot, TLRPC.TL_messages_editChatAdmin().apply {
                                chat_id = c.id
                                user_id = controller.getInputUser(user)
                                is_admin = true
                            })
                        }
                        refreshChat(slot, c.id)
                        onDone("已将 ${member.name} 设为管理员")
                    } catch (c: CancellationException) { throw c }
                    catch (e: Exception) { err = formatExpressiveRpcError(e, "设置管理员失败") }
                    finally { busy = false }
                }
            }) { Text(Ex.confirm) }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text(Ex.cancel) } }
    )
}

@Composable
internal fun AddMembersDialog(selection: ChatSelection, onDone: (String) -> Unit, onDismiss: () -> Unit) {
    val slot = selection.account.slot
    val controller = MessagesController.getInstance(slot)
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    val picked = remember { mutableStateListOf<Long>() }
    var busy by remember { mutableStateOf(false) }
    var err by remember { mutableStateOf<String?>(null) }
    val contactsRev = rememberNotificationRevision(slot, NotificationCenter.contactsDidLoad)
    LaunchedEffect(slot) {
        val contactsCtrl = ContactsController.getInstance(slot)
        runCatching {
            contactsCtrl.checkContacts()
            if (contactsCtrl.contacts.isNullOrEmpty()) contactsCtrl.loadContacts(false, 0)
        }
    }
    val contacts = remember(contactsRev) {
        ContactsController.getInstance(slot).contacts.orEmpty().mapNotNull { c ->
            controller.getUser(c.user_id)?.takeIf { !it.self && !it.deleted }?.let { it.id to DialogObject.getDialogTitle(it) }
        }
    }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("添加成员") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(query, { query = it }, label = { Text("搜索联系人") }, singleLine = true)
                val shown = contacts.filter { query.isBlank() || it.second.contains(query.trim(), ignoreCase = true) }.take(80)
                LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    items(shown, key = { it.first }) { (id, name) ->
                        Row(Modifier.fillMaxWidth().clickable { if (id in picked) picked.remove(id) else picked.add(id) }, verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(id in picked, { if (it) picked.add(id) else picked.remove(id) })
                            Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                if (contacts.isEmpty()) Text("暂无已同步联系人。", style = MaterialTheme.typography.bodySmall)
                err?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy && picked.isNotEmpty(), onClick = {
                busy = true
                scope.launch {
                    val chat = controller.getChat(-selection.dialogId)
                    var failed = 0
                    var missingInvitees = 0
                    var lastErr: Throwable? = null
                    try {
                        checkNotNull(chat) { "群组未加载。" }
                        if (ChatObject.isChannel(chat)) {
                            runCatching {
                                val res = adminRpc(slot, TLRPC.TL_channels_inviteToChannel().apply {
                                    channel = controller.getInputChannel(chat.id)
                                    picked.forEach { uid -> controller.getUser(uid)?.let { users.add(controller.getInputUser(it)) } }
                                })
                                if (res is TLRPC.TL_messages_invitedUsers) {
                                    missingInvitees += res.missing_invitees.size
                                }
                            }.onFailure { failed = picked.size; lastErr = it }
                        } else {
                            picked.forEach { uid ->
                                val u = controller.getUser(uid) ?: return@forEach
                                runCatching {
                                    val res = adminRpc(slot, TLRPC.TL_messages_addChatUser().apply { chat_id = chat.id; user_id = controller.getInputUser(u); fwd_limit = 50 })
                                    if (res is TLRPC.TL_messages_invitedUsers) {
                                        missingInvitees += res.missing_invitees.size
                                    }
                                }.onFailure { failed++; lastErr = it }
                            }
                        }
                        refreshChat(slot, chat.id)
                        val added = (picked.size - failed - missingInvitees).coerceAtLeast(0)
                        when {
                            failed == 0 && missingInvitees == 0 -> onDone("已添加 $added 位成员")
                            failed == 0 && added > 0 -> onDone("已添加 $added 位成员，另有 $missingInvitees 位因隐私设置无法直接邀请")
                            failed == 0 -> err = "所选成员因隐私设置无法直接拉入群组，请改用邀请链接。"
                            else -> err = formatExpressiveRpcError(lastErr ?: IllegalStateException(), "$failed 位成员未能加入")
                        }
                    } catch (c: CancellationException) { throw c }
                    catch (e: Exception) { err = formatExpressiveRpcError(e, "添加失败") }
                    finally { busy = false }
                }
            }) { Text("添加（${picked.size}）") }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text(Ex.cancel) } }
    )
}

@Composable
internal fun CreateTopicDialog(selection: ChatSelection, onDone: (String) -> Unit, onDismiss: () -> Unit) {
    val slot = selection.account.slot
    val controller = MessagesController.getInstance(slot)
    val scope = rememberCoroutineScope()
    var title by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var err by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("新建话题") },
        text = {
            Column {
                OutlinedTextField(title, { title = it.take(128) }, label = { Text("话题名称") }, singleLine = true)
                err?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy && title.isNotBlank(), onClick = {
                busy = true
                scope.launch {
                    try {
                        adminRpc(slot, TL_forum.TL_messages_createForumTopic().apply {
                            peer = controller.getInputPeer(selection.dialogId)
                            this.title = title.trim()
                            random_id = Utilities.random.nextLong()
                        })
                        runCatching { controller.topicsController.loadTopics(-selection.dialogId) }
                        onDone("已创建话题「${title.trim()}」")
                    } catch (c: CancellationException) { throw c }
                    catch (e: Exception) { err = formatExpressiveRpcError(e, "创建话题失败") }
                    finally { busy = false }
                }
            }) { Text(Ex.create) }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text(Ex.cancel) } }
    )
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
            catch (e: Exception) { err = formatExpressiveRpcError(e, "发送投票失败") }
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
        AlertDialog(
            onDismissRequest = ::edit,
            title = { Text("确认发送投票") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    status()
                    Text(destination)
                    Text(draft.question)
                    draft.options.filter { it.isNotBlank() }.forEach { Text("• $it") }
                }
            },
            confirmButton = {
                TextButton(enabled = !busy && permissionNotice == null, onClick = { submit(draft, destination) }) {
                    Text(if (busy) "发送中…" else "确认发送")
                }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = ::edit) { Text(Ex.cancel) } }
        )
    } else AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(if (quiz) "发起测验" else "发起投票") },
        text = {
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
        },
        confirmButton = {
            TextButton(enabled = !busy && permissionNotice == null, onClick = {
                val draft = PollDraftInput(question, options.toList(), anonymous || isBroadcast, multiple, quiz, correct, solution)
                validatePollDraft(draft)?.let { err = it; return@TextButton }
                err = null
                val destination = confirmTarget?.invoke()
                if (destination == null) submit(draft, null) else review = draft to destination
            }) { Text(Ex.send) }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text(Ex.cancel) } }
    )
}
