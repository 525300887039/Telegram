package org.telegram.ui.expressive

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.telegram.tgnet.TLRPC

/**
 * What is open, picked and reported on the screen of one chat. These are no variables of CachedChatBody, because each of
 * those takes a register, and another one in every lambda that uses it (see ChatComposerParts.kt for the limit).
 */
@Stable
internal class ChatScreenState {
    var actionError by mutableStateOf<String?>(null)
    var feedback by mutableStateOf<String?>(null)

    // Messages
    var actionTarget by mutableStateOf<CachedMessage?>(null)
    var retrying by mutableStateOf<Int?>(null)
    var highlightMessageId by mutableStateOf<Int?>(null)
    var pendingJumpId by mutableStateOf<Int?>(null)
    var pinnedListOpen by mutableStateOf(false)
    var stickerSetInput by mutableStateOf<TLRPC.InputStickerSet?>(null)
    var contactCard by mutableStateOf<SharedContact?>(null)
    var secretInfoOpen by mutableStateOf(false)

    var selectedIds by mutableStateOf<Set<Int>>(emptySet())
    var batchForwardOpen by mutableStateOf(false)
    var batchDeleteOpen by mutableStateOf(false)

    // Search in the cloud
    var cloudHits by mutableStateOf<List<CloudSearchHit>>(emptyList())
    var cloudCursor by mutableIntStateOf(0)
    var cloudSearching by mutableStateOf(false)
    var cloudQuery by mutableStateOf("")

    // Composer
    var tooLong by mutableStateOf(false)
    var emojiPanelOpen by mutableStateOf(false)
    var sendReviewActive by mutableStateOf(false)
    var externalSendNonce by mutableIntStateOf(0)
    var externalDraftToSend by mutableStateOf<LocalChatDraft?>(null)
    var textEditRevision by mutableIntStateOf(0)
    var cloudDraftNonce by mutableIntStateOf(0)
    /** 0 = no typing action outstanding. */
    var lastTypingSentMs by mutableLongStateOf(0L)

    var scheduledItems by mutableStateOf<List<ScheduledMessageItem>>(emptyList())
    var scheduledQueueOpen by mutableStateOf(false)
    var scheduledRefreshNonce by mutableIntStateOf(0)

    // Bots
    var replyKeyboardOpen by mutableStateOf(false)
    var dismissedReplyKeyboardMsgId by mutableIntStateOf(0)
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
