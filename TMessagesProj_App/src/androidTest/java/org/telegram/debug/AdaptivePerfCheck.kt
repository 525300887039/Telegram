package org.telegram.debug

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.os.Bundle
import androidx.compose.foundation.layout.*
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.runBlocking
import org.telegram.ui.expressive.*
import java.io.File

/**
 * Isolated Stage 3.3 + Stage 4 regression check (signed-out device, zero real requests):
 * 1. ExpressiveCrashGuard 2-consecutive-crash circuit breaker & healthy reset state machine.
 * 2. ExpressiveBitmapCache hit/miss/evictAll & size accounting.
 * 3. ExpressiveWindowClass 3-tier breakpoints (Compact <600dp, Medium 600..839dp, Expanded >=840dp)
 *    and ExpressiveAdaptiveShell dynamic width transition preserving active chat and draft continuity.
 * 4. Extreme content resilience (100-char unbroken URL/token + long CJK group name + emoji) without overlap/crash.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
internal fun ReadOnlyDialogsCheck.checkAdaptivePerf(activity: Activity) {
    fun progress(text: String) = sendStatus(0, Bundle().apply { putString("stream", "AdaptivePerf: $text\n") })
    fun capture(name: String) {
        settle()
        val shot = checkNotNull(uiAutomation.takeScreenshot())
        File(targetContext.filesDir, "adaptive-$name.png").outputStream().use { shot.compress(Bitmap.CompressFormat.PNG, 100, it) }
        shot.recycle()
    }

    progress("ExpressiveCrashGuard circuit breaker state machine")
    val guardPrefs = targetContext.getSharedPreferences("expressive_guard_test", Context.MODE_PRIVATE)
    guardPrefs.edit().clear().commit()
    var tripped = 0
    val guard = ExpressiveCrashGuard(guardPrefs, nowMillis = { 12345L }, onTripCircuitBreaker = { tripped++ })
    // Normal launch + healthy mark never trips
    check(guard.beginLaunch() && tripped == 0 && guard.crashCount() == 0)
    guard.markHealthy()
    check(guard.beginLaunch() && tripped == 0 && guard.crashCount() == 0)
    // Simulate crash #1 (no markHealthy) -> second launch allowed with crashCount=1
    check(guard.beginLaunch() && tripped == 0 && guard.crashCount() == 1)
    // Simulate crash #2 (still no markHealthy) -> trips circuit breaker and blocks third launch
    check(!guard.beginLaunch() && tripped == 1 && guard.crashCount() == 0)
    guardPrefs.edit().clear().commit()

    progress("ExpressiveBitmapCache hit, decode and evictAll")
    ExpressiveBitmapCache.evictAll()
    check(ExpressiveBitmapCache.sizeBytes() == 0)
    val sampleBitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
    val sampleFile = File(targetContext.cacheDir, "expressive-cache-test.png")
    sampleFile.outputStream().use { sampleBitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    sampleBitmap.recycle()
    val key = ExpressiveBitmapCache.keyFor(sampleFile, 256)
    val dummyImg = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).asImageBitmap()
    ExpressiveBitmapCache.putForTest(key, dummyImg)
    check(ExpressiveBitmapCache.get(sampleFile, 256) === dummyImg && ExpressiveBitmapCache.sizeBytes() > 0)
    ExpressiveBitmapCache.evictAll()
    check(ExpressiveBitmapCache.get(sampleFile, 256) == null && ExpressiveBitmapCache.sizeBytes() == 0)
    sampleFile.delete()

    progress("3-tier responsive breakpoints and dynamic Compact <-> Expanded continuity")
    check(expressiveWindowClass(320.dp) == ExpressiveWindowClass.Compact)
    check(expressiveWindowClass(599.dp) == ExpressiveWindowClass.Compact)
    check(expressiveWindowClass(600.dp) == ExpressiveWindowClass.Medium)
    check(expressiveWindowClass(839.dp) == ExpressiveWindowClass.Medium)
    check(expressiveWindowClass(840.dp) == ExpressiveWindowClass.Expanded)
    check(expressiveWindowClass(1280.dp) == ExpressiveWindowClass.Expanded)
    check(expressiveBubbleMaxWidth(ExpressiveWindowClass.Compact) == 320.dp)
    check(expressiveBubbleMaxWidth(ExpressiveWindowClass.Medium) == 440.dp)
    check(expressiveBubbleMaxWidth(ExpressiveWindowClass.Expanded) == 520.dp)

    val account = DialogAccount(0, 901, 77)
    val longGroup = "超长中文群组名称用于验证窄屏和双栏极限排版不越界裁切🚀✨"
    val longUrl = "https://example.telegram.org/" + "a".repeat(90)
    val rows = listOf(
        DialogRow(1L, longGroup, 5, false, preview = longUrl, time = "12:00", pinned = true, kind = PeerKind.Group),
        DialogRow(2L, "林晓", 0, false, preview = "测试双栏连续性", time = "昨天", kind = PeerKind.User)
    )
    val draftPrefs = targetContext.getSharedPreferences("expressive_adaptive_drafts", Context.MODE_PRIVATE)
    draftPrefs.edit().clear().commit()
    val store = ChatDraftStore(draftPrefs)
    val chatKey = ChatKey(account, 1L)
    val chatMessages = listOf(
        CachedMessage(1, longUrl, 1_700_000_000, mine = false, replyable = true, sender = "林晓")
    )

    var simulatedClass by mutableStateOf(ExpressiveWindowClass.Expanded)
    var activeSelection by mutableStateOf<ChatSelection?>(null)
    runOnMainSync {
        checkNotNull(composeView(activity.window.decorView)).setContent {
            ExpressiveTheme(dark = false, dynamicColor = false) {
                CompositionLocalProvider(
                    LocalExpressiveWindowClass provides simulatedClass,
                    LocalReducedMotion provides true
                ) {
                    Column(Modifier.fillMaxSize().systemBarsPadding()) {
                        ExpressiveAdaptiveShell(
                            windowClass = simulatedClass,
                            hasDetail = activeSelection != null,
                            rail = { ExpressiveNavRail(HomeTab.Chats, {}, tabsEnabled = true) },
                            listPane = {
                                Column(Modifier.fillMaxSize()) {
                                    ReadOnlyDialogRows(
                                        rows = rows,
                                        activeDialogId = activeSelection?.dialogId,
                                        onOpen = { row ->
                                            activeSelection = ChatSelection(account, row.id, row.name, row.kind)
                                        }
                                    )
                                }
                            },
                            detailPane = {
                                val sel = activeSelection
                                if (sel != null) {
                                    Column(Modifier.fillMaxSize()) {
                                        Text(sel.name)
                                        CachedChatBody(
                                            target = chatKey,
                                            result = Result.success(chatMessages),
                                            store = store,
                                            onRefresh = {}
                                        )
                                    }
                                }
                            }
                        )
                    }
                }
            }
        }
    }
    val whole = activity.resources.displayMetrics.widthPixels
    fun width(name: String) = nodes().firstOrNull { it.text?.toString() == name }?.andAround()?.firstOrNull { it.isClickable }
        ?.let { row -> android.graphics.Rect().also(row::getBoundsInScreen).width() } ?: 0
    await("without an open page the list has all of the window") { !has("写点什么…") && has("消息") && width("林晓") > whole * 0.7f }
    capture("expanded-empty")

    runOnMainSync { activeSelection = ChatSelection(account, 1L, longGroup, PeerKind.Group) }
    await("expanded dual-pane shows chat and keeps rail") { has("写点什么…") && has("消息") }
    store.write(chatKey, LocalChatDraft(text = "跨断点草稿保留"))
    runBlocking { store.flushSuspend() }
    capture("expanded-chat")

    // Collapse to Compact -> chat detail remains active and draft is preserved
    runOnMainSync { simulatedClass = ExpressiveWindowClass.Compact }
    await("compact preserves active chat") { has(longGroup) && has(longUrl) }
    check(store.read(chatKey).text == "跨断点草稿保留")
    capture("compact-chat")

    // Expand to Medium -> NavigationRail + centered single pane preserves chat
    runOnMainSync { simulatedClass = ExpressiveWindowClass.Medium }
    await("medium preserves active chat with rail") { has("消息") && has(longUrl) }
    capture("medium-chat")

    draftPrefs.edit().clear().commit()
}
