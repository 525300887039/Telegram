package org.telegram.ui.expressive

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Job
import org.telegram.tgnet.TLRPC

/** Null while resolving an unread target, zero for latest. Even equal ids have separate owners. */
internal class ChatJump(
    val id: Int?,
    val fromSearch: Boolean,
    val unread: CachedMessage? = null,
    /** On the way back to where the reader was: how far that row was scrolled. */
    val offset: Int? = null
) {
    var loading: Job? = null
    var scroll: Job? = null
}

/** What opens below the field, in the place of the keyboard. */
internal enum class ComposerPanel { Attach, Emoji, Bot }

/**
 * What is open, picked and reported on the screen of one chat. These are no variables of CachedChatBody, because each of
 * those takes a register, and another one in every lambda that uses it (see ChatComposerParts.kt for the limit).
 */
@Stable
internal class ChatScreenState {
    var actionError by mutableStateOf<String?>(null)
    var feedback by mutableStateOf<String?>(null)
    /** A message somebody went to that is not there, as it is hidden. */
    var hiddenAd by mutableStateOf<TLRPC.Message?>(null)

    // Messages
    var actionTarget by mutableStateOf<CachedMessage?>(null)
    var markAdTarget by mutableStateOf<List<CachedMessage>?>(null)
    var retrying by mutableStateOf<Int?>(null)
    var highlightMessageId by mutableStateOf<Int?>(null)
    var unreadFromJump by mutableStateOf<CachedMessage?>(null)
    var jump by mutableStateOf<ChatJump?>(null)
        private set
    /** Where quotes and pinned messages led away from, the last place at the end. */
    var cameFrom by mutableStateOf<List<ChatPlace>>(emptyList())
    /** Takes the reader back there. False if there is nowhere to go back to. */
    var wayBack: () -> Boolean = { false }

    val resolvingUnread get() = jump?.let { it.id == null } == true

    fun replaceJump(next: ChatJump? = null) {
        val old = jump
        jump = next
        old?.loading?.cancel()
        old?.scroll?.cancel()
    }
    var pinnedListOpen by mutableStateOf(false)
    var stickerSetInput by mutableStateOf<TLRPC.InputStickerSet?>(null)
    var contactCard by mutableStateOf<SharedContact?>(null)
    var secretInfoOpen by mutableStateOf(false)

    var selectedIds by mutableStateOf<Set<Int>>(emptySet())
    var batchForwardOpen by mutableStateOf(false)
    /** A single message that is being forwarded from the viewer. */
    var forwarding by mutableStateOf<CachedMessage?>(null)
    var batchDeleteOpen by mutableStateOf(false)

    // Bound to this login, chat and topic along with the rest of the screen.
    val search = ChatSearchState()

    // Composer
    var tooLong by mutableStateOf(false)
    /** There is room for a single one. */
    var panel by mutableStateOf<ComposerPanel?>(null)
    var unsentOpen by mutableStateOf(false)
    var pollOpen by mutableStateOf(false)
    var sendReviewActive by mutableStateOf(false)
    var externalSendNonce by mutableIntStateOf(0)
    var externalDraftToSend by mutableStateOf<LocalChatDraft?>(null)
    var textEditRevision by mutableIntStateOf(0)
    var cloudDraftNonce by mutableIntStateOf(0)
    /** 0 = no typing action outstanding. */
    var lastTypingSentMs by mutableLongStateOf(0L)

    // Inline message editing (ephemeral; never overwrites LocalChatDraft in ChatDraftStore)
    var editingMessage by mutableStateOf<CachedMessage?>(null)
    var editText by mutableStateOf("")
    var editEntitySpans by mutableStateOf<List<ComposerEntitySpan>>(emptyList())
    var editInitialText by mutableStateOf("")
    var editInitialSpans by mutableStateOf<List<ComposerEntitySpan>>(emptyList())
    var editEntitiesModified by mutableStateOf(false)
    var editBusy by mutableStateOf(false)
    var editError by mutableStateOf<String?>(null)
    var editDiscardPrompt by mutableStateOf(false)
    var editFocusNonce by mutableIntStateOf(0)

    val isEditing: Boolean get() = editingMessage != null
    val editingHasMedia: Boolean get() = editingMessage?.let { it.media != null && it.media.kind != MediaKind.WebPage } == true
    val editChanged: Boolean
        get() = editingMessage != null && (
            editText.trim() != editInitialText.trim() ||
                (editEntitiesModified && editEntitySpans != editInitialSpans)
            )

    fun startEditing(message: CachedMessage) {
        val initial = message.words
        val spans = tlEntitiesToComposerSpans(message.source?.entities.orEmpty())
        editingMessage = message
        editInitialText = initial
        editText = initial
        editInitialSpans = spans
        editEntitySpans = spans
        editEntitiesModified = false
        editBusy = false
        editError = null
        editDiscardPrompt = false
        tooLong = false
        if (panel == ComposerPanel.Attach || panel == ComposerPanel.Bot) panel = null
        editFocusNonce++
    }

    fun updateEditText(nextText: String) {
        if (!isEditing) return
        editEntitySpans = adjustEntitySpansForTextEdit(editText, nextText, editEntitySpans)
        editText = nextText
        editError = null
    }

    fun toggleEditStyle(start: Int, end: Int, style: ComposerFormatStyle, url: String = "") {
        if (!isEditing) return
        editEntitySpans = toggleEntitySpan(editEntitySpans, start, end, style, url = url)
        editEntitiesModified = true
        editError = null
    }

    fun clearEditFormatting() {
        if (!isEditing) return
        editEntitySpans = emptyList()
        editEntitiesModified = true
        editError = null
    }

    fun clearEditing() {
        editingMessage = null
        editText = ""
        editEntitySpans = emptyList()
        editInitialText = ""
        editInitialSpans = emptyList()
        editEntitiesModified = false
        editBusy = false
        editError = null
        editDiscardPrompt = false
        tooLong = false
    }

    fun requestCancelEditing() {
        if (!isEditing || editBusy) return
        if (editChanged) editDiscardPrompt = true else clearEditing()
    }

    var scheduledItems by mutableStateOf<List<ScheduledMessageItem>>(emptyList())
    var scheduledQueueOpen by mutableStateOf(false)
    var scheduledRefreshNonce by mutableIntStateOf(0)

    // Bots
    /** The message whose keyboard already had its turn to open by itself. */
    var offeredKeyboard by mutableIntStateOf(0)
    var keyboardSending by mutableStateOf(false)
    var keyboardConfirm by mutableStateOf<Pair<ActiveReplyKeyboard, String>?>(null)
    var pendingBotCallbackKey by mutableStateOf<String?>(null)
    var botCallbackAlert by mutableStateOf<String?>(null)
    var urlAuthPrompt by mutableStateOf<Pair<Int, UrlAuthOutcome.Ask>?>(null)
    var switchInlinePick by mutableStateOf<String?>(null)
    var inlineQuery by mutableStateOf<InlineQueryRequest?>(null)

    /** The bar that stands in for the composer, to join a channel or start a bot. */
    var specialBarBusy by mutableStateOf(false)
    var specialBarNotice by mutableStateOf<String?>(null)
}
