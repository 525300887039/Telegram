package org.telegram.debug

import android.app.Activity
import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import org.telegram.ui.expressive.*
import kotlin.math.roundToInt

private fun AccessibilityNodeInfo.screenBounds() = Rect().also { getBoundsInScreen(it) }

/** chat=compact-ops uses the signed-out host. Resize the same composition, without changing system settings. */
internal fun ReadOnlyDialogsCheck.checkCompactOperations(activity: Activity) {
    val prefs = targetContext.getSharedPreferences("expressive_compact_ops_fixture", Context.MODE_PRIVATE)
    val store = ChatDraftStore(prefs)
    val message = CachedMessage(42, "青松", 1_700_000_000, mine = false, replyable = true)
    val rows = Result.success(listOf(message))
    val failure = Result.failure<List<CachedMessage>>(IllegalStateException("fixture"))
    val notice = "缓存读取失败，草稿已保留。"
    val actions = ChatMessageActions()
    val metrics = activity.resources.displayMetrics
    for (direction in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
        val chat = ChatKey(DialogAccount(0, 101, 93), -9260L - direction.ordinal)
        val original = LocalChatDraft("留稿$direction")
        store.write(chat, original)
        var width by mutableStateOf(360)
        var failed by mutableStateOf(false)
        var retries = 0
        var pane = Rect()
        var scale = 0f
        var host = ""
        show(activity) {
            val base = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides if (base.fontScale == 2f) base else Density(base.density, 2f),
                LocalLayoutDirection provides direction,
                LocalReducedMotion provides true
            ) {
                val font = LocalDensity.current.fontScale
                // Production chat pages host ChatBarTools/TakeBar through LocalChatBar in the page bar (ExpressiveRoot).
                val chatBar = remember { ChatBarSlot() }
                Column(Modifier.width(width.dp).fillMaxHeight().imePadding().onGloballyPositioned {
                    val bounds = it.boundsInWindow()
                    val origin = IntArray(2)
                    val decor = activity.window.decorView
                    decor.getLocationOnScreen(origin)
                    val multiWindow = Build.VERSION.SDK_INT >= 24 && activity.isInMultiWindowMode
                    host = "窗口=${decor.width}x${decor.height} 系统多窗口=$multiWindow 系统字号=${base.fontScale}"
                    pane = Rect(bounds.left.roundToInt(), bounds.top.roundToInt(), bounds.right.roundToInt(), bounds.bottom.roundToInt())
                    pane.offset(origin[0], origin[1])
                    scale = font
                }) {
                    CompositionLocalProvider(LocalChatBar provides chatBar) {
                        BarRow(leading = {
                            if (chatBar.back.isNotEmpty()) BarButton(ExpressiveIcons.Back, "返回") { chatBar.back.lastOrNull()?.invoke() }
                        }, title = chatBar.title, tools = chatBar.shownTools)
                        CachedChatBody(chat, if (failed) failure else rows, store, messageActions = actions,
                            onRetry = { retries++; failed = false }, onRefresh = {})
                    }
                }
            }
        }
        for ((index, dp) in listOf(360, 320).withIndex()) {
            val step = "compact-ops $direction ${dp}dp"
            runOnMainSync { width = dp }
            settle()
            val layout = "$step $host Compose限宽=$pane 字号=$scale"
            check(scale == 2f && pane.width() == (dp * metrics.density).roundToInt()) { layout }
            // Message ActionMenu uses BasicAlertDialog in its own window, outside the simulated pane.
            var mainWindowId = -1
            fun visible(name: String, button: Boolean = false, separateWindow: Boolean = false, matches: (AccessibilityNodeInfo) -> Boolean = {
                it.text?.toString() == name || it.contentDescription?.toString() == name
            }): AccessibilityNodeInfo {
                var found: AccessibilityNodeInfo? = null
                var rejected = "no matching label"
                try { await("$step $name") {
                    val label = nodes().firstOrNull { it.isVisibleToUser && matches(it) }
                    // The accessibility bridge can return a cached parent at the previous pane width.
                    val node = if (button) generateSequence(label) { it.parent?.takeIf { parent -> parent.refresh() } }
                        .firstOrNull { it.isClickable } else label
                    val screen = Rect()
                    runOnMainSync { activity.window.decorView.getWindowVisibleDisplayFrame(screen) }
                    val winBounds = Rect()
                    val ownerWindow = if (node != null && separateWindow) {
                        uiAutomation.windows.firstOrNull { w ->
                            w.id == node.windowId && w.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION &&
                                w.root?.packageName?.toString() == targetContext.packageName
                        }?.also { it.getBoundsInScreen(winBounds) }
                    } else null
                    if (node != null) rejected = "bounds=${node.screenBounds()} enabled=${node.isEnabled} visible=${node.isVisibleToUser} screen=$screen window=$winBounds"
                    found = node?.takeIf {
                        val bounds = it.screenBounds()
                        val inPane = if (separateWindow) {
                            ownerWindow != null && it.windowId != mainWindowId && winBounds.contains(bounds)
                        } else pane.contains(bounds)
                        it.isVisibleToUser && it.isEnabled && !bounds.isEmpty && inPane && screen.contains(bounds)
                    }
                    found != null
                } } catch (failure: IllegalStateException) {
                    throw IllegalStateException("$layout $name $rejected", failure)
                }
                return checkNotNull(found)
            }
            fun click(name: String, separateWindow: Boolean = false) {
                check(visible(name, button = true, separateWindow = separateWindow).performAction(AccessibilityNodeInfo.ACTION_CLICK)) { "$step 无法点击$name" }
                settle()
            }
            fun draft(reply: Boolean) {
                val expected = if (reply) original.withReply(message.id) else original
                check(store.read(chat).sameContent(expected)) { "$step 草稿或回复对象已变" }
                visible(original.text)
                check(hasDescription("取消回复") == reply && !has("发送") && !hasDescription("发送")) { "$step 回复栏或发送状态异常" }
            }

            draft(index > 0)
            if (index > 0) {
                click("取消回复")
                draft(false)
                val reply = visible("回复此消息") { node -> node.actionList.any { it.label?.toString() == "回复此消息" } }
                val action = reply.actionList.single { it.label?.toString() == "回复此消息" }
                check(reply.performAction(action.id)) { "$step 无法执行读屏回复" }
                settle()
            } else {
                mainWindowId = visible(message.text).windowId
                click(message.text)
                click("回复", separateWindow = true)
            }
            draft(true)

            val search = visible("搜索", button = true).screenBounds()
            val menu = visible("更多会话操作", button = true).screenBounds()
            check(if (direction == LayoutDirection.Ltr) search.right <= menu.left else menu.right <= search.left) { "$step $search $menu" }
            click("搜索")
            val close = visible("返回", button = true).screenBounds()
            val input = visible("搜索输入框") {
                it.className == "android.widget.EditText" && it.isFocused && it.text?.toString() != original.text &&
                    it.screenBounds().let { field -> close.centerY() in field.top until field.bottom }
            }
            check(input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "松")
            })) { "$step 搜索输入失败" }
            visible("1 / 1")
            click("返回")
            check(!hasDescription("返回") && hasDescription("搜索")) { "$step 搜索未关闭" }
            draft(true)

            runOnMainSync { failed = true }
            visible(notice)
            draft(true)
            click("重试加载")
            check(retries == index + 1 && !has(notice) && !has("重试加载")) { "$step 缓存重试异常 $retries" }
            visible(message.text)
            draft(true)
            sendStatus(0, Bundle().apply { putString("stream", "$layout 回复、单字搜索、缓存重试与草稿检查通过\n") })
        }
        show(activity) {}
        settle()
        prefs.edit().remove(chat.storageKey).apply()
    }
}
