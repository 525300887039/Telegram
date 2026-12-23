package org.telegram.ui.expressive

import androidx.compose.runtime.*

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
    Members("成员"),
    Requests("加入申请"),
    Topics("话题"),
    /** P2-B4: title / about / username / slow mode / auto-delete / default rights / delete. */
    Settings("资料与设置"),
    /** P2-B4: exported invite links. */
    Invites("邀请链接")
}

internal enum class SettingsSubSection(val key: String, val title: String) {
    Notifications("notifications", "通知与声音"),
    Privacy("privacy", "隐私与安全"),
    DataStorage("data", "数据与存储"),
    Sessions("sessions", "设备与登录会话"),
    Proxy("proxy", "代理设置"),
    Folders("folders", "对话文件夹"),
    EditProfile("edit_profile", "编辑个人资料"),
    Language("language", "语言");

    companion object {
        fun fromKey(key: String): SettingsSubSection? = entries.firstOrNull { it.key == key }
    }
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

    fun openChat(selection: ChatSelection, initialAnchorId: Int = 0, autoOpenSearch: Boolean = false) {
        val next = ExpressiveDestination.Chat(selection.copy(initialAnchorId = initialAnchorId), initialAnchorId, autoOpenSearch)
        val top = current
        if (top is ExpressiveDestination.Chat && top.selection.dialogId == selection.dialogId && top.selection.account == selection.account) {
            visitAgain(backStack.lastIndex, next)
        } else push(next)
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

    /** Only the owner of the visible sheet can complete or cancel it. */
    fun finishShare(token: Long, target: ChatSelection? = null): Boolean {
        if ((current as? ExpressiveDestination.ShareSheet)?.pending?.token != token) return false
        pop()
        if (target != null) popToChatOrOpen(target)
        return true
    }

    fun popToChatOrOpen(selection: ChatSelection, initialAnchorId: Int = 0, autoOpenSearch: Boolean = false) {
        val chatIndex = backStack.indexOfLast {
            it is ExpressiveDestination.Chat &&
                it.selection.dialogId == selection.dialogId &&
                it.selection.account == selection.account
        }
        if (chatIndex >= 0) {
            while (backStack.lastIndex > chatIndex) {
                backStack.removeAt(backStack.lastIndex)
            }
            visitAgain(chatIndex, ExpressiveDestination.Chat(selection.copy(initialAnchorId = initialAnchorId), initialAnchorId, autoOpenSearch))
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
        if (beside) homeTab = tab else resetToHome(tab)
    }

    /** The search of the rail, from any page. */
    fun searchChats(list: DialogListView, beside: Boolean) {
        if (beside) homeTab = HomeTab.Chats else resetToHome(HomeTab.Chats)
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
