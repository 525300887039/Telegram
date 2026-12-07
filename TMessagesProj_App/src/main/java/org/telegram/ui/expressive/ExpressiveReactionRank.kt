package org.telegram.ui.expressive

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.telegram.messenger.*
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.TLRPC

private enum class RankRangeOption(val label: String) {
    Loaded("已加载"),
    Today("今天"),
    Unread("未读"),
    Days7("近 7 天"),
    Days30("近 30 天"),
    Days60("近 60 天"),
    Custom("自定义天数…")
}

private fun reactionKeyLabel(key: ChannelReactionRankController.ReactionKey): String =
    formatReactionKeyLabel(key.type, key.emoji, key.documentId)

/** P1-12: custom emoji reactions keep a distinct visible label instead of all collapsing into "✨". */
internal fun formatReactionKeyLabel(type: Int, emoji: String?, documentId: Long): String = when (type) {
    ChannelReactionRankController.ReactionKey.TYPE_EMOJI -> emoji.orEmpty().ifBlank { "👍" }
    ChannelReactionRankController.ReactionKey.TYPE_PAID -> "⭐"
    else -> if (documentId != 0L) "✨#${(documentId and 0x7fffffffffffffffL) % 10000}" else "✨"
}

/** P1-12: opened from the profile (no loaded messages) → start with a real 7-day cloud scan. */
internal fun initialReactionRankUsesCloudScan(seedCount: Int): Boolean = seedCount == 0

@Composable
internal fun ExpressiveReactionRankScreen(
    selection: ChatSelection,
    seedMessages: List<CachedMessage>,
    onJumpToMessage: (Int) -> Unit
) {
    val slot = selection.account.slot
    var selectedRange by remember(selection) {
        mutableStateOf(if (initialReactionRankUsesCloudScan(seedMessages.size)) RankRangeOption.Days7 else RankRangeOption.Loaded)
    }
    var customDays by remember(selection) { mutableIntStateOf(14) }
    var customDaysDialogOpen by remember { mutableStateOf(false) }
    var keyword by remember(selection) { mutableStateOf("") }
    val selectedReactionKeys = remember(selection) { mutableStateListOf<ChannelReactionRankController.ReactionKey>() }
    var revision by remember(selection) { mutableIntStateOf(0) }
    var checkedMessages by remember(selection) { mutableIntStateOf(0) }
    var isLoading by remember(selection) { mutableStateOf(false) }
    var loadError by remember(selection) { mutableStateOf<String?>(null) }

    val controllerHolder = remember(selection) { arrayOfNulls<ChannelReactionRankController>(1) }

    DisposableEffect(selection) {
        val seedObjs = ArrayList<MessageObject>(seedMessages.size)
        seedMessages.forEach { msg ->
            msg.source?.let { src ->
                seedObjs.add(MessageObject(slot, src, false, false))
            }
        }
        val delegate = object : ChannelReactionRankController.Delegate {
            override fun onDataChanged(checked: Int, loading: Boolean) {
                checkedMessages = checked
                isLoading = loading
                if (loading) loadError = null
                revision++
            }

            override fun onLoadError(error: TLRPC.TL_error?) {
                isLoading = false
                loadError = error?.text?.takeIf { it.isNotBlank() }?.let { "加载频道历史失败（$it）" } ?: "加载频道历史失败，请重试。"
                revision++
            }
        }
        val ctrl = ChannelReactionRankController(
            slot,
            selection.dialogId,
            ConnectionsManager.generateClassGuid(),
            seedObjs,
            delegate
        )
        controllerHolder[0] = ctrl
        ctrl.load(
            if (initialReactionRankUsesCloudScan(seedMessages.size)) ChannelReactionRankController.RangeSpec.last7Days()
            else ChannelReactionRankController.RangeSpec.loaded(),
            false
        )

        val center = NotificationCenter.getInstance(slot)
        val obs = NotificationCenter.NotificationCenterDelegate { id, account, args ->
            if (account != slot || args.isEmpty()) return@NotificationCenterDelegate
            when (id) {
                NotificationCenter.didUpdateReactions -> {
                    val did = args[0] as? Long ?: return@NotificationCenterDelegate
                    if (did == selection.dialogId && args.size > 2 && args[2] is TLRPC.TL_messageReactions) {
                        ctrl.updateReactions(args[1] as Int, args[2] as TLRPC.TL_messageReactions)
                    }
                }
                NotificationCenter.didReceiveNewMessages -> {
                    val did = args[0] as? Long ?: return@NotificationCenterDelegate
                    val scheduled = args.size > 2 && (args[2] as? Boolean == true)
                    val mode = if (args.size > 3) (args[3] as? Int ?: CHAT_MODE_DEFAULT) else CHAT_MODE_DEFAULT
                    if (did == selection.dialogId && !scheduled && mode == CHAT_MODE_DEFAULT && args.size > 1) {
                        @Suppress("UNCHECKED_CAST")
                        (args[1] as? ArrayList<MessageObject>)?.let { ctrl.addNewMessages(it) }
                    }
                }
                NotificationCenter.replaceMessagesObjects -> {
                    val did = args[0] as? Long ?: return@NotificationCenterDelegate
                    if (did == selection.dialogId && args.size > 1) {
                        @Suppress("UNCHECKED_CAST")
                        (args[1] as? ArrayList<MessageObject>)?.let { ctrl.replaceMessages(it) }
                    }
                }
            }
        }
        center.addObserver(obs, NotificationCenter.didUpdateReactions)
        center.addObserver(obs, NotificationCenter.didReceiveNewMessages)
        center.addObserver(obs, NotificationCenter.replaceMessagesObjects)

        onDispose {
            center.removeObserver(obs, NotificationCenter.didUpdateReactions)
            center.removeObserver(obs, NotificationCenter.didReceiveNewMessages)
            center.removeObserver(obs, NotificationCenter.replaceMessagesObjects)
            ctrl.destroy()
            controllerHolder[0] = null
        }
    }

    fun applyRange(opt: RankRangeOption, days: Int = customDays) {
        selectedRange = opt
        val ctrl = controllerHolder[0] ?: return
        val spec = when (opt) {
            RankRangeOption.Loaded -> ChannelReactionRankController.RangeSpec.loaded()
            RankRangeOption.Today -> ChannelReactionRankController.RangeSpec.today()
            RankRangeOption.Unread -> ChannelReactionRankController.RangeSpec.unread()
            RankRangeOption.Days7 -> ChannelReactionRankController.RangeSpec.last7Days()
            RankRangeOption.Days30 -> ChannelReactionRankController.RangeSpec.last30Days()
            RankRangeOption.Days60 -> ChannelReactionRankController.RangeSpec.last60Days()
            RankRangeOption.Custom -> ChannelReactionRankController.RangeSpec.customDays(days)
        }
        ctrl.load(spec, false)
    }

    val ctrl = controllerHolder[0]
    val availableReactions = remember(revision, ctrl) {
        ctrl?.availableReactions.orEmpty()
    }
    val rankedResults = remember(revision, keyword, selectedReactionKeys.toList(), ctrl) {
        if (ctrl == null) emptyList()
        else {
            val selectedSet = if (selectedReactionKeys.isEmpty()) null else HashSet(selectedReactionKeys)
            ctrl.getRankedMessages(selectedSet, keyword, 50)
        }
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            RankRangeOption.entries.forEach { opt ->
                val label = if (opt == RankRangeOption.Custom && selectedRange == RankRangeOption.Custom) {
                    "近 $customDays 天"
                } else opt.label
                FilterChip(
                    selected = selectedRange == opt,
                    onClick = {
                        if (opt == RankRangeOption.Custom) customDaysDialogOpen = true
                        else applyRange(opt)
                    },
                    label = { Text(label) },
                    shape = RoundedCornerShape(16.dp)
                )
            }
        }

        OutlinedTextField(
            value = keyword,
            onValueChange = { keyword = it },
            placeholder = { Text("按正文关键词筛选消息") },
            leadingIcon = { Icon(ExpressiveIcons.Search, null, Modifier.size(20.dp)) },
            trailingIcon = if (keyword.isNotEmpty()) ({
                IconButton(onClick = { keyword = "" }) {
                    Icon(ExpressiveIcons.Close, contentDescription = "清除", modifier = Modifier.size(18.dp))
                }
            }) else null,
            singleLine = true,
            shape = RoundedCornerShape(24.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 2.dp)
        )

        if (availableReactions.isNotEmpty()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 14.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                FilterChip(
                    selected = selectedReactionKeys.isEmpty(),
                    onClick = { selectedReactionKeys.clear() },
                    label = { Text("全部回应") },
                    shape = RoundedCornerShape(14.dp)
                )
                availableReactions.forEach { opt ->
                    val active = selectedReactionKeys.contains(opt.key)
                    FilterChip(
                        selected = active,
                        onClick = {
                            if (active) selectedReactionKeys.remove(opt.key) else selectedReactionKeys.add(opt.key)
                        },
                        label = { Text("${reactionKeyLabel(opt.key)} ${opt.count}") },
                        shape = RoundedCornerShape(14.dp)
                    )
                }
            }
        }

        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                if (isLoading) "正在拉取历史 · 已统计 $checkedMessages 条"
                else "已统计 $checkedMessages 条消息 · Top ${rankedResults.size}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (ctrl != null && !ctrl.currentRange.isLoadedOnly) {
                TextButton(
                    onClick = { loadError = null; ctrl.refresh() },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                ) { Text("刷新") }
            }
        }

        if (isLoading) {
            LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 14.dp))
        }
        loadError?.let {
            Text(
                it,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
            )
        }

        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (rankedResults.isEmpty() && !isLoading) {
                item("rank-empty") {
                    Column(
                        Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 40.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(ExpressiveIcons.Trophy, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(36.dp))
                        Text("该范围内暂无带回应的消息", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (selectedRange == RankRangeOption.Loaded) {
                            Text("可切换上方「近 7 天 / 近 30 天」拉取更多历史排行", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
            itemsIndexed(rankedResults, key = { _, res -> res.message.messageId }) { index, res ->
                val msg = res.message
                val dateText = remember(msg.date) {
                    runCatching { LocaleController.formatDateTime(msg.date.toLong(), true) }.getOrDefault("")
                }
                val topReactions = remember(msg) {
                    msg.reactionCounts.entries
                        .sortedByDescending { it.value }
                        .take(5)
                        .joinToString("  ") { "${reactionKeyLabel(it.key)} ${it.value}" }
                }
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth().clickable { onJumpToMessage(msg.messageId) }
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(14.dp),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = if (index < 3) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh
                        ) {
                            Text(
                                "#${index + 1}",
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold,
                                color = if (index < 3) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                msg.text.ifBlank { "媒体 / 附件消息 #${msg.messageId}" },
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (topReactions.isNotBlank()) {
                                Text(topReactions, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                            }
                            val meta = listOfNotNull(
                                dateText.takeIf { it.isNotBlank() },
                                if (msg.views > 0) "${msg.views} 浏览" else null,
                                if (msg.forwards > 0) "${msg.forwards} 转发" else null
                            ).joinToString(" · ")
                            if (meta.isNotBlank()) {
                                Text(meta, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Text(
                                "${res.selectedReactionCount}",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Text("回应", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }

    if (customDaysDialogOpen) {
        var daysText by remember { mutableStateOf(customDays.toString()) }
        AlertDialog(
            onDismissRequest = { customDaysDialogOpen = false },
            shape = RoundedCornerShape(24.dp),
            title = { Text("自定义统计天数") },
            text = {
                OutlinedTextField(
                    value = daysText,
                    onValueChange = { daysText = it.filter(Char::isDigit).take(4) },
                    label = { Text("最近天数（1 - 3650）") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    shape = RoundedCornerShape(14.dp)
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val parsed = (daysText.toIntOrNull() ?: 14).coerceIn(1, 3650)
                    customDays = parsed
                    customDaysDialogOpen = false
                    applyRange(RankRangeOption.Custom, parsed)
                }) { Text(Ex.ok) }
            },
            dismissButton = {
                TextButton(onClick = { customDaysDialogOpen = false }) { Text(Ex.cancel) }
            }
        )
    }
}
