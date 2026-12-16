package org.telegram.debug

import org.telegram.ui.expressive.*

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.os.Bundle
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import kotlinx.coroutines.*
import org.telegram.messenger.UserConfig
import java.io.File

/**
 * Isolated Route A regression check (signed-out device, zero real requests or account mutations):
 * 1. CloudHistoryLoader state machine: fetch, older, exhausted, error/retry, timeout, cancellation, stale identity, disposal, deduplication.
 * 2. ReadOnlyDialogRows folder & archive tabs: switching, unread counts, search filtering.
 * 3. CachedChatBody Route A flows: cloud latest/older/gap pull, explicit mark-as-read, clipboard copy, message edit, forward picker & confirm, delete with for-all option.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
internal fun ReadOnlyDialogsCheck.checkRouteA(activity: Activity) {
    fun progress(text: String) = sendStatus(0, Bundle().apply { putString("stream", "RouteA: $text\n") })
    fun capture(name: String) {
        settle()
        val shot = checkNotNull(uiAutomation.takeScreenshot())
        File(targetContext.filesDir, "route-a-$name.png").outputStream().use { shot.compress(Bitmap.CompressFormat.PNG, 100, it) }
        shot.recycle()
    }

    progress("CloudHistoryLoader state machine")
    runBlocking {
        withContext(Dispatchers.Main) {
            var current = true
            var calls = 0
            var fail = true
            val loader = CloudHistoryLoader({ current }) { offset, _, _ ->
                calls++
                if (fail) error("isolated cloud error")
                CloudFetchPage(if (offset == 0) 30 else 5, reachedEnd = offset > 0)
            }
            check(!loader.load(0, 30))
            check(!loader.loading && loader.error == "isolated cloud error" && !loader.exhausted)
            fail = false
            check(loader.retry())
            check(loader.error == null && loader.lastLoadedCount == 30 && !loader.exhausted && calls == 2)
            check(loader.load(100, 30))
            check(loader.exhausted && loader.lastLoadedCount == 5 && calls == 3)

            // Stale identity must not mutate state
            val waiting = CompletableDeferred<CloudFetchPage>()
            val stale = CloudHistoryLoader({ current }) { _, _, _ -> waiting.await() }
            val job = launch { stale.load(0, 30) }
            yield(); current = false; waiting.complete(CloudFetchPage(10, true)); job.join()
            check(!stale.exhausted && stale.lastLoadedCount == 0 && stale.error == null)

            // Disposal prevents future loads and stale completion
            current = true
            val closed = CloudHistoryLoader({ current }) { _, _, _ -> delay(20); CloudFetchPage(10, true) }
            val closedJob = launch { closed.load(0, 30) }; yield(); closed.close(); closedJob.join()
            check(!closed.exhausted); check(!closed.load(0, 30))

            // Timeout
            val timeout = CloudHistoryLoader({ true }) { _, _, _ -> delay(1000); CloudFetchPage(1, false) }
            check(!timeout.load(0, 30, timeoutMillis = 5))
            check(timeout.error?.contains("超时") == true)

            // Cancellation
            val pending = CloudHistoryLoader({ true }) { _, _, _ -> delay(1000); CloudFetchPage(1, false) }
            val cancelled = launch { pending.load(0, 30) }; yield(); cancelled.cancelAndJoin()
            check(!pending.loading && pending.error == null)

            // Concurrent deduplication
            var parallelCalls = 0
            val once = CloudHistoryLoader({ true }) { _, _, _ -> parallelCalls++; delay(20); CloudFetchPage(3, false) }
            val first = launch { once.load(0, 30) }; yield(); check(!once.load(0, 30)); first.join()
            check(parallelCalls == 1)

            // Signed-out native forward restriction
            check(nativeForwardRestriction(DialogAccount(0, 101, 77), 101) != null)
        }
    }

    progress("Dialog folders and archive UI")
    val folders = listOf(
        DialogFolder(0, "全部", unreadCount = 2),
        DialogFolder(2, "工作", unreadCount = 1),
        DialogFolder(ARCHIVE_FOLDER_ID, "归档", unreadCount = 1, isArchive = true)
    )
    val allRows = listOf(
        DialogRow(1, "林晓", 2, false, preview = "晚上聊一下新界面", time = "10:15", pinned = true),
        DialogRow(2, "产品协作群", 0, false, preview = "评审纪要已发", time = "昨天", kind = PeerKind.Group)
    )
    val workRows = listOf(
        DialogRow(2, "产品协作群", 1, false, preview = "评审纪要已发", time = "昨天", kind = PeerKind.Group)
    )
    val archiveRows = listOf(
        DialogRow(3, "归档通知频道", 1, false, preview = "历史周报归档", time = "3月1日", kind = PeerKind.Channel, muted = true)
    )
    var selectedFolderId by mutableIntStateOf(0)
    runOnMainSync {
        checkNotNull(composeView(activity.window.decorView)).setContent {
            ExpressiveTheme(dark = false, dynamicColor = false) {
                Column(Modifier.fillMaxSize().systemBarsPadding()) {
                    val activeRows = when (selectedFolderId) {
                        2 -> workRows
                        ARCHIVE_FOLDER_ID -> archiveRows
                        else -> allRows
                    }
                    ReadOnlyDialogRows(
                        rows = activeRows,
                        folders = folders,
                        selectedFolderId = selectedFolderId,
                        onSelectFolder = { selectedFolderId = it }
                    )
                }
            }
        }
    }
    await("all folder rows") { has("林晓") && has("工作 · 1 未读") && has("归档 · 1 未读") }
    capture("folders")
    tap("工作 · 1 未读")
    await("work folder active") { selectedFolderId == 2 && has("产品协作群") && !has("林晓") }
    tap("归档 · 1 未读")
    await("archive folder active") { selectedFolderId == ARCHIVE_FOLDER_ID && has("归档通知频道") && !has("产品协作群") }

    progress("Cloud history pull, explicit mark-read, copy/edit/forward/delete UI")
    val key = ChatKey(DialogAccount(0, 101, 77), -77)
    val prefs = targetContext.getSharedPreferences("expressive_route_a_check", Context.MODE_PRIVATE)
    prefs.edit().clear().commit()
    val store = ChatDraftStore(prefs)
    val originalAccount = UserConfig.selectedAccount
    var messages by mutableStateOf(listOf(
        CachedMessage(20, "路线 A 待编辑消息", 1700000200, true, true, sender = "我", olderGap = true),
        CachedMessage(10, "对方发来的消息", 1700000100, false, true, sender = "林晓")
    ))
    var unread by mutableIntStateOf(3)
    var failCloud by mutableStateOf(false)
    val cloudOffsets = mutableListOf<Int>()
    var editedTo: Pair<Int, String>? = null
    var deletedSpec: Pair<Int, Boolean>? = null
    var forwardedTo: Pair<Int, Long>? = null
    val reactedOps = mutableListOf<Pair<Int, String>>()
    val cloudLoader = CloudHistoryLoader({ true }) { offset, _, _ ->
        cloudOffsets.add(offset)
        if (failCloud) { failCloud = false; error("模拟云端网络异常") }
        when (offset) {
            0 -> {
                messages = listOf(CachedMessage(25, "云端拉取的最新消息", 1700000250, false, true, sender = "林晓")) + messages
                CloudFetchPage(1, reachedEnd = false)
            }
            20 -> {
                messages = messages.map { if (it.id == 20) it.copy(olderGap = false) else it } +
                    listOf(CachedMessage(15, "补齐的缺失历史消息", 1700000150, false, true, sender = "林晓"))
                messages = messages.sortedByDescending { it.id }
                CloudFetchPage(1, reachedEnd = false)
            }
            else -> {
                messages = messages + listOf(CachedMessage(1, "最早的一条云端消息", 1700000010, false, true, sender = "林晓"))
                CloudFetchPage(1, reachedEnd = true)
            }
        }
    }
    val actions = ChatMessageActions(
        canEdit = { it.mine && it.id > 0 },
        canDelete = { it.id > 0 },
        canDeleteForAll = { true },
        canForward = { it.id > 0 && !it.service },
        canReact = { it.id > 0 && !it.service },
        toggleReaction = { msg, emoji ->
            reactedOps.add(msg.id to emoji)
            messages = messages.map { row ->
                if (row.id != msg.id) row else {
                    val existing = row.reactions.firstOrNull { it.emoji == emoji }
                    val updated = when {
                        existing == null -> row.reactions + MessageReactionChip(emoji, 1, chosen = true)
                        existing.chosen && existing.count <= 1 -> row.reactions.filterNot { it.emoji == emoji }
                        existing.chosen -> row.reactions.map { if (it.emoji == emoji) it.copy(count = it.count - 1, chosen = false) else it }
                        else -> row.reactions.map { if (it.emoji == emoji) it.copy(count = it.count + 1, chosen = true) else it }
                    }
                    row.copy(reactions = updated)
                }
            }
        },
        copyText = { copyTextToClipboard(targetContext, it.text) },
        editMessage = { msg, text ->
            editedTo = msg.id to text.trim()
            messages = messages.map { if (it.id == msg.id) it.copy(text = text.trim(), edited = true) else it }
        },
        deleteMessage = { msg, forAll ->
            deletedSpec = msg.id to forAll
            messages = messages.filterNot { it.id == msg.id }
        },
        forwardTargets = {
            listOf(
                ForwardTarget(101, "收藏消息", PeerKind.Self),
                ForwardTarget(202, "林晓", PeerKind.User),
                ForwardTarget(-303, "产品协作群", PeerKind.Group)
            )
        },
        forwardMessage = { msg, target ->
            forwardedTo = msg.id to target.dialogId
        }
    )

    try {
        runOnMainSync {
            checkNotNull(composeView(activity.window.decorView)).setContent {
                val scope = rememberCoroutineScope()
                CompositionLocalProvider(LocalChatMediaActive provides true) {
                    ExpressiveTheme(dark = false, dynamicColor = false) {
                        Column(Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
                            CloudHistoryStatus(cloudLoader) { scope.launch { cloudLoader.retry() } }
                            CachedChatBody(
                                target = key,
                                result = Result.success(messages),
                                store = store,
                                loading = cloudLoader.loading,
                                cloudHistory = cloudLoader,
                                onLoadCloudLatest = { scope.launch { cloudLoader.load(0, 30) } },
                                onLoadCloudOlder = { offset -> scope.launch { cloudLoader.load(offset, 30) } },
                                unreadCount = unread,
                                onMarkRead = { unread = 0 },
                                messageActions = actions,
                                onRefresh = {}
                            )
                        }
                    }
                }
            }
        }
        await("cloud chat mounted") { has("拉取云端") && has("标为已读 (3)") && has("部分消息未缓存 · 拉取缺失历史") && has("加载更早云端消息") }
        capture("cloud-chat")

        // Explicit mark as read
        tap("标为已读 (3)")
        await("marked as read") { unread == 0 && !has("标为已读 (3)") && has("已标记为已读") }
        tap("知道了")

        // Cloud error + retry
        failCloud = true
        tap("拉取云端")
        await("cloud error shown") { has("模拟云端网络异常") && has("重试云端拉取") }
        tap("重试云端拉取")
        await("cloud latest fetched") { has("云端拉取的最新消息") && !has("模拟云端网络异常") }

        // Gap fill
        tap("部分消息未缓存 · 拉取缺失历史")
        await("gap filled") { has("补齐的缺失历史消息") && !has("部分消息未缓存 · 拉取缺失历史") }

        // Older cloud fetch -> exhausted
        // Drag the reversed list toward older messages (needed on short / landscape screens such as MuMu).
        fun swipeTowardOlder() {
            val listBounds = android.graphics.Rect().also { nodes().first { n -> n.isScrollable }.getBoundsInScreen(it) }
            val down = android.os.SystemClock.uptimeMillis()
            for (step in 0..10) {
                val y = listBounds.top + 80f + (listBounds.height() - 160f) * step / 10f
                val action = if (step == 0) android.view.MotionEvent.ACTION_DOWN else android.view.MotionEvent.ACTION_MOVE
                val ev = android.view.MotionEvent.obtain(down, android.os.SystemClock.uptimeMillis(), action, listBounds.exactCenterX(), y, 0)
                sendPointerSync(ev); ev.recycle(); android.os.SystemClock.sleep(15)
            }
            val up = android.view.MotionEvent.obtain(down, android.os.SystemClock.uptimeMillis(), android.view.MotionEvent.ACTION_UP, listBounds.exactCenterX(), listBounds.bottom - 80f, 0)
            sendPointerSync(up); up.recycle(); settle()
        }
        repeat(4) { if (!has("加载更早云端消息")) swipeTowardOlder() }
        tap("加载更早云端消息")
        await("older cloud loader exhausted") { cloudLoader.exhausted }
        repeat(3) { if (!has("已加载全部云端历史")) swipeTowardOlder() }
        await("older cloud exhausted") { has("已加载全部云端历史") && cloudLoader.exhausted }
        check(cloudOffsets.containsAll(listOf(0, 20, 10)))

        // Drag the reversed list back toward newer messages (undoes swipeTowardOlder).
        fun swipeTowardNewer() {
            val listBounds = android.graphics.Rect().also { nodes().first { n -> n.isScrollable }.getBoundsInScreen(it) }
            val down = android.os.SystemClock.uptimeMillis()
            for (step in 0..10) {
                val y = listBounds.bottom - 80f - (listBounds.height() - 160f) * step / 10f
                val action = if (step == 0) android.view.MotionEvent.ACTION_DOWN else android.view.MotionEvent.ACTION_MOVE
                val ev = android.view.MotionEvent.obtain(down, android.os.SystemClock.uptimeMillis(), action, listBounds.exactCenterX(), y, 0)
                sendPointerSync(ev); ev.recycle(); android.os.SystemClock.sleep(15)
            }
            val up = android.view.MotionEvent.obtain(down, android.os.SystemClock.uptimeMillis(), android.view.MotionEvent.ACTION_UP, listBounds.exactCenterX(), listBounds.top + 80f, 0)
            sendPointerSync(up); up.recycle(); settle()
        }

        fun menuButtonFor(messageText: String): android.view.accessibility.AccessibilityNodeInfo? =
            nodes().filter { it.text?.toString() == "操作" }.firstOrNull { btn ->
                val parentText = generateSequence(btn.parent) { it.parent }.take(3).flatMap { p ->
                    (0 until p.childCount).mapNotNull { i -> p.getChild(i)?.text?.toString() }
                }.toList()
                parentText.any { it.contains(messageText) }
            }

        // Helper to locate and open the "操作" menu on the bubble containing [messageText]. The steps above
        // scroll toward older history; on short or landscape screens (e.g. a 1600px-tall tablet) the target
        // bubble then sits under the composer, so scroll it back instead of tapping another bubble's menu.
        fun openMenuFor(messageText: String) {
            var targetOp = menuButtonFor(messageText)
            repeat(6) {
                if (targetOp == null) {
                    swipeTowardNewer()
                    targetOp = menuButtonFor(messageText)
                }
            }
            var node = checkNotNull(targetOp) { "No 操作 button found for \"$messageText\"" }
            while (!node.isClickable) node = checkNotNull(node.parent)
            check(node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK))
            settle()
        }

        // Open message action sheet on message #20 ("路线 A 待编辑消息")
        openMenuFor("路线 A 待编辑消息")
        await("action menu opened") { has("消息操作") && has("复制文字") && has("编辑消息") && has("转发消息") && has("删除消息") }
        capture("actions")

        // Copy text
        tap("复制文字")
        await("copied feedback") { has("已复制到剪贴板") }
        runOnMainSync {
            val clip = (targetContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip
            check(clip?.getItemAt(0)?.text?.toString() == "路线 A 待编辑消息") { "Clipboard mismatch: ${clip?.getItemAt(0)?.text}" }
        }
        tap("知道了")

        // Re-open menu on #20 -> Edit
        openMenuFor("路线 A 待编辑消息")
        await("action menu for edit") { has("编辑消息") }
        tap("编辑消息")
        await("edit dialog open") { has("确认保存编辑") }
        val editField = nodes().last { it.className == "android.widget.EditText" }
        check(editField.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "路线 A 已编辑内容")
        }))
        settle()
        if (nodes().last { it.className == "android.widget.EditText" }.text?.toString() != "路线 A 已编辑内容") {
            editField.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
            settle()
            nodes().last { it.className == "android.widget.EditText" }.performAction(
                android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT,
                Bundle().apply { putCharSequence(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "路线 A 已编辑内容") }
            )
            settle()
        }
        capture("edit")
        tap("确认保存编辑")
        await("edit applied") { editedTo == (20 to "路线 A 已编辑内容") && has("路线 A 已编辑内容") && has("消息已更新") }
        tap("知道了")

        // Re-open menu on #20 -> Forward
        openMenuFor("路线 A 已编辑内容")
        await("action menu for forward") { has("转发消息") }
        tap("转发消息")
        // P2-B5: advanced forward dialog — tick targets, then send with one button.
        await("forward picker open") { has("转发消息") && has("收藏消息") && has("产品协作群") }
        capture("forward")
        tap("收藏消息")
        await("forward target ticked") { has("转发（1）") }
        tap("转发（1）")
        await("forward executed") { forwardedTo == (20 to 101L) && has("已转发到 收藏消息") }
        tap("知道了")

        // Quick Reaction: add via action menu, verify chip rendered on bubble, then toggle off by tapping bubble chip
        openMenuFor("路线 A 已编辑内容")
        await("quick reaction bar visible") { has("👍") && has("❤️") }
        tap("🔥")
        await("reaction chip added") { reactedOps.lastOrNull() == (20 to "🔥") && has("🔥 1") && has("已添加 🔥 反应") }
        capture("reactions")
        tap("知道了")
        tap("🔥 1")
        await("reaction chip toggled off") { reactedOps.size == 2 && !has("🔥 1") && has("已取消 🔥 反应") }
        tap("知道了")

        // In-chat search: open search bar, match multiple messages, navigate older match, then close
        tap("搜索")
        await("in-chat search open") { has("收起搜索") }
        val searchBox = nodes().first { it.className == "android.widget.EditText" }
        check(searchBox.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "消息")
        }))
        settle()
        if (!has("命中 1 / 4")) {
            searchBox.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
            settle()
            nodes().first { it.className == "android.widget.EditText" }.performAction(
                android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT,
                Bundle().apply { putCharSequence(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "消息") }
            )
            settle()
        }
        await("in-chat search matches") { has("命中 1 / 4") && has("更早一条") }
        tap("更早一条")
        await("in-chat search navigated") { has("命中 2 / 4") }
        capture("search")
        tap("收起搜索")
        await("in-chat search closed") { has("搜索") && !has("更早一条") }

        // Re-open menu on #20 -> Delete
        openMenuFor("路线 A 已编辑内容")
        settle()
        await("action menu for delete") { has("删除消息") }
        tap("删除消息")
        await("delete confirm open") { has("删除消息？") && has("同时为对方删除") && has("确认删除") }
        capture("delete")
        tap("确认删除")
        await("message deleted") { deletedSpec == (20 to true) && !has("路线 A 已编辑内容") && has("已删除消息") }

        check(UserConfig.selectedAccount == originalAccount)
        progress("PASS: cloud history loader/UI, folder/archive tabs, mark-as-read, copy/edit/forward/delete isolated checks")
    } finally {
        runOnMainSync { checkNotNull(composeView(activity.window.decorView)).setContent { Text("检查完成") } }
        cloudLoader.close()
        store.flush()
        prefs.edit().clear().commit()
    }
}
