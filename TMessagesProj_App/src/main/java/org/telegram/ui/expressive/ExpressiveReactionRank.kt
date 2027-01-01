package org.telegram.ui.expressive

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.telegram.messenger.*
import org.telegram.messenger.ChannelReactionRankController.RangeSpec
import org.telegram.messenger.ChannelReactionRankController.RankedResult
import org.telegram.messenger.ChannelReactionRankController.ReactionKey
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.TLRPC

internal enum class RankRange(val label: String) {
    Today(ExChat.today),
    Unread(ExCommon.unread),
    Days7(ExChat.last7Days),
    Days30(ExChat.last30Days),
    Days60(ExChat.last60Days),
    Custom(ExChat.custom);

    /** [days] is how many they are with [Custom]. */
    fun spec(days: Int): RangeSpec = when (this) {
        Today -> RangeSpec.today()
        Unread -> RangeSpec.unread()
        Days7 -> RangeSpec.last7Days()
        Days30 -> RangeSpec.last30Days()
        Days60 -> RangeSpec.last60Days()
        Custom -> RangeSpec.customDays(days)
    }
}

/** What a counted reaction looks like; a paid one is a star. */
internal fun rankedReaction(key: ReactionKey): ReactionOption = when (key.type) {
    ReactionKey.TYPE_CUSTOM_EMOJI -> ReactionOption(documentId = key.documentId)
    ReactionKey.TYPE_PAID -> ReactionOption("⭐")
    else -> ReactionOption(key.emoji.orEmpty().ifBlank { "👍" })
}

/** Counts the reactions to the posts of a channel. Those of [seeds] are ranked at once, and the others as they come. */
@Stable
internal class RankSource(selection: ChatSelection, seeds: List<CachedMessage>) : ChannelReactionRankController.Delegate {
    private val slot = selection.account.slot
    private val dialogId = selection.dialogId
    private var controller = controllerFor(seeds.mapNotNull { it.source }.map { MessageObject(slot, it, false, false) })
    private val observer = NotificationCenter.NotificationCenterDelegate { id, _, args -> update(id, args) }
    private var counting: RangeSpec? = null
    var revision by mutableIntStateOf(0)
        private set
    var checked by mutableIntStateOf(0)
        private set
    var loading by mutableStateOf(true)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    private fun controllerFor(known: List<MessageObject>) = ChannelReactionRankController(slot, dialogId, ConnectionsManager.generateClassGuid(), known, this)

    override fun onDataChanged(checked: Int, loading: Boolean) {
        this.checked = checked
        this.loading = loading
        if (loading) error = null
        revision++
    }

    override fun onLoadError(error: TLRPC.TL_error?) {
        loading = false
        this.error = if (error == null) ExChat.countIncompletePleaseTryAgain else failureText(ExpressiveRpcException(error.code, error.text.orEmpty()), ExChat.countIncomplete)
        revision++
    }

    fun count(range: RangeSpec, afresh: Boolean = false) {
        counting = range
        controller.load(range, afresh)
    }

    /** Keeps up with the channel while the ranking is on the screen. What is counted already is not counted again. */
    fun open(range: RangeSpec) {
        val center = NotificationCenter.getInstance(slot)
        EVENTS.forEach { center.addObserver(observer, it) }
        if (counting == null) count(range) else if (loading) {
            // It was left before it was through.
            controller = controllerFor(controller.getRankedMessages(null, null, 0).mapNotNull { it.message.messageObject })
            count(range)
        }
    }

    fun leave() {
        val center = NotificationCenter.getInstance(slot)
        EVENTS.forEach { center.removeObserver(observer, it) }
        if (loading) controller.destroy()
    }

    fun ranked(reactions: Set<ReactionKey>, keyword: String): List<RankedResult> {
        val results = controller.getRankedMessages(reactions.ifEmpty { null }, keyword, 0)
        val hidden = LocalAdFilter.getInstance(slot).hiddenInBatch(dialogId, results.mapNotNull { it.message.messageObject?.messageOwner }, false)
        return results.asSequence().filterNot { it.message.messageObject?.messageOwner in hidden }.take(50).toList()
    }

    /** The reactions that were found, and how many there are of each. */
    fun reactions(): List<Pair<ReactionKey, Int>> = controller.availableReactions.map { it.key to it.count }

    private fun update(id: Int, args: Array<out Any?>) {
        if (id == NotificationCenter.adFilterChanged) {
            revision++
            return
        }
        if (args.size < 2 || args[0] != dialogId) return
        @Suppress("UNCHECKED_CAST")
        when (id) {
            NotificationCenter.didUpdateReactions -> (args.getOrNull(2) as? TLRPC.TL_messageReactions)?.let { controller.updateReactions(args[1] as Int, it) }
            NotificationCenter.didReceiveNewMessages -> {
                val scheduled = args.getOrNull(2) == true || (args.getOrNull(3) as? Int ?: CHAT_MODE_DEFAULT) != CHAT_MODE_DEFAULT
                if (!scheduled) (args[1] as? ArrayList<MessageObject>)?.let { controller.addNewMessages(it) }
            }
            NotificationCenter.replaceMessagesObjects -> (args[1] as? ArrayList<MessageObject>)?.let { controller.replaceMessages(it) }
        }
    }

    private companion object {
        val EVENTS = intArrayOf(NotificationCenter.adFilterChanged, NotificationCenter.didUpdateReactions, NotificationCenter.didReceiveNewMessages, NotificationCenter.replaceMessagesObjects)
    }
}

/** A ranking: what it was narrowed down to, what was counted and how far down it was read, for whoever comes back to it from a post. */
@Stable
internal class RankVisit(val source: RankSource) {
    var range by mutableStateOf(RankRange.Days7)
    var days by mutableIntStateOf(14)
    var searching by mutableStateOf(false)
    var keyword by mutableStateOf("")
    val reactions = mutableStateListOf<ReactionKey>()
    val position = LazyListState()
    val spec: RangeSpec get() = range.spec(days)
}

@Composable
internal fun ExpressiveReactionRankScreen(
    selection: ChatSelection,
    seedMessages: List<CachedMessage>,
    onJumpToMessage: (Int) -> Unit,
    visit: RankVisit = rememberInPage("rank") { RankVisit(RankSource(selection, seedMessages)) }
) {
    val source = visit.source
    DisposableEffect(source) {
        source.open(visit.spec)
        onDispose { source.leave() }
    }
    val position = visit.position
    var choosingDays by remember { mutableStateOf(false) }
    val chosen = visit.reactions.toSet()
    val found = remember(source.revision) { source.reactions() }
    val results = remember(source.revision, visit.keyword, chosen) { source.ranked(chosen, visit.keyword) }
    // LazyColumn keeps the first row in place, which would leave a post with more reactions out of view above it.
    DisposableEffect(results) {
        if (position.firstVisibleItemIndex == 0 && position.firstVisibleItemScrollOffset == 0 && !position.isScrollInProgress) position.requestScrollToItem(0)
        onDispose { }
    }
    fun count(range: RankRange, days: Int = visit.days) {
        visit.range = range
        visit.days = days
        position.requestScrollToItem(0)
        source.count(visit.spec)
    }

    if (visit.searching) HideKeyboardWhileMoving(position)
    Column(Modifier.fillMaxSize()) {
        if (visit.searching) TakeBar(onBack = { visit.searching = false; visit.keyword = "" }) {
            BarSearchField(visit.keyword, 0) { visit.keyword = it; position.requestScrollToItem(0) }
        } else ChatBarTools {
            BarButton(ExpressiveIcons.Refresh, ExChat.recount, enabled = !source.loading) { source.count(visit.spec, afresh = true) }
            BarButton(ExpressiveIcons.Search, Ex.search) { visit.searching = true }
        }
        RankRanges(visit) { range -> if (range == RankRange.Custom) choosingDays = true else count(range) }
        val filter = rememberPulledRow(position, held = chosen.isNotEmpty())
        Box(Modifier.weight(1f)) {
            PulledRow(filter, row = {
                if (found.isNotEmpty() || chosen.isNotEmpty()) RankReactions(selection.account, found, chosen) { key ->
                    if (key == null) visit.reactions.clear() else if (!visit.reactions.remove(key)) visit.reactions.add(key)
                    position.requestScrollToItem(0)
                }
            }) {
                LazyColumn(Modifier.fillMaxSize().nestedScroll(filter), position, PaddingValues(bottom = 16.dp)) {
                    itemsIndexed(results, { _, result -> result.message.messageId }) { index, result ->
                        RankRow(selection.account, index + 1, result) { onJumpToMessage(result.message.messageId) }
                    }
                    item("end") { RankEnd(source, visit.keyword, results.isEmpty()) { source.count(visit.spec, afresh = true) } }
                }
            }
            if (source.loading && results.isNotEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
    }
    if (choosingDays) RankDaysDialog(visit.days, onChoose = { choosingDays = false; count(RankRange.Custom, it) }) { choosingDays = false }
}

@Composable
private fun RankRanges(visit: RankVisit, onChoose: (RankRange) -> Unit) = Row(
    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = PAGE_EDGE), Arrangement.spacedBy(8.dp)
) {
    RankRange.entries.forEach { range ->
        val label = if (range == RankRange.Custom && visit.range == range) ExChat.lastDays(visit.days) else range.label
        FilterChip(visit.range == range, { onChoose(range) }, { Text(label) }, shape = RoundedCornerShape(14.dp))
    }
}

/** Which reactions count. Null stands for all of them. */
@Composable
private fun RankReactions(account: DialogAccount, found: List<Pair<ReactionKey, Int>>, chosen: Set<ReactionKey>, onToggle: (ReactionKey?) -> Unit) = Row(
    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = PAGE_EDGE), Arrangement.spacedBy(6.dp)
) {
    FilterChip(chosen.isEmpty(), { onToggle(null) }, { Text(ExChat.allReactions) }, shape = RoundedCornerShape(14.dp))
    // One that nobody gave in this time can still be taken away again.
    (found + chosen.filter { key -> found.none { it.first == key } }.map { it to 0 }).forEach { (key, count) ->
        FilterChip(key in chosen, { onToggle(key) }, { ReactionText(account, listOf(rankedReaction(key) to "${count}")) }, shape = RoundedCornerShape(14.dp))
    }
}

/** A post, and at the end of its line how many of the reactions that count it has. */
@Composable
private fun RankRow(account: DialogAccount, place: Int, result: RankedResult, onClick: () -> Unit) {
    val message = result.message
    val reactions = remember(message) {
        message.reactionCounts.entries.sortedByDescending { it.value }.take(5).map { rankedReaction(it.key) to it.value.toString() }
    }
    val facts = listOfNotNull(
        formatDialogTime(message.date).takeIf { it.isNotEmpty() },
        if (message.views > 0) ExChat.views(message.views) else null,
        if (message.forwards > 0) ExChat.forwards(message.forwards) else null
    ).joinToString(" · ")
    val best = place <= 3
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = PAGE_EDGE, vertical = 10.dp), Arrangement.spacedBy(12.dp)) {
        Text(
            "${place}", Modifier.widthIn(min = 24.dp), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center,
            fontWeight = if (best) FontWeight.Bold else FontWeight.Normal, color = if (best) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
        )
        Column(Modifier.weight(1f), Arrangement.spacedBy(4.dp)) {
            Text(message.text.ifBlank { ExChat.photoVideoOrFile }, style = MaterialTheme.typography.bodyMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                if (reactions.isNotEmpty()) ReactionText(account, reactions, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                if (facts.isNotEmpty()) Text(facts, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Text("${result.selectedReactionCount}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
    }
}

@Composable
private fun RankEnd(source: RankSource, keyword: String, empty: Boolean, onRetry: () -> Unit) {
    val error = source.error
    when {
        error != null -> PageNote(error, onRetry = onRetry)
        empty && source.loading -> PageLoading()
        empty -> PageNote(if (keyword.isBlank()) ExChat.noMessagesWithReactionsInThis else ExChat.noMessagesWithReactionsFound)
        else -> Text(
            ExChat.countedMessages(source.checked), Modifier.fillMaxWidth().padding(vertical = 12.dp), style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center
        )
    }
}

@Composable
private fun RankDaysDialog(days: Int, onChoose: (Int) -> Unit, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf("${days}") }
    val chosen = text.toIntOrNull()?.takeIf { it in 1..3650 }
    AskDialog(ExChat.howManyRecentDaysToCount, ExChat.count, onAction = { chosen?.let(onChoose) }, onDismiss = askingToLeave(text != "${days}", onDismiss), enabled = chosen != null) {
        OutlinedTextField(
            text, { text = it.filter(Char::isDigit).take(4) }, Modifier.fillMaxWidth(), label = { Text(ExChat.days13650) }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), shape = RoundedCornerShape(16.dp)
        )
    }
}
