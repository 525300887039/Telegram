package org.telegram.ui.expressive

import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder

internal const val CHAT_MODE_DEFAULT = 0

internal enum class HomeTab {
    Chats,
    Contacts,
    Settings;

    /** P2-B8: localised at read time. */
    val label: String get() = when (this) {
        Chats -> Ex.tabChats
        Contacts -> Ex.tabContacts
        Settings -> Ex.tabSettings
    }
}

internal enum class ManageSection(val label: String) {
    Members(ExProfile.members),
    Requests(ExCommon.joinRequests),
    Topics(ExCommon.topics),
    /** P2-B4: title / about / username / slow mode / auto-delete / default rights / delete. */
    Settings(Ex.groupSettings),
    /** P2-B4: exported invite links. */
    Invites(Ex.inviteLinks)
}

internal enum class SettingsSubSection(val title: String) {
    Notifications(ExCommon.notificationsAndSounds),
    Privacy(ExCommon.privacyAndSecurity),
    /** How the app looks as well. */
    Chat(ExCommon.appearanceChats),
    AdFilter(ExSettings.adFilterManagement),
    DataStorage(ExCommon.dataAndStorage),
    Sessions(ExCommon.activeSessions),
    Proxy(ExSettings.proxy),
    Folders(ExCommon.folders),
    EditProfile(ExCommon.editProfile),
    Language(ExCommon.language)
}

/** One visit to a chat. The message or the search that it begins with is for the arrival: whoever comes back finds the chat as they left it. */
internal class ChatVisit {
    var arrived = false
    // The draft is shared between visits to a chat. A back-stack entry owns its own reading position.
    // A newly selected topic may have no rows yet. Its selection survives even then.
    var selectedKey: ChatKey? = null
    var place: ChatReadingPlace? = null
    var reader: (() -> ChatReadingPlace?)? = null
    var discussion: DiscussionAnchor? = null

    fun placeFor(key: ChatKey): ChatReadingPlace? = place?.takeIf { it.key == key }

    fun topicFor(selection: ChatSelection): Long = selectedKey?.takeIf {
        !it.isCommentThread && it.account == selection.account && it.dialogId == selection.dialogId
    }?.topicId ?: selection.initialTopicId
}

/** What a page has loaded. It is kept while other pages lie over it, so that whoever comes back finds the same list at the same place. */
internal class PageMemory {
    private val kept = HashMap<String, Any>()

    /** What the page does before something else is opened in its place: it asks, if something on it was not saved. */
    var asking: ((go: () -> Unit) -> Unit)? = null

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> keep(name: String, load: () -> T): T = kept.getOrPut(name, load) as T
}

private val LocalPageMemory = staticCompositionLocalOf<PageMemory?> { null }

/** Like remember, but for as long as the page can be gone back to. */
@Composable
internal fun <T : Any> rememberInPage(name: String, load: () -> T): T {
    val page = LocalPageMemory.current
    return remember(page, name) { page?.keep(name, load) ?: load() }
}

/** As long as something on this page is [changed], nothing leads away from it without a question: no arrow, no tab and no other line of the list. */
@Composable
internal fun AskBeforeLeaving(changed: Boolean, onLeave: () -> Unit) {
    val ask = askingFirst(changed)
    OnBack(enabled = changed) { ask(onLeave) }
    val page = LocalPageMemory.current ?: return
    DisposableEffect(page, changed) {
        if (changed) page.asking = ask
        onDispose { page.asking = null }
    }
}

/** The open page. The ones under it keep what they saved and what they loaded until they are closed. */
@Composable
internal fun OpenPage(nav: ExpressiveNavState, page: ExpressiveDestination, content: @Composable () -> Unit) {
    val holder = rememberSaveableStateHolder()
    val memory = remember(page) { nav.memoryOf(page) }
    val shown = remember { HashSet<PageMemory>() }
    SideEffect {
        shown += memory
        shown.filterNot(nav::remembers).forEach { shown -= it; holder.removeState(System.identityHashCode(it)) }
    }
    CompositionLocalProvider(LocalPageMemory provides memory) {
        holder.SaveableStateProvider(System.identityHashCode(memory), content)
    }
}

internal sealed interface ExpressiveDestination {
    data object Home : ExpressiveDestination
    data class Chat(
        val selection: ChatSelection,
        val initialAnchorId: Int = 0,
        val autoOpenSearch: Boolean = false,
        val visit: ChatVisit = ChatVisit()
    ) : ExpressiveDestination
    data class Profile(val selection: ChatSelection) : ExpressiveDestination
    data class GroupManagement(
        val selection: ChatSelection,
        val initialSection: ManageSection = ManageSection.Members
    ) : ExpressiveDestination
    data class ChannelComments(
        val selection: ChatSelection,
        val channelMessageId: Int,
        val discussionDialogId: Long,
        val postPreview: String = "",
        val commentId: Int = 0,
        val visit: ChatVisit = ChatVisit()
    ) : ExpressiveDestination
    data class CreateGroup(val account: DialogAccount) : ExpressiveDestination
    data class CreateChannel(val account: DialogAccount) : ExpressiveDestination
    data class AddContact(val account: DialogAccount) : ExpressiveDestination
    data class SettingsSub(val section: SettingsSubSection) : ExpressiveDestination
    data class ReactionRank(
        val selection: ChatSelection,
        val seedMessages: List<CachedMessage> = emptyList()
    ) : ExpressiveDestination
    data class ShareSheet(val pending: ExpressivePendingShare, val owner: DialogAccount? = null) : ExpressiveDestination {
        // Keep attempted destinations across lock/unlock and remounts of this sheet only.
        val session = ShareSession(pending, owner)
    }
}

/** Strongly-typed navigation back stack for Expressive screens and future dual-pane layouts. */
internal class ExpressiveNavState(initialTab: HomeTab = HomeTab.Chats) {
    var homeTab by mutableStateOf(initialTab)
    var visibleChat by mutableStateOf<ChatKey?>(null)
    /** The chat list on the screen. The back key undoes a selection, a search or a folder there before it leaves the app. */
    var dialogList: DialogListView? = null
    private var leftChat: Pair<ChatKey, Long>? = null

    fun leaveChat(key: ChatKey) { leftChat = key to android.os.SystemClock.elapsedRealtime() }

    /** Whether this chat was on the screen a moment ago: another window size takes it down and puts it up again. */
    fun returnsTo(key: ChatKey): Boolean = leftChat?.let { it.first == key && android.os.SystemClock.elapsedRealtime() - it.second < 2_000L } == true

    fun topicFor(selection: ChatSelection): Long = visibleChat?.takeIf {
        it.account == selection.account && it.dialogId == selection.dialogId
    }?.topicId ?: (current as? ExpressiveDestination.Chat)?.visit?.topicFor(selection) ?: selection.initialTopicId
    val backStack = mutableStateListOf<ExpressiveDestination>(ExpressiveDestination.Home)
    private val memories = java.util.IdentityHashMap<ExpressiveDestination, PageMemory>()

    /** What the open page keeps, and with it what the pages under it keep. That of a closed page is gone. */
    fun memoryOf(page: ExpressiveDestination): PageMemory {
        memories.keys.retainAll { known -> backStack.any { it === known } }
        return memories.getOrPut(page) { PageMemory() }
    }

    fun remembers(memory: PageMemory): Boolean = memories.values.any { it === memory }

    /** Goes somewhere else, unless the open page has something to ask first. */
    fun leaving(go: () -> Unit) { memories[current]?.asking?.invoke(go) ?: go() }

    val current: ExpressiveDestination
        get() = backStack.lastOrNull() ?: ExpressiveDestination.Home

    val canPop: Boolean
        get() = backStack.size > 1

    fun push(destination: ExpressiveDestination) {
        if (destination == ExpressiveDestination.Home) {
            resetToHome()
            return
        }
        backStack.add(destination)
    }

    private fun chat(selection: ChatSelection, anchorId: Int, search: Boolean = false) =
        ExpressiveDestination.Chat(selection.copy(initialAnchorId = anchorId), anchorId, search)

    private fun ExpressiveDestination?.shows(selection: ChatSelection): Boolean =
        this is ExpressiveDestination.Chat && this.selection.dialogId == selection.dialogId && this.selection.account == selection.account

    fun openChat(selection: ChatSelection, initialAnchorId: Int = 0, autoOpenSearch: Boolean = false) {
        val next = chat(selection, initialAnchorId, autoOpenSearch)
        if (current.shows(selection)) visitAgain(backStack.lastIndex, next) else push(next)
    }

    /** Whether the way back from the open page leads to this chat. */
    fun cameFrom(selection: ChatSelection): Boolean = backStack.getOrNull(backStack.lastIndex - 1).shows(selection)

    /** A message that a page names is shown over that page, which stays as it is for the way back. */
    fun openMessage(selection: ChatSelection, messageId: Int) = push(chat(selection, messageId))

    fun openFromList(selection: ChatSelection, initialAnchorId: Int = 0) = openFromList(chat(selection, initialAnchorId))

    /** What is chosen in the list takes the place of all that is open beside it. A chat that is open there already stays as it is. */
    fun openFromList(next: ExpressiveDestination) {
        val open = backStack.getOrNull(1)
        val stays = open == next || next is ExpressiveDestination.Chat && open.shows(next.selection)
        while (backStack.size > if (stays) 2 else 1) backStack.removeAt(backStack.lastIndex)
        if (!stays) push(next) else if (next is ExpressiveDestination.Chat) visitAgain(1, next)
    }

    /** The chat at [index] stays as it is, unless the visit leads to a message or the search in it. */
    private fun visitAgain(index: Int, next: ExpressiveDestination.Chat) {
        val known = (backStack[index] as? ExpressiveDestination.Chat)?.selection?.copy(initialAnchorId = 0)
        if (next.initialAnchorId != 0 || next.autoOpenSearch || next.selection != known) backStack[index] = next
    }

    fun pop(): Boolean {
        if (backStack.size > 1) {
            backStack.removeAt(backStack.lastIndex)
            return true
        }
        if (homeTab != HomeTab.Chats) {
            homeTab = HomeTab.Chats
            return true
        }
        return false
    }

    /** Leads back to the chat that was read last, if one is open. */
    fun wayToOpenChat(): ExpressiveIncomingAction.OpenChatById? = backStack.asReversed().firstNotNullOfOrNull { page ->
        when (page) {
            is ExpressiveDestination.Chat -> page.selection to page.visit.topicFor(page.selection)
            is ExpressiveDestination.ChannelComments -> page.selection to 0L
            else -> null
        }
    }?.let { (chat, topic) -> ExpressiveIncomingAction.OpenChatById(chat.account.slot, chat.dialogId, topicId = topic, accountKey = chat.account.key) }

    /** Only the owner of the visible sheet can complete or cancel it. */
    fun finishShare(token: Long, target: ChatSelection? = null): Boolean {
        if ((current as? ExpressiveDestination.ShareSheet)?.pending?.token != token) return false
        pop()
        if (target != null) popToChatOrOpen(target)
        return true
    }

    fun popToChatOrOpen(selection: ChatSelection, initialAnchorId: Int = 0, autoOpenSearch: Boolean = false) {
        val chatIndex = backStack.indexOfLast { it.shows(selection) }
        if (chatIndex >= 0) {
            while (backStack.lastIndex > chatIndex) {
                backStack.removeAt(backStack.lastIndex)
            }
            visitAgain(chatIndex, chat(selection, initialAnchorId, autoOpenSearch))
        } else {
            openChat(selection, initialAnchorId, autoOpenSearch)
        }
    }

    /** A tab of the rail. The chats are the plain list then, not a search in it. Without room [beside] it, an open page makes way. */
    fun selectTab(tab: HomeTab, list: DialogListView?, beside: Boolean) {
        if (tab == HomeTab.Chats) {
            list?.cancelSelection()
            list?.stopSearch()
        }
        // A page of settings belongs to its tab. A chat stays open beside any of them.
        val settings = tab != HomeTab.Settings && backStack.getOrNull(1) is ExpressiveDestination.SettingsSub
        if (beside && !settings) homeTab = tab else resetToHome(tab)
    }

    /** The search of the rail, from any page. */
    fun searchChats(list: DialogListView, beside: Boolean) {
        if (beside && backStack.getOrNull(1) !is ExpressiveDestination.SettingsSub) homeTab = HomeTab.Chats else resetToHome(HomeTab.Chats)
        list.search()
    }

    fun resetToHome(tab: HomeTab = HomeTab.Chats) {
        backStack.clear()
        backStack.add(ExpressiveDestination.Home)
        homeTab = tab
    }

    fun clearForAccountChange() {
        resetToHome(HomeTab.Chats)
    }
}
