package org.telegram.ui.expressive

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.telegram.messenger.*
import org.telegram.tgnet.TLRPC

internal fun allocateNextDialogFilterId(existingIds: Collection<Int>): Int {
    val used = existingIds.toHashSet()
    for (candidate in 2..254) {
        if (candidate !in used) return candidate
    }
    return ((existingIds.maxOrNull() ?: 1) + 1).coerceAtLeast(2)
}

internal fun validateDialogFolderTitle(rawTitle: String): String? {
    val clean = rawTitle.trim()
    return when {
        clean.isEmpty() -> "文件夹名称不能为空。"
        clean.length > 12 -> "文件夹名称最多 12 个字符。"
        else -> null
    }
}

private const val TL_FILTER_FLAG_EMOTICON = 1 shl 25
private const val TL_FILTER_FLAG_COLOR = 1 shl 27

/**
 * P0-3: maps MessagesController.DIALOG_FILTER_FLAG_* (internal masks, EXCLUDE_* = 0x20/0x40/0x80) onto the
 * TL boolean members. TL_dialogFilter.serializeToStream() recomputes FLAG_0..4 / FLAG_11..13 from those
 * booleans, so the internal integer must never be copied into tlFilter.flags.
 * Remote-only attributes (emoticon, title entities, title_noanimate, colour, chatlist structure) are kept.
 */
internal fun buildTlDialogFilterFromInternalFlags(
    id: Int,
    title: String,
    internalFlags: Int,
    pinned: List<TLRPC.InputPeer>,
    include: List<TLRPC.InputPeer>,
    exclude: List<TLRPC.InputPeer>,
    existingColor: Int = -1,
    remote: TLRPC.DialogFilter? = null,
    existingTitleEntities: List<TLRPC.MessageEntity>? = null,
    existingTitle: String? = null
): TLRPC.DialogFilter {
    val isChatlist = remote is TLRPC.TL_dialogFilterChatlist ||
        (internalFlags and MessagesController.DIALOG_FILTER_FLAG_CHATLIST) != 0
    val filter: TLRPC.DialogFilter = if (isChatlist) TLRPC.TL_dialogFilterChatlist().apply {
        has_my_invites = (remote as? TLRPC.TL_dialogFilterChatlist)?.has_my_invites
            ?: ((internalFlags and MessagesController.DIALOG_FILTER_FLAG_CHATLIST_ADMIN) != 0)
    } else TLRPC.TL_dialogFilter().apply {
        contacts = (internalFlags and MessagesController.DIALOG_FILTER_FLAG_CONTACTS) != 0
        non_contacts = (internalFlags and MessagesController.DIALOG_FILTER_FLAG_NON_CONTACTS) != 0
        groups = (internalFlags and MessagesController.DIALOG_FILTER_FLAG_GROUPS) != 0
        broadcasts = (internalFlags and MessagesController.DIALOG_FILTER_FLAG_CHANNELS) != 0
        bots = (internalFlags and MessagesController.DIALOG_FILTER_FLAG_BOTS) != 0
        exclude_muted = (internalFlags and MessagesController.DIALOG_FILTER_FLAG_EXCLUDE_MUTED) != 0
        exclude_read = (internalFlags and MessagesController.DIALOG_FILTER_FLAG_EXCLUDE_READ) != 0
        exclude_archived = (internalFlags and MessagesController.DIALOG_FILTER_FLAG_EXCLUDE_ARCHIVED) != 0
        exclude_peers.addAll(exclude)
    }
    filter.id = id
    filter.flags = 0
    filter.title = TLRPC.TL_textWithEntities().apply {
        text = title
        val keepEntities = when {
            remote?.title != null && remote.title.text == title -> remote.title.entities
            existingTitle != null && existingTitle == title -> existingTitleEntities
            else -> null
        }
        keepEntities?.let { entities.addAll(it) }
    }
    filter.title_noanimate = remote?.title_noanimate ?: false
    val emoticon = remote?.emoticon
    if (!emoticon.isNullOrEmpty()) {
        filter.emoticon = emoticon
        filter.flags = filter.flags or TL_FILTER_FLAG_EMOTICON
    }
    val color = if (remote != null && (remote.flags and TL_FILTER_FLAG_COLOR) != 0) remote.color else existingColor
    if (color >= 0) {
        filter.color = color
        filter.flags = filter.flags or TL_FILTER_FLAG_COLOR
    }
    filter.pinned_peers.addAll(pinned)
    filter.include_peers.addAll(include)
    return filter
}

/**
 * TL_messages_updateDialogFilter.filter is typed as TL_dialogFilter in this TL schema snapshot; a shared
 * chatlist folder (TL_dialogFilterChatlist) is sent through this envelope so it is not downgraded.
 */
internal class DialogFilterEnvelope(val inner: TLRPC.DialogFilter) : TLRPC.TL_dialogFilter() {
    init { id = inner.id }
    override fun serializeToStream(stream: org.telegram.tgnet.OutputSerializedData) = inner.serializeToStream(stream)
}

internal fun asUpdatableDialogFilter(filter: TLRPC.DialogFilter): TLRPC.TL_dialogFilter =
    filter as? TLRPC.TL_dialogFilter ?: DialogFilterEnvelope(filter)

/** P0-3: the server order must contain the default "All chats" folder (id 0) at its current position. */
internal fun buildFolderOrderWithDefault(fullOrder: List<Int>, reorderedCustom: List<Int>): List<Int> {
    val iterator = reorderedCustom.iterator()
    val out = fullOrder.map { id -> if (id == 0) 0 else if (iterator.hasNext()) iterator.next() else id }.toMutableList()
    iterator.forEachRemaining { out.add(it) }
    if (0 !in out) out.add(0, 0)
    return out.distinct()
}

private data class FolderFlagOption(val flag: Int, val label: String)

private val FOLDER_INCLUDE_OPTIONS = listOf(
    FolderFlagOption(MessagesController.DIALOG_FILTER_FLAG_CONTACTS, "联系人"),
    FolderFlagOption(MessagesController.DIALOG_FILTER_FLAG_NON_CONTACTS, "非联系人"),
    FolderFlagOption(MessagesController.DIALOG_FILTER_FLAG_GROUPS, "群组"),
    FolderFlagOption(MessagesController.DIALOG_FILTER_FLAG_CHANNELS, "频道"),
    FolderFlagOption(MessagesController.DIALOG_FILTER_FLAG_BOTS, "机器人")
)

private val FOLDER_EXCLUDE_OPTIONS = listOf(
    FolderFlagOption(MessagesController.DIALOG_FILTER_FLAG_EXCLUDE_MUTED, "已静音"),
    FolderFlagOption(MessagesController.DIALOG_FILTER_FLAG_EXCLUDE_READ, "已读"),
    FolderFlagOption(MessagesController.DIALOG_FILTER_FLAG_EXCLUDE_ARCHIVED, "已归档")
)

private data class FolderEditDraft(
    val existing: MessagesController.DialogFilter?,
    val id: Int,
    val title: String,
    val flags: Int,
    val includeDialogIds: Set<Long>,
    val excludeDialogIds: Set<Long>
)

private fun describeFilterFlags(flags: Int): String {
    val inc = FOLDER_INCLUDE_OPTIONS.filter { (flags and it.flag) != 0 }.map { it.label }
    val exc = FOLDER_EXCLUDE_OPTIONS.filter { (flags and it.flag) != 0 }.map { "排除${it.label}" }
    val combined = inc + exc
    return if (combined.isEmpty()) "自定义会话筛选" else combined.joinToString(" · ")
}

internal fun buildInputPeersFromIds(
    controller: MessagesController,
    ids: Collection<Long>
): ArrayList<TLRPC.InputPeer> {
    val out = ArrayList<TLRPC.InputPeer>(ids.size)
    ids.forEach { did ->
        val peer = controller.getInputPeer(did)
        if (peer != null && peer !is TLRPC.TL_inputPeerEmpty) {
            out.add(peer)
        }
    }
    return out
}

@Composable
internal fun ExpressiveFoldersSettingsScreen(accountSlot: Int) {
    val scope = rememberCoroutineScope()
    var revision by remember(accountSlot) { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var editingDraft by remember { mutableStateOf<FolderEditDraft?>(null) }
    var deleteCandidate by remember { mutableStateOf<MessagesController.DialogFilter?>(null) }

    val controller = remember(accountSlot) { MessagesController.getInstance(accountSlot) }

    DisposableEffect(accountSlot) {
        controller.loadRemoteFilters(false)
        val nc = NotificationCenter.getInstance(accountSlot)
        val obs = NotificationCenter.NotificationCenterDelegate { _, _, _ -> revision++ }
        nc.addObserver(obs, NotificationCenter.dialogFiltersUpdated)
        onDispose { nc.removeObserver(obs, NotificationCenter.dialogFiltersUpdated) }
    }

    val customFilters = remember(accountSlot, revision) {
        controller.dialogFilters
            .filter { !it.isDefault() }
            .sortedBy { it.order }
    }

    val selectableDialogs = remember(accountSlot, revision) {
        (controller.getDialogs(0) + controller.getDialogs(1))
            .distinctBy { it.id }
            .filter { DialogObject.isUserDialog(it.id) || DialogObject.isChatDialog(it.id) }
            .map { d ->
                val title = if (d.id == UserConfig.getInstance(accountSlot).clientUserId) "收藏消息"
                else if (d.id > 0) DialogObject.getDialogTitle(controller.getUser(d.id))
                else DialogObject.getDialogTitle(controller.getChat(-d.id))
                d.id to title.ifBlank { "会话 ${d.id}" }
            }
    }

    fun swapOrder(index: Int, delta: Int) {
        val target = index + delta
        if (busy || target !in customFilters.indices) return
        val reordered = customFilters.toMutableList()
        val moved = reordered.removeAt(index)
        reordered.add(target, moved)
        busy = true
        error = null
        feedback = null
        scope.launch {
            runCatching {
                check(UserConfig.selectedAccount == accountSlot) { "当前账号已切换，请重试。" }
                val fullOrder = controller.dialogFilters.map { it.id }
                val req = TLRPC.TL_messages_updateDialogFiltersOrder().apply {
                    order.addAll(buildFolderOrderWithDefault(fullOrder, reordered.map { it.id }))
                }
                sendExpressiveRpc(accountSlot, req)
            }.onSuccess {
                reordered.forEachIndexed { idx, f -> f.order = idx }
                controller.loadRemoteFilters(true)
                revision++
                feedback = "已更新文件夹排序。"
            }.onFailure { err ->
                error = formatExpressiveRpcError(err, "调整排序失败")
            }
            busy = false
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item("folders-header") {
            SettingsCard("管理对话文件夹") {
                Text(
                    "创建、编辑、排序或删除云端会话文件夹；同步后将自动显示在聊天列表顶部筛选栏。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                feedback?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
                error?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                Button(
                    enabled = !busy,
                    onClick = {
                        val nextId = allocateNextDialogFilterId(customFilters.map { it.id })
                        editingDraft = FolderEditDraft(
                            existing = null,
                            id = nextId,
                            title = "",
                            flags = MessagesController.DIALOG_FILTER_FLAG_CONTACTS or MessagesController.DIALOG_FILTER_FLAG_GROUPS,
                            includeDialogIds = emptySet(),
                            excludeDialogIds = emptySet()
                        )
                    },
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp)
                ) { Text("新建文件夹") }
            }
        }

        if (customFilters.isEmpty()) {
            item("folders-empty") {
                SettingsCard("已有文件夹") {
                    Text(
                        "当前还没有自定义对话文件夹，点击上方「新建文件夹」创建第一个。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            itemsIndexed(customFilters, key = { _, f -> f.id }) { idx, filter ->
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(
                                filter.name.orEmpty().ifBlank { "未命名文件夹" },
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                TextButton(enabled = !busy && idx > 0, onClick = { swapOrder(idx, -1) }) { Text("上移") }
                                TextButton(enabled = !busy && idx < customFilters.lastIndex, onClick = { swapOrder(idx, +1) }) { Text("下移") }
                            }
                        }
                        Text(
                            describeFilterFlags(filter.flags),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (filter.alwaysShow.isNotEmpty() || filter.neverShow.isNotEmpty()) {
                            Text(
                                "固定包含 ${filter.alwaysShow.size} 个 · 固定排除 ${filter.neverShow.size} 个会话",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                            TextButton(enabled = !busy, onClick = { deleteCandidate = filter }) {
                                Text("删除", color = MaterialTheme.colorScheme.error)
                            }
                            FilledTonalButton(
                                enabled = !busy,
                                shape = RoundedCornerShape(14.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                onClick = {
                                    editingDraft = FolderEditDraft(
                                        existing = filter,
                                        id = filter.id,
                                        title = filter.name.orEmpty(),
                                        flags = filter.flags,
                                        includeDialogIds = filter.alwaysShow.toSet(),
                                        excludeDialogIds = filter.neverShow.toSet()
                                    )
                                }
                            ) { Text(Ex.edit) }
                        }
                    }
                }
            }
        }
    }

    editingDraft?.let { draft ->
        var title by remember(draft.id) { mutableStateOf(draft.title) }
        var flags by remember(draft.id) { mutableIntStateOf(draft.flags) }
        var includes by remember(draft.id) { mutableStateOf(draft.includeDialogIds) }
        var excludes by remember(draft.id) { mutableStateOf(draft.excludeDialogIds) }
        var dialogErr by remember(draft.id) { mutableStateOf<String?>(null) }

        AlertDialog(
            onDismissRequest = { if (!busy) editingDraft = null },
            shape = RoundedCornerShape(24.dp),
            title = { Text(if (draft.existing == null) "新建对话文件夹" else "编辑文件夹", fontWeight = FontWeight.SemiBold) },
            text = {
                Column(
                    Modifier.fillMaxWidth().heightIn(max = 400.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    val titleValidation = remember(title) { validateDialogFolderTitle(title) }
                    OutlinedTextField(
                        value = title,
                        onValueChange = { title = it.take(12); dialogErr = null },
                        label = { Text("文件夹名称（1~12 字）") },
                        singleLine = true,
                        isError = titleValidation != null && title.isNotEmpty(),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text("包含会话类型", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        FOLDER_INCLUDE_OPTIONS.forEach { opt ->
                            val selected = (flags and opt.flag) != 0
                            FilterChip(
                                selected = selected,
                                onClick = { flags = if (selected) flags and opt.flag.inv() else flags or opt.flag },
                                label = { Text(opt.label) },
                                shape = RoundedCornerShape(12.dp)
                            )
                        }
                    }
                    Text("排除条件", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        FOLDER_EXCLUDE_OPTIONS.forEach { opt ->
                            val selected = (flags and opt.flag) != 0
                            FilterChip(
                                selected = selected,
                                onClick = { flags = if (selected) flags and opt.flag.inv() else flags or opt.flag },
                                label = { Text(opt.label) },
                                shape = RoundedCornerShape(12.dp)
                            )
                        }
                    }
                    if (selectableDialogs.isNotEmpty()) {
                        // P1-11: full searchable picker for both "always include" and "always exclude".
                        Text(
                            "固定包含 ${includes.size} 个 · 固定排除 ${excludes.size} 个会话",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                        var pickerQuery by remember(draft.id) { mutableStateOf("") }
                        OutlinedTextField(
                            value = pickerQuery,
                            onValueChange = { pickerQuery = it },
                            label = { Text("搜索会话") },
                            singleLine = true,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth()
                        )
                        val query = pickerQuery.trim()
                        val matched = remember(query, selectableDialogs, includes, excludes) {
                            val base = if (query.isEmpty()) {
                                // Selected dialogs first so they can always be removed.
                                selectableDialogs.sortedBy { (did, _) -> if (did in includes || did in excludes) 0 else 1 }
                            } else selectableDialogs.filter { (_, name) -> name.contains(query, ignoreCase = true) }
                            base.take(60)
                        }
                        matched.forEach { (did, name) ->
                            val isInc = did in includes
                            val isExc = did in excludes
                            Row(
                                Modifier.fillMaxWidth().padding(vertical = 1.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                                FilterChip(
                                    selected = isInc,
                                    onClick = {
                                        includes = if (isInc) includes - did else includes + did
                                        excludes = excludes - did
                                    },
                                    label = { Text("包含") },
                                    shape = RoundedCornerShape(10.dp)
                                )
                                FilterChip(
                                    selected = isExc,
                                    onClick = {
                                        excludes = if (isExc) excludes - did else excludes + did
                                        includes = includes - did
                                    },
                                    label = { Text("排除") },
                                    shape = RoundedCornerShape(10.dp)
                                )
                            }
                        }
                        if (query.isNotEmpty() && matched.isEmpty()) {
                            Text("没有匹配的已加载会话。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    dialogErr?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        validateDialogFolderTitle(title)?.let {
                            dialogErr = it
                            return@TextButton
                        }
                        if ((flags and MessagesController.DIALOG_FILTER_FLAG_ALL_CHATS) == 0 && includes.isEmpty()) {
                            dialogErr = "请至少选择一种会话类型或固定包含一个会话。"
                            return@TextButton
                        }
                        busy = true
                        dialogErr = null
                        error = null
                        val cleanName = title.trim()
                        scope.launch {
                            try {
                                check(UserConfig.selectedAccount == accountSlot) { "当前账号已切换，请重试。" }
                                val pinnedIds = buildList {
                                    val sp = draft.existing?.pinnedDialogs
                                    if (sp != null) {
                                        for (i in 0 until sp.size()) add(sp.keyAt(i))
                                    }
                                }
                                // Fetch the server copy so emoticon / title entities / chatlist structure survive the edit.
                                val remote = if (draft.existing != null) runCatching {
                                    (sendExpressiveRpc(accountSlot, TLRPC.TL_messages_getDialogFilters()) as? TLRPC.TL_messages_dialogFilters)
                                        ?.filters?.firstOrNull { it.id == draft.id && it !is TLRPC.TL_dialogFilterDefault }
                                }.getOrNull() else null
                                val effectiveFlags = if (draft.existing != null) {
                                    flags or (draft.existing.flags and (MessagesController.DIALOG_FILTER_FLAG_CHATLIST or MessagesController.DIALOG_FILTER_FLAG_CHATLIST_ADMIN))
                                } else flags
                                val tlFilter = buildTlDialogFilterFromInternalFlags(
                                    id = draft.id,
                                    title = cleanName,
                                    internalFlags = effectiveFlags,
                                    pinned = buildInputPeersFromIds(controller, pinnedIds),
                                    include = buildInputPeersFromIds(controller, includes),
                                    exclude = buildInputPeersFromIds(controller, excludes),
                                    existingColor = draft.existing?.color ?: -1,
                                    remote = remote,
                                    existingTitleEntities = draft.existing?.entities,
                                    existingTitle = draft.existing?.name
                                )
                                val req = TLRPC.TL_messages_updateDialogFilter().apply {
                                    flags = 1
                                    id = draft.id
                                    filter = asUpdatableDialogFilter(tlFilter)
                                }
                                sendExpressiveRpc(accountSlot, req)
                                controller.loadRemoteFilters(true)
                                editingDraft = null
                                feedback = "文件夹「$cleanName」已保存。"
                                revision++
                            } catch (c: CancellationException) {
                                throw c
                            } catch (err: Exception) {
                                dialogErr = formatExpressiveRpcError(err, "保存文件夹失败")
                            } finally {
                                busy = false
                            }
                        }
                    }
                ) { Text(if (busy) "保存中…" else "保存") }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { editingDraft = null }) { Text(Ex.cancel) }
            }
        )
    }

    deleteCandidate?.let { target ->
        AlertDialog(
            onDismissRequest = { if (!busy) deleteCandidate = null },
            shape = RoundedCornerShape(24.dp),
            title = { Text("删除文件夹", color = MaterialTheme.colorScheme.error) },
            text = { Text("确定要删除文件夹「${target.name.orEmpty()}」吗？文件夹内的会话不会被删除。") },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        busy = true
                        error = null
                        scope.launch {
                            try {
                                check(UserConfig.selectedAccount == accountSlot) { "当前账号已切换，请重试。" }
                                val req = TLRPC.TL_messages_updateDialogFilter().apply {
                                    flags = 0
                                    id = target.id
                                    filter = null
                                }
                                sendExpressiveRpc(accountSlot, req)
                                controller.loadRemoteFilters(true)
                                deleteCandidate = null
                                feedback = "已删除文件夹「${target.name.orEmpty()}」。"
                                revision++
                            } catch (c: CancellationException) {
                                throw c
                            } catch (err: Exception) {
                                error = formatExpressiveRpcError(err, "删除文件夹失败")
                                deleteCandidate = null
                            } finally {
                                busy = false
                            }
                        }
                    }
                ) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { deleteCandidate = null }) { Text(Ex.cancel) }
            }
        )
    }
}
