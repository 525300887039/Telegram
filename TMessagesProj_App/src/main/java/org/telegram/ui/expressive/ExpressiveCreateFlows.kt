package org.telegram.ui.expressive

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.telegram.messenger.*
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class ExpressiveRpcException(val code: Int, val rpcText: String) : Exception(rpcText)

internal suspend fun sendExpressiveRpc(
    accountSlot: Int,
    request: TLObject,
    flags: Int = ConnectionsManager.RequestFlagFailOnServerErrors
): TLObject = suspendCancellableCoroutine { cont ->
    val manager = ConnectionsManager.getInstance(accountSlot)
    val reqId = manager.sendRequest(request, { response, error ->
        AndroidUtilities.runOnUIThread {
            if (!cont.isActive) return@runOnUIThread
            if (error != null) {
                cont.resumeWithException(ExpressiveRpcException(error.code, error.text.orEmpty()))
            } else if (response == null) {
                cont.resumeWithException(ExpressiveRpcException(-1, "EMPTY_RESPONSE"))
            } else {
                cont.resume(response)
            }
        }
    }, flags)
    cont.invokeOnCancellation { manager.cancelRequest(reqId, true) }
}

/**
 * [sendExpressiveRpc] with a time limit that surfaces as an ordinary error. The exception of withTimeout is a
 * CancellationException, which every caller rethrows, so the user would see nothing.
 */
internal suspend fun sendTimedExpressiveRpc(
    accountSlot: Int,
    request: TLObject,
    timeoutMessage: String,
    timeoutMillis: Long = 20_000
): TLObject = withTimeoutOrNull(timeoutMillis) { sendExpressiveRpc(accountSlot, request) } ?: error(timeoutMessage)

/**
 * RPC bridge for screens bound to one account identity: fails fast with [staleMessage] when [isValid] is false,
 * cancels silently if it turns false while waiting, and reports failures as "[failLabel]（ERROR），请重试。".
 */
internal suspend fun sendGuardedRpc(
    slot: Int,
    request: TLObject,
    failLabel: String,
    staleMessage: String,
    isValid: () -> Boolean,
    timeoutMillis: Long = 20_000
): TLObject {
    check(isValid()) { staleMessage }
    return withTimeout(timeoutMillis) {
        suspendCancellableCoroutine { continuation ->
            if (!isValid()) {
                continuation.cancel()
                return@suspendCancellableCoroutine
            }
            val manager = ConnectionsManager.getInstance(slot)
            val reqId = manager.sendRequest(request, { response, error ->
                AndroidUtilities.runOnUIThread {
                    if (continuation.isActive) {
                        if (!isValid()) {
                            continuation.cancel()
                        } else if (error != null || response == null) {
                            val detail = error?.text?.takeIf { it.isNotBlank() }?.let { "（$it）" }.orEmpty()
                            continuation.resumeWithException(IllegalStateException("$failLabel$detail，请重试。"))
                        } else {
                            continuation.resume(response)
                        }
                    }
                }
            })
            continuation.invokeOnCancellation { manager.cancelRequest(reqId, true) }
        }
    }
}

internal fun formatExpressiveRpcError(error: Throwable, fallback: String): String {
    val raw = (error as? ExpressiveRpcException)?.rpcText ?: error.message.orEmpty()
    return when {
        raw.contains("USERNAME_NOT_OCCUPIED") || raw.contains("USERNAME_INVALID") -> "未找到该用户名对应的用户、群组或频道。"
        raw.contains("CHANNELS_TOO_MUCH") -> "你加入或创建的频道/超级群数量已达上限。"
        raw.contains("CHAT_TITLE_EMPTY") -> "名称不能为空。"
        raw.contains("USERS_TOO_FEW") -> "请至少选择一位联系人，或开启超级群组模式创建。"
        raw.contains("USER_PRIVACY_RESTRICTED") -> "对方隐私设置限制，暂无法邀请或添加。"
        raw.contains("FRESH_RESET_AUTHORISATION_FORBIDDEN") -> "本设备登录不足 24 小时，暂时不能终止其他会话，请用登录更久的设备操作。"
        raw.startsWith("FLOOD_WAIT_") -> {
            val sec = raw.removePrefix("FLOOD_WAIT_").toIntOrNull() ?: 60
            "操作过于频繁，请在 ${sec} 秒后重试。"
        }
        raw.isNotBlank() -> "$fallback（$raw）"
        else -> fallback
    }
}

internal suspend fun resolveUsernameSelection(account: DialogAccount, rawUsername: String): ChatSelection {
    check(account.isCurrent()) { "当前账号已切换，请重试。" }
    val clean = rawUsername.trim().removePrefix("@").trim()
    require(clean.isNotEmpty()) { "请输入有效用户名。" }
    val req = TLRPC.TL_contacts_resolveUsername().apply { username = clean }
    val res = sendExpressiveRpc(account.slot, req) as? TLRPC.TL_contacts_resolvedPeer
        ?: error("解析用户名失败，请稍后重试。")
    val controller = MessagesController.getInstance(account.slot)
    controller.putUsers(res.users, false)
    controller.putChats(res.chats, false)
    val dialogId = DialogObject.getPeerDialogId(res.peer)
    check(dialogId != 0L) { "未找到对应的会话目标。" }
    val user = if (dialogId > 0) controller.getUser(dialogId) else null
    val chat = if (dialogId < 0) controller.getChat(-dialogId) else null
    val peerObj: TLObject? = user ?: chat
    val kind = when {
        dialogId == account.userId -> PeerKind.Self
        dialogId > 0 -> PeerKind.User
        chat != null && ChatObject.isChannelAndNotMegaGroup(chat) -> PeerKind.Channel
        else -> PeerKind.Group
    }
    val title = if (kind == PeerKind.Self) "收藏消息"
    else DialogObject.getDialogTitle(peerObj).ifBlank { "@$clean" }
    val avatar = if (kind == PeerKind.Self) null else localAvatarFile(account.slot, peerObj)
    return ChatSelection(account, dialogId, title, kind, avatar)
}

private fun loadLocalSelectableContacts(account: DialogAccount): List<ContactRow> {
    if (!account.isCurrent()) return emptyList()
    val controller = MessagesController.getInstance(account.slot)
    return ContactsController.getInstance(account.slot).contacts.orEmpty().mapNotNull { c ->
        val user = controller.getUser(c.user_id) ?: return@mapNotNull null
        if (user.id == account.userId || UserObject.isDeleted(user)) return@mapNotNull null
        val name = DialogObject.getDialogTitle(user).ifBlank { "用户 ${user.id}" }
        val status = runCatching { LocaleController.formatUserStatus(account.slot, user) }.getOrDefault("")
        ContactRow(
            userId = user.id,
            name = name,
            username = UserObject.getPublicUsername(user).orEmpty(),
            phone = user.phone.orEmpty(),
            statusText = status,
            lastSeenOrder = user.status?.expires ?: 0,
            avatarFile = localAvatarFile(account.slot, user)
        )
    }.sortedBy { it.name.lowercase() }
}

@Composable
internal fun ExpressiveCreateGroupScreen(
    account: DialogAccount,
    onCreated: (ChatSelection) -> Unit
) {
    val scope = rememberCoroutineScope()
    // P2-A6: refresh the picker when the contact list finishes loading / syncing.
    val contactsRevision = rememberNotificationRevision(account.slot, NotificationCenter.contactsDidLoad)
    LaunchedEffect(account) {
        if (!ContactsController.getInstance(account.slot).contactsLoaded) {
            runCatching { ContactsController.getInstance(account.slot).loadContacts(true, 0) }
        }
    }
    val contacts = remember(account, contactsRevision) { loadLocalSelectableContacts(account) }
    var inviteWarning by remember { mutableStateOf<String?>(null) }
    var title by remember { mutableStateOf("") }
    var description by remember { mutableStateOf("") }
    var asSupergroup by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    val selectedIds = remember { mutableStateListOf<Long>() }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    val filteredContacts = remember(contacts, searchQuery) {
        val needle = searchQuery.trim()
        if (needle.isEmpty()) contacts
        else contacts.filter {
            it.name.contains(needle, ignoreCase = true) ||
                it.username.contains(needle, ignoreCase = true) ||
                it.phone.contains(needle, ignoreCase = true)
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item("group-form") {
            SettingsCard("群组信息") {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it.take(128); error = null },
                    label = { Text("群组名称") },
                    singleLine = true,
                    enabled = !busy,
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.fillMaxWidth()
                )
                SettingsSwitchRow(
                    title = "创建为超级群组",
                    subtitle = "支持公开链接、话题与更丰富权限（未选成员时自动使用超级群组）",
                    checked = asSupergroup,
                    onCheckedChange = { if (!busy) asSupergroup = it }
                )
                if (asSupergroup || selectedIds.isEmpty()) {
                    OutlinedTextField(
                        value = description,
                        onValueChange = { description = it.take(255) },
                        label = { Text("群组简介（可选）") },
                        maxLines = 3,
                        enabled = !busy,
                        shape = RoundedCornerShape(18.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                error?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                Button(
                    onClick = {
                        val trimmed = title.trim()
                        if (trimmed.isEmpty()) {
                            error = "请输入群组名称。"
                            return@Button
                        }
                        if (!account.isCurrent()) {
                            error = "当前账号状态已变化，请返回重试。"
                            return@Button
                        }
                        busy = true
                        error = null
                        val memberIds = selectedIds.toList()
                        scope.launch {
                            runCatching {
                                val controller = MessagesController.getInstance(account.slot)
                                val useSupergroup = asSupergroup || memberIds.isEmpty()
                                val createdChat: TLRPC.Chat? = if (!useSupergroup) {
                                    val req = TLRPC.TL_messages_createChat().apply {
                                        this.title = trimmed
                                        memberIds.forEach { uid ->
                                            controller.getUser(uid)?.let { u ->
                                                users.add(controller.getInputUser(u))
                                            }
                                        }
                                    }
                                    val res = sendExpressiveRpc(account.slot, req) as TLRPC.TL_messages_invitedUsers
                                    controller.processUpdates(res.updates, false)
                                    controller.putUsers(res.updates.users, false)
                                    controller.putChats(res.updates.chats, false)
                                    if (res.missing_invitees.isNotEmpty()) {
                                        inviteWarning = "群组已创建，另有 ${res.missing_invitees.size} 位成员因隐私设置无法直接邀请，可稍后发送邀请链接。"
                                    }
                                    res.updates.chats.firstOrNull()
                                } else {
                                    val req = TLRPC.TL_channels_createChannel().apply {
                                        this.title = trimmed
                                        this.about = description.trim()
                                        this.megagroup = true
                                    }
                                    val updates = sendExpressiveRpc(account.slot, req) as TLRPC.Updates
                                    controller.processUpdates(updates, false)
                                    controller.putUsers(updates.users, false)
                                    controller.putChats(updates.chats, false)
                                    val chat = updates.chats.firstOrNull()
                                    if (chat != null && memberIds.isNotEmpty()) {
                                        val inviteResult = runCatching {
                                            val invite = TLRPC.TL_channels_inviteToChannel().apply {
                                                channel = controller.getInputChannel(chat.id)
                                                memberIds.forEach { uid ->
                                                    controller.getUser(uid)?.let { u ->
                                                        users.add(controller.getInputUser(u))
                                                    }
                                                }
                                            }
                                            if (invite.users.isNotEmpty()) {
                                                val inviteRes = sendExpressiveRpc(account.slot, invite)
                                                if (inviteRes is TLRPC.TL_messages_invitedUsers) {
                                                    inviteRes.updates?.let { controller.processUpdates(it, false) }
                                                    if (inviteRes.missing_invitees.isNotEmpty()) {
                                                        inviteWarning = "群组已创建，另有 ${inviteRes.missing_invitees.size} 位成员因隐私设置无法直接邀请，可稍后发送邀请链接。"
                                                    }
                                                } else if (inviteRes is TLRPC.Updates) {
                                                    controller.processUpdates(inviteRes, false)
                                                }
                                            }
                                        }
                                        inviteResult.exceptionOrNull()?.let { err ->
                                            inviteWarning = "群组已创建，但部分成员未能加入：" + formatExpressiveRpcError(err, "邀请失败")
                                        }
                                    }
                                    chat
                                }
                                val chat = checkNotNull(createdChat) { "未能获取新建群组信息。" }
                                ChatSelection(
                                    account = account,
                                    dialogId = -chat.id,
                                    name = chat.title?.takeIf { it.isNotBlank() } ?: trimmed,
                                    kind = PeerKind.Group,
                                    avatarFile = localAvatarFile(account.slot, chat)
                                )
                            }.onSuccess { sel ->
                                inviteWarning?.let { warn ->
                                    android.widget.Toast.makeText(ApplicationLoader.applicationContext, warn, android.widget.Toast.LENGTH_LONG).show()
                                }
                                onCreated(sel)
                            }.onFailure { err ->
                                error = formatExpressiveRpcError(err, "创建群组失败")
                            }
                            busy = false
                        }
                    },
                    enabled = !busy && title.isNotBlank(),
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                ) {
                    Text(if (busy) "正在创建群组…" else "创建群组（已选 ${selectedIds.size} 人）")
                }
            }
        }

        item("group-members-header") {
            SettingsCard("邀请成员（可选 · 已选 ${selectedIds.size} 人）") {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text("搜索联系人姓名、用户名或手机号") },
                    leadingIcon = { Icon(ExpressiveIcons.Search, null, Modifier.size(20.dp)) },
                    singleLine = true,
                    shape = RoundedCornerShape(24.dp),
                    modifier = Modifier.fillMaxWidth()
                )
                if (contacts.isEmpty()) {
                    Text(
                        "暂无已同步联系人，可直接创建超级群组后再邀请成员。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        items(filteredContacts, key = { it.userId }) { contact ->
            val checked = selectedIds.contains(contact.userId)
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = if (checked) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f) else MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth().clickable(enabled = !busy) {
                    if (checked) selectedIds.remove(contact.userId) else selectedIds.add(contact.userId)
                }
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Checkbox(
                        checked = checked,
                        enabled = !busy,
                        onCheckedChange = { next ->
                            if (next) {
                                if (!selectedIds.contains(contact.userId)) selectedIds.add(contact.userId)
                            } else {
                                selectedIds.remove(contact.userId)
                            }
                        }
                    )
                    ExpressiveAvatar(contact.name, contact.userId, PeerKind.User, contact.avatarFile, size = 40.dp)
                    Column(Modifier.weight(1f)) {
                        Text(contact.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val sub = listOfNotNull(
                            contact.statusText.takeIf { it.isNotBlank() },
                            contact.username.takeIf { it.isNotBlank() }?.let { "@$it" }
                        ).joinToString(" · ")
                        if (sub.isNotBlank()) {
                            Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ExpressiveCreateChannelScreen(
    account: DialogAccount,
    onCreated: (ChatSelection) -> Unit
) {
    val scope = rememberCoroutineScope()
    var title by remember { mutableStateOf("") }
    var description by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        SettingsCard("频道信息") {
            Text(
                "频道适合向无限数量的订阅者广播消息、视频与文件。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            OutlinedTextField(
                value = title,
                onValueChange = { title = it.take(128); error = null },
                label = { Text("频道名称") },
                singleLine = true,
                enabled = !busy,
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = description,
                onValueChange = { description = it.take(255) },
                label = { Text("频道简介（可选）") },
                minLines = 2,
                maxLines = 4,
                enabled = !busy,
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier.fillMaxWidth()
            )
            error?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            Button(
                onClick = {
                    val trimmed = title.trim()
                    if (trimmed.isEmpty()) {
                        error = "请输入频道名称。"
                        return@Button
                    }
                    if (!account.isCurrent()) {
                        error = "当前账号状态已变化，请返回重试。"
                        return@Button
                    }
                    busy = true
                    error = null
                    scope.launch {
                        runCatching {
                            val controller = MessagesController.getInstance(account.slot)
                            val req = TLRPC.TL_channels_createChannel().apply {
                                this.title = trimmed
                                this.about = description.trim()
                                this.broadcast = true
                            }
                            val updates = sendExpressiveRpc(account.slot, req) as TLRPC.Updates
                            controller.processUpdates(updates, false)
                            controller.putUsers(updates.users, false)
                            controller.putChats(updates.chats, false)
                            val chat = checkNotNull(updates.chats.firstOrNull()) { "未能获取新建频道信息。" }
                            ChatSelection(
                                account = account,
                                dialogId = -chat.id,
                                name = chat.title?.takeIf { it.isNotBlank() } ?: trimmed,
                                kind = PeerKind.Channel,
                                avatarFile = localAvatarFile(account.slot, chat)
                            )
                        }.onSuccess { sel ->
                            onCreated(sel)
                        }.onFailure { err ->
                            error = formatExpressiveRpcError(err, "创建频道失败")
                        }
                        busy = false
                    }
                },
                enabled = !busy && title.isNotBlank(),
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            ) {
                Text(if (busy) "正在创建频道…" else "创建频道")
            }
        }
    }
}

private enum class AddContactMode(val label: String) {
    Phone("按手机号添加"),
    Username("按用户名查找")
}

@Composable
internal fun ExpressiveAddContactScreen(
    account: DialogAccount,
    onOpenSelection: (ChatSelection) -> Unit
) {
    val scope = rememberCoroutineScope()
    var mode by remember { mutableStateOf(AddContactMode.Phone) }
    var dialCode by remember { mutableStateOf("86") }
    var phone by remember { mutableStateOf("") }
    var firstName by remember { mutableStateOf("") }
    var lastName by remember { mutableStateOf("") }
    var usernameQuery by remember { mutableStateOf("") }
    var resolved by remember { mutableStateOf<ChatSelection?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val quickCodes = remember { listOf("86", "1", "852", "81", "44", "65") }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AddContactMode.entries.forEach { m ->
                FilterChip(
                    selected = mode == m,
                    onClick = { if (!busy) { mode = m; error = null } },
                    label = { Text(m.label) },
                    leadingIcon = if (mode == m) ({ Icon(ExpressiveIcons.Check, null, Modifier.size(16.dp)) }) else null,
                    shape = RoundedCornerShape(16.dp)
                )
            }
        }

        if (mode == AddContactMode.Phone) {
            SettingsCard("通过手机号导入联系人") {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    quickCodes.forEach { code ->
                        FilterChip(
                            selected = dialCode == code,
                            onClick = { if (!busy) dialCode = code },
                            label = { Text("+$code", style = MaterialTheme.typography.labelSmall) },
                            shape = RoundedCornerShape(14.dp)
                        )
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = dialCode,
                        onValueChange = { dialCode = it.filter(Char::isDigit).take(4) },
                        label = { Text("区号") },
                        prefix = { Text("+") },
                        singleLine = true,
                        enabled = !busy,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.width(104.dp)
                    )
                    OutlinedTextField(
                        value = phone,
                        onValueChange = { phone = it.filter { ch -> ch.isDigit() || ch == ' ' || ch == '-' }.take(20); error = null },
                        label = { Text("手机号码") },
                        singleLine = true,
                        enabled = !busy,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.weight(1f)
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = firstName,
                        onValueChange = { firstName = it.take(64); error = null },
                        label = { Text("名字（必填）") },
                        singleLine = true,
                        enabled = !busy,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = lastName,
                        onValueChange = { lastName = it.take(64) },
                        label = { Text("姓氏（可选）") },
                        singleLine = true,
                        enabled = !busy,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.weight(1f)
                    )
                }
                error?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                Button(
                    onClick = {
                        val digits = (dialCode + phone).filter(Char::isDigit)
                        val first = firstName.trim()
                        if (digits.length < 6) {
                            error = "请输入完整区号与手机号。"
                            return@Button
                        }
                        if (first.isEmpty()) {
                            error = "请输入联系人名字。"
                            return@Button
                        }
                        if (!account.isCurrent()) {
                            error = "当前账号状态已变化，请返回重试。"
                            return@Button
                        }
                        busy = true
                        error = null
                        scope.launch {
                            runCatching {
                                val req = TLRPC.TL_contacts_importContacts().apply {
                                    contacts.add(
                                        TLRPC.TL_inputPhoneContact().apply {
                                            client_id = System.currentTimeMillis()
                                            this.phone = "+$digits"
                                            first_name = first
                                            last_name = lastName.trim()
                                        }
                                    )
                                }
                                val res = sendExpressiveRpc(account.slot, req) as TLRPC.TL_contacts_importedContacts
                                val user = res.users.firstOrNull()
                                    ?: throw IllegalStateException("NOT_FOUND")
                                val controller = MessagesController.getInstance(account.slot)
                                controller.putUsers(res.users, false)
                                ContactsController.getInstance(account.slot).loadContacts(false, 0)
                                val displayName = ContactsController.formatName(user.first_name, user.last_name).trim()
                                    .ifBlank { first }
                                ChatSelection(
                                    account = account,
                                    dialogId = user.id,
                                    name = displayName,
                                    kind = if (user.id == account.userId) PeerKind.Self else PeerKind.User,
                                    avatarFile = localAvatarFile(account.slot, user)
                                )
                            }.onSuccess { sel ->
                                onOpenSelection(sel)
                            }.onFailure { err ->
                                error = if (err.message == "NOT_FOUND") {
                                    "未找到对应的 Telegram 账号（对方可能未注册或限制通过手机号添加）。"
                                } else {
                                    formatExpressiveRpcError(err, "添加联系人失败")
                                }
                            }
                            busy = false
                        }
                    },
                    enabled = !busy && phone.any(Char::isDigit) && firstName.isNotBlank(),
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                ) {
                    Text(if (busy) "导入中…" else "添加联系人并打开对话")
                }
            }
        } else {
            SettingsCard("按用户名查找用户或公开群组") {
                OutlinedTextField(
                    value = usernameQuery,
                    onValueChange = { usernameQuery = it.trim().take(64); error = null },
                    label = { Text("用户名（例如 telegram 或 @telegram）") },
                    singleLine = true,
                    enabled = !busy,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth()
                )
                error?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                Button(
                    onClick = {
                        if (usernameQuery.removePrefix("@").isBlank()) {
                            error = "请输入用户名。"
                            return@Button
                        }
                        busy = true
                        error = null
                        resolved = null
                        scope.launch {
                            runCatching { resolveUsernameSelection(account, usernameQuery) }
                                .onSuccess { resolved = it }
                                .onFailure { error = formatExpressiveRpcError(it, "查找失败") }
                            busy = false
                        }
                    },
                    enabled = !busy && usernameQuery.removePrefix("@").isNotBlank(),
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                ) {
                    Text(if (busy) "查找中…" else "查找")
                }
                resolved?.let { sel ->
                    HorizontalDivider()
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        ExpressiveAvatar(sel.name, sel.dialogId, sel.kind, sel.avatarFile, size = 44.dp)
                        Column(Modifier.weight(1f)) {
                            Text(sel.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
                            Text(
                                when (sel.kind) {
                                    PeerKind.Self -> "个人收藏"
                                    PeerKind.User -> "Telegram 用户"
                                    PeerKind.Channel -> "公开频道"
                                    PeerKind.Group -> "公开群组"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    FilledTonalButton(
                        onClick = {
                            if (sel.kind == PeerKind.User && account.isCurrent()) {
                                val user = MessagesController.getInstance(account.slot).getUser(sel.dialogId)
                                if (user != null) {
                                    ContactsController.getInstance(account.slot).addContact(user, false)
                                }
                            }
                            onOpenSelection(sel)
                        },
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp)
                    ) {
                        Text(if (sel.kind == PeerKind.User) "添加为联系人并聊天" else "打开会话")
                    }
                }
            }
        }
    }
}
