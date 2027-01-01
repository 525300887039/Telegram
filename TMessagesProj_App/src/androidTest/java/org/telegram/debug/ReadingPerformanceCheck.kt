package org.telegram.debug

import android.annotation.TargetApi
import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Choreographer
import android.view.FrameMetrics
import android.view.Window
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import kotlinx.coroutines.*
import org.telegram.SQLite.SQLiteDatabase
import org.telegram.messenger.UserConfig
import org.telegram.tgnet.TLRPC
import org.telegram.ui.expressive.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.math.roundToInt

// A display callback can be coalesced before a buffer is presented. Count actual frames independently.
private const val STEPS = 84
private const val MIN_FRAMES = 120
private const val STEP_DP = 12
private const val JANK_NS = 16_666_667L
private const val OFFSET_PX = 17

private fun ms(ns: Long) = String.format(Locale.US, "%.3f", ns / 1_000_000.0)
private fun now() = SystemClock.elapsedRealtimeNanos()
private fun ReadOnlyDialogsCheck.reportReading(line: String) =
    sendStatus(0, Bundle().apply { putString("stream", "reading-perf $line\n") })

private fun resourcesUsed(): String {
    val pss = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }.totalPss
    val heap = Runtime.getRuntime().run { totalMemory() - freeMemory() }
    val fds = checkNotNull(File("/proc/self/fd").list()).size
    check(pss > 0 && fds > 0) { "无法读取进程资源占用" }
    return "pssKiB=$pss javaKiB=${heap / 1024} nativeKiB=${Debug.getNativeHeapAllocatedSize() / 1024} fds=$fds"
}

private enum class Change { Mount, Refresh, Insert }
private fun title(id: Int, edited: Boolean) = if (edited) "已更新 · 第 $id 条" else "阅读记录 · 第 $id 条"

// Each replacement repository returns the complete, already prepared window synchronously. This exercises
// the profile's actual loading effect and row composables, without including RPCs or a pagination button.
private class ReadingPage(val messages: List<CachedMessage> = emptyList(), media: List<SharedMediaItem>? = null) {
    var applied = false // UI thread only
    val repository = media?.let { items ->
        SharedMediaRepository(
            loadCounts = { mapOf(SharedMediaTab.Files to items.size) },
            loadPage = { tab, offset, _ ->
                check(offset == 0)
                // Pictures are asked for as long as the counts are not known.
                if (tab == SharedMediaTab.Files) { applied = true; SharedMediaPage(items) } else SharedMediaPage()
            }
        )
    }
}

private fun previewBytes(color: Int): ByteArray {
    val bitmap = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888)
    return try {
        bitmap.eraseColor(color)
        val bytes = ByteArrayOutputStream()
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes))
        bytes.toByteArray()
    } finally { bitmap.recycle() }
}

private fun mediaPage(size: Int, editedId: Int): ReadingPage {
    val pictures = listOf(previewBytes(0xff516383.toInt()), previewBytes(0xff606e47.toInt()))
    return ReadingPage(media = List(size) { index ->
        val id = size - index
        val text = title(id, id == editedId)
        val photo = CachedMedia(MediaKind.Photo, text, preview = pictures[id % 2].copyOf())
        // No remote source, file, or download location. The row decodes the inline preview.
        val message = CachedMessage(id, text, 1_700_000_000 + id, false, true, media = photo)
        SharedMediaItem(id, SharedMediaTab.Files, text, "相册 · 48 × 48", message.date, cachedMessage = message)
    })
}

private suspend fun SQLiteDatabase.writeRows(key: ChatKey, count: Int, change: Change) {
    if (change == Change.Mount) {
        executeFast("CREATE TABLE messages_v2(mid INTEGER PRIMARY KEY, uid INTEGER, date INTEGER, out INTEGER, " +
            "ttl INTEGER DEFAULT 0, data BLOB, send_state INTEGER DEFAULT 0)").stepThis().dispose()
        executeFast("CREATE INDEX reading_date ON messages_v2(uid, date, mid)").stepThis().dispose()
        executeFast("CREATE TABLE messages_holes(uid INTEGER, start INTEGER, end INTEGER)").stepThis().dispose()
        executeFast("CREATE TABLE dialogs(did INTEGER PRIMARY KEY, outbox_max INTEGER)").stepThis().dispose()
    }
    val range = when (change) {
        Change.Mount -> 1..count
        Change.Refresh -> (count / 2)..(count / 2)
        Change.Insert -> (count + 1)..(count + 1)
    }
    val insert = executeFast("REPLACE INTO messages_v2(mid, uid, date, out, data) VALUES(?, ?, ?, ?, ?)")
    try {
        for (mid in range) {
            if (mid % 100 == 0) currentCoroutineContext().ensureActive()
            val row = TLRPC.TL_message().apply {
                id = mid
                date = 1_700_000_000 + mid
                message = title(mid, change == Change.Refresh)
                out = mid % 2 == 0
                flags = 256
                peer_id = TLRPC.TL_peerChat().apply { chat_id = -key.dialogId }
                from_id = TLRPC.TL_peerUser().apply { user_id = if (mid % 2 == 0) key.account.userId else 202L }
            }
            insert.requery()
            insert.bindInteger(1, mid)
            insert.bindLong(2, key.dialogId)
            insert.bindInteger(3, row.date)
            insert.bindInteger(4, if (row.out) 1 else 0)
            insert.bindTlObject(5, row)
            insert.step()
        }
    } finally { insert.dispose() }
}

private suspend fun CachedHistory.readPage(size: Int, change: Change): ReadingPage {
    if (change == Change.Mount) {
        open()
        repeat(size / 100 - 1) {
            currentCoroutineContext().ensureActive()
            failure?.let { throw it }
            check(hasOlder)
            older()
        }
    } else refresh()
    failure?.let { throw it }
    check(!hasOlder && !hasNewer && messages.size == size && messages.indices.all { messages[it].id == size - it })
    return ReadingPage(messages)
}

private data class Point(val key: Any, val px: Int, val index: Int) {
    override fun toString() = "$key@${px}px[$index]"
}

/** What is read: the column of a chat, or the grid of a profile, where a file has a line for itself. */
private sealed class ReadRows(state: ScrollableState) : ScrollableState by state {
    abstract val count: Int
    abstract fun point(): Point
    abstract suspend fun scrollToItem(index: Int, offset: Int = 0)
}

private class ChatRows(val list: LazyListState) : ReadRows(list) {
    override val count get() = list.layoutInfo.totalItemsCount
    override fun point(): Point {
        val layout = list.layoutInfo
        val item = layout.visibleItemsInfo.first { it.index == list.firstVisibleItemIndex }
        check(item.size > 0 && item.offset < layout.viewportEndOffset && item.offset + item.size > layout.viewportStartOffset)
        return Point(item.key, list.firstVisibleItemScrollOffset, item.index)
    }
    override suspend fun scrollToItem(index: Int, offset: Int) = list.scrollToItem(index, offset)
}

private class SharedRows(val grid: LazyGridState) : ReadRows(grid) {
    override val count get() = grid.layoutInfo.totalItemsCount
    override fun point(): Point {
        val layout = grid.layoutInfo
        val item = layout.visibleItemsInfo.first { it.index == grid.firstVisibleItemIndex }
        check(item.size.height > 0 && item.offset.y < layout.viewportEndOffset && item.offset.y + item.size.height > layout.viewportStartOffset)
        return Point(item.key, grid.firstVisibleItemScrollOffset, item.index)
    }
    override suspend fun scrollToItem(index: Int, offset: Int) = grid.scrollToItem(index, offset)
}

// All callers are on Main.immediate so that scrollBy runs inside this Choreographer callback.
private suspend fun nextTick(): Long = suspendCancellableCoroutine { continuation ->
    val clock = Choreographer.getInstance()
    val callback = Choreographer.FrameCallback { continuation.resume(it) }
    continuation.invokeOnCancellation { clock.removeFrameCallback(callback) }
    clock.postFrameCallback(callback)
}

private data class Motion(val turn: Point, val summary: String, val complete: Boolean)

@TargetApi(24)
private suspend fun ReadRows.measureMotion(window: Window, stepPx: Int): Motion {
    val expected = STEPS * 2
    val received = CountDownLatch(expected)
    val frames = ArrayList<Pair<Long, Long>>(expected)
    var dropped = 0
    val listener = Window.OnFrameMetricsAvailableListener { _, metrics, lost ->
        // The framework reuses FrameMetrics. Copy the values here, never retain the callback argument.
        val vsync = if (Build.VERSION.SDK_INT >= 26) metrics.getMetric(FrameMetrics.VSYNC_TIMESTAMP) else 0L
        frames.add(vsync to metrics.getMetric(FrameMetrics.TOTAL_DURATION))
        dropped += lost
        received.countDown()
    }
    val worker = HandlerThread("ReadingFrameMetrics").apply { start() }
    var attached = false
    var start = 0L
    var end = 0L
    lateinit var turn: Point
    try {
        val handler = Handler(worker.looper)
        withContext(Dispatchers.Main.immediate) {
            scroll {
                repeat(expected) { i ->
                    val tick = nextTick()
                    if (i == 0) {
                        start = tick
                        window.addOnFrameMetricsAvailableListener(listener, handler)
                        attached = true
                    }
                    if (i == STEPS) turn = point()
                    val delta = if (i < STEPS) stepPx else -stepPx
                    check(scrollBy(delta.toFloat()) == delta.toFloat()) { "列表提前到达边界，步数=$i" }
                }
                end = nextTick()
            }
        }
        // Allow the render thread to deliver the tail. Never synthesize a duration from a vsync interval.
        received.await(3, TimeUnit.SECONDS)
    } finally {
        try {
            if (attached) withContext(NonCancellable + Dispatchers.Main) {
                window.removeOnFrameMetricsAvailableListener(listener)
            }
        } finally {
            worker.quitSafely()
            worker.join(3_000)
            check(!worker.isAlive) { "帧采集线程没有退出" }
        }
    }
    // Only API 26+ exposes timestamps. For 24–25 the listener lifetime delimits the sample.
    val motion = if (Build.VERSION.SDK_INT >= 26) frames.filter { it.first in start until end } else frames
    val durations = motion.map { it.second }.filter { it > 0L }.sorted()
    val invalid = motion.size - durations.size
    val unique = if (Build.VERSION.SDK_INT >= 26) motion.distinctBy { it.first }.size else null
    val complete = (unique ?: motion.size) >= MIN_FRAMES && dropped == 0 && invalid == 0
    val stats = "steps=$expected minFrames=$MIN_FRAMES stepPx=$stepPx samples=${durations.size} callbacks=${frames.size} " +
        "inWindow=${motion.size} uniqueVsync=${unique ?: "unavailable"} dropped=$dropped invalid=$invalid complete=$complete scrollMs=${ms(end - start)}"
    if (durations.isEmpty()) return Motion(turn, "$stats percentiles=unavailable jankPct=unavailable", false)
    fun p(percent: Int) = durations[(durations.size * percent + 99) / 100 - 1]
    val jank = durations.count { it > JANK_NS }
    val ratio = String.format(Locale.US, "%.2f", 100.0 * jank / durations.size)
    val within = p(90) <= 16_600_000L && p(95) <= 22_000_000L && jank * 100 < durations.size * 5
    val budget = if (complete) within.toString() else "incomplete"
    return Motion(turn, "$stats p50Ms=${ms(p(50))} p90Ms=${ms(p(90))} p95Ms=${ms(p(95))} " +
        "jank=$jank jankPct=$ratio jankAboveNs=$JANK_NS withinBudget=$budget", complete)
}

@TargetApi(24)
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
private suspend fun ReadOnlyDialogsCheck.readWindow(activity: Activity, view: ComposeView, count: Int, media: Boolean): Boolean {
    val label = "page=${if (media) "media" else "chat"} count=$count"
    fun record(line: String) = reportReading("$label $line ${resourcesUsed()}")
    fun keyOf(id: Int): Any = if (media) "${SharedMediaTab.Files}:$id" else id
    fun verifyVisible(id: Int, edited: Boolean) {
        val expected = title(id, edited)
        await("$label 显示 $expected") {
            nodes().any { it.isVisibleToUser && (it.text?.contains(expected) == true || it.contentDescription?.contains(expected) == true) }
        }
    }

    record("phase=baseline")
    val target = ChatKey(DialogAccount(0, 101), -77L)
    val profile = ProfileSnapshot(ChatSelection(target.account, target.dialogId, "阅读样本", PeerKind.Group))
    val actions = ProfileActions()
    val visit = ProfileVisit()
    val chat = LazyListState()
    val position = if (media) SharedRows(visit.position) else ChatRows(chat)
    val stepPx = (STEP_DP * activity.resources.displayMetrics.density).roundToInt()
    var current by mutableStateOf(ReadingPage())
    var complete = false
    var extraItems = 0
    var headers = 0
    val prefsName = "expressive_reading_fixture_${System.nanoTime()}"
    val store = if (media) null else ChatDraftStore(targetContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE))
    val db = if (media) null else SQLiteDatabase(":memory:")
    try {
        // Only the instrumentation thread owns the synthetic database. The UI observes immutable page
        // snapshots, never the in-progress CachedHistory mutations, so preparation and rendering do not overlap.
        val history = db?.let { database -> CachedHistory(read = { readCachedMessages(database, target, it) }) }
        for (change in Change.entries) {
            val mount = change == Change.Mount
            val size = if (change == Change.Insert) count + 1 else count
            val before = if (mount) null else withContext(Dispatchers.Main) { position.point() }
            val start = now()
            db?.writeRows(target, count, change)
            val prepared = now()
            val page = history?.readPage(size, change) ?: mediaPage(size, if (mount) 0 else count / 2)
            val ready = now()
            var layoutObserved = 0L
            val after = withContext(Dispatchers.Main.immediate) {
                current = page
                if (mount) view.setContent {
                    MaterialExpressiveTheme {
                        Column(Modifier.fillMaxSize().systemBarsPadding()) {
                            val shown = current
                            if (media) {
                                ExpressiveProfileScreen(profile, actions, checkNotNull(shown.repository), visit = visit)
                            } else {
                                CachedChatBody(target, Result.success(shown.messages), checkNotNull(store),
                                    position = chat, onRefresh = {})
                                SideEffect { shown.applied = true }
                            }
                        }
                    }
                }
                withTimeout(15_000) {
                    do { nextTick() } while (!page.applied || position.count < size + extraItems)
                    layoutObserved = now()
                    if (mount) {
                        extraItems = position.count - size
                        // The profile ends with its media rows. Chat's extra rows are after its messages.
                        if (media) {
                            headers = extraItems
                            position.scrollToItem(headers)
                        }
                    }
                    // Include two display callbacks for the initial chat placement and the profile loading effect.
                    nextTick()
                    nextTick()
                }
                check(position.count == size + extraItems && !position.isScrollInProgress)
                position.point()
            }
            val end = now()
            record("phase=$change rows=$size seedSqlMs=${ms(prepared - start)} dataMs=${ms(ready - prepared)} " +
                "layoutObservedMs=${ms(layoutObserved - ready)} uiSettledMs=${ms(end - ready)} loadAndUiMs=${ms(end - prepared)} before=$before after=$after")
            if (mount) {
                check(after == Point(keyOf(count), 0, headers)) { "$label 初始位置异常 $after" }
                verifyVisible(count, false)
                val center = withContext(Dispatchers.Main.immediate) {
                    position.scrollToItem(headers + count / 2, OFFSET_PX)
                    nextTick()
                    nextTick()
                    position.point()
                }
                check(center == Point(keyOf(count / 2), OFFSET_PX, headers + count / 2)) { "$label 定位失败 $center" }
                verifyVisible(count / 2, false)
                record("phase=beforeScroll anchor=$center")
                val (turn, stats, sampled) = position.measureMotion(activity.window, stepPx)
                complete = sampled
                val stop = withContext(Dispatchers.Main) { position.point() }
                record("phase=scroll before=$center turn=$turn after=$stop $stats")
                check(turn.index > center.index && turn.key != center.key && stop == center) { "$label 往返滚动位置异常" }
            } else {
                val expected = checkNotNull(before)
                val shift = if (change == Change.Insert) 1 else 0
                check(after == expected.copy(index = expected.index + shift)) { "$label $change 阅读位置变化 $before -> $after" }
                verifyVisible(count / 2, true)
            }
        }
        withContext(Dispatchers.Main.immediate) {
            position.scrollToItem(headers)
            nextTick()
            check(position.point().key == keyOf(count + 1)) { "$label 未显示新消息" }
        }
        verifyVisible(count + 1, false)
    } finally {
        try {
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                if (view.isAttachedToWindow) {
                    view.setContent { Text("阅读测量已结束") }
                    withTimeout(5_000) { nextTick(); nextTick() }
                }
            }
        } finally {
            db?.close()
            if (store != null) {
                val flushed = store.flush()
                check(targetContext.deleteSharedPreferences(prefsName) && flushed) { "测试偏好清理失败" }
            }
        }
    }
    record("phase=unmounted")
    return complete
}

/** Measures full refresh vs incremental single-message patch latency and SQLite row reads on a 500-message window. */
private suspend fun ReadOnlyDialogsCheck.measureIncrementalPatch(count: Int = 500) {
    val target = ChatKey(DialogAccount(0, 101), -77L)
    val db = SQLiteDatabase(":memory:")
    try {
        db.writeRows(target, count, Change.Mount)
        var fullRowsRead = 0
        var patchRowsRead = 0
        val history = CachedHistory(
            read = { query ->
                readCachedMessages(db, target, query).also { fullRowsRead += it.size }
            },
            readByIds = { ids ->
                readCachedMessagesByIds(db, target, ids).also { patchRowsRead += it.size }
            }
        )
        history.open()
        repeat(count / 100 - 1) {
            currentCoroutineContext().ensureActive()
            history.older()
        }
        check(history.messages.size == count)

        val targetId = count / 2
        db.writeRows(target, count, Change.Refresh)

        fullRowsRead = 0
        val refreshStart = now()
        history.refresh()
        val refreshNs = now() - refreshStart
        val baselineRows = fullRowsRead

        val beforePatch = history.messages
        fullRowsRead = 0
        patchRowsRead = 0
        val replaceStart = now()
        history.patchReplacedMessages(setOf(targetId))
        val replaceNs = now() - replaceStart
        val untouchedPreserved = history.messages.indices.all { i ->
            beforePatch[i].id == targetId || history.messages[i] === beforePatch[i]
        }
        check(fullRowsRead == 0 && patchRowsRead == 1 && untouchedPreserved) {
            "增量单条替换异常 fullRows=$fullRowsRead patchRows=$patchRowsRead preserved=$untouchedPreserved"
        }

        val beforeViews = history.messages
        val viewStart = now()
        history.patchMessageViews(mapOf(targetId to 42), emptyMap(), emptyMap())
        val viewNs = now() - viewStart
        check(fullRowsRead == 0 && patchRowsRead == 1 &&
            history.messages.indices.all { i -> beforeViews[i].id == targetId || history.messages[i] === beforeViews[i] })

        reportReading(
            "phase=incrementalPatch count=$count baselineRefreshMs=${ms(refreshNs)} baselineRows=$baselineRows " +
                "patchReplaceMs=${ms(replaceNs)} patchReplaceRows=$patchRowsRead patchViewsMs=${ms(viewNs)} patchViewsRows=0"
        )
    } finally {
        db.close()
    }
}

/** Invoked via chat=reading-perf on the signed-out instrumentation host. No account storage or network loaders. */
internal fun ReadOnlyDialogsCheck.checkReadingPerformance(activity: Activity) {
    check(Build.VERSION.SDK_INT >= 24) { "阅读帧测量需要 API 24 及以上" }
    val selected = UserConfig.selectedAccount
    runBlocking {
        val view = withContext(Dispatchers.Main) { checkNotNull(composeView(activity.window.decorView)) }
        val device = withContext(Dispatchers.Main) {
            check(view.isHardwareAccelerated && view.isShown) { "需要可见且支持硬件加速的窗口才能采集 FrameMetrics" }
            val config = activity.resources.configuration
            "model=${Build.MODEL} api=${Build.VERSION.SDK_INT} hz=${view.display?.refreshRate} " +
                "px=${view.width}x${view.height} dpi=${config.densityDpi} font=${config.fontScale} dir=${config.layoutDirection}"
        }
        reportReading("$device chat=memorySQLite+CachedHistory media=inlinePNG48+SharedMediaRepository " +
            "dataMs=historyReadOrMediaBuild jankAboveNs=$JANK_NS " +
            "anchor=key@scrollOffsetPx[index] ui=applied+layout+2vsync frame=TOTAL_DURATION rank=nearest")
        measureIncrementalPatch(500)
        val incomplete = mutableListOf<String>()
        for (media in listOf(false, true)) for (count in listOf(100, 1_000, 5_000)) {
            withContext(Dispatchers.Main) {
                check(!activity.isFinishing && !activity.isDestroyed && view.isShown)
                check(UserConfig.selectedAccount == selected && (0 until UserConfig.MAX_ACCOUNT_COUNT).none {
                    UserConfig.getInstance(it).isClientActivated
                }) { "仅可在所有账号均已退出的测试设备上测量" }
            }
            if (!withTimeout(90_000) { readWindow(activity, view, count, media) }) {
                incomplete.add("${if (media) "media" else "chat"}/$count")
            }
        }
        check(incomplete.isEmpty()) { "滚动帧采集不完整，见各组样本和丢帧数 $incomplete" }
    }
}
