package org.telegram.ui.expressive

import androidx.compose.runtime.*

internal enum class HomeTab(val label: String) {
    Chats("消息"),
    Contacts("联系人"),
    Settings("设置")
}

internal enum class ManageSection(val label: String) {
    Members("成员"),
    Requests("加入申请"),
    Topics("话题")
}

internal sealed interface ExpressiveDestination {
    data object Home : ExpressiveDestination
    data class Chat(
        val selection: ChatSelection,
        val initialAnchorId: Int = 0,
        val autoOpenSearch: Boolean = false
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
        val postPreview: String = ""
    ) : ExpressiveDestination
}

/** Strongly-typed navigation back stack for Expressive screens and future dual-pane layouts. */
internal class ExpressiveNavState(initialTab: HomeTab = HomeTab.Chats) {
    var homeTab by mutableStateOf(initialTab)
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
        val top = current
        if (top is ExpressiveDestination.Chat && top.selection.dialogId == selection.dialogId && top.selection.account == selection.account) {
            backStack[backStack.lastIndex] = ExpressiveDestination.Chat(
                selection.copy(initialAnchorId = initialAnchorId),
                initialAnchorId = initialAnchorId,
                autoOpenSearch = autoOpenSearch
            )
            return
        }
        push(
            ExpressiveDestination.Chat(
                selection.copy(initialAnchorId = initialAnchorId),
                initialAnchorId = initialAnchorId,
                autoOpenSearch = autoOpenSearch
            )
        )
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
            backStack[chatIndex] = ExpressiveDestination.Chat(
                selection.copy(initialAnchorId = initialAnchorId),
                initialAnchorId = initialAnchorId,
                autoOpenSearch = autoOpenSearch
            )
        } else {
            openChat(selection, initialAnchorId, autoOpenSearch)
        }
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
