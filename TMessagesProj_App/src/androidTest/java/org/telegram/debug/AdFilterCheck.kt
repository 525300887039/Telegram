package org.telegram.debug

import android.app.Activity
import android.content.Context
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.collection.LongSparseArray
import androidx.compose.runtime.*
import org.telegram.messenger.*
import org.telegram.tgnet.TLRPC
import org.telegram.ui.expressive.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal fun ReadOnlyDialogsCheck.checkAdFilter(activity: Activity) {
    check(targetContext.packageName == "org.telegram.messenger.beta")
    check((0 until UserConfig.MAX_ACCOUNT_COUNT).none { UserConfig.getInstance(it).isClientActivated }) {
        "Use a signed-out beta package."
    }

    val slot = 3
    val config = UserConfig.getInstance(slot)
    val origUser = config.currentUser
    val origUid = config.clientUserId
    val origLoginTime = config.loginTime
    val origEnabled = SharedConfig.localAdFilterEnabled
    val origBlockNotify = SharedConfig.adFilterBlockNotifications
    val origAdFree = AdFreeController.isEnabled()

    fun setSyntheticUser(uid: Long, loginTime: Int) {
        config.setCurrentUser(TLRPC.TL_user().apply {
            id = uid
            first_name = "AdFilterTest"
        })
        config.clientUserId = uid
        config.loginTime = loginTime
    }

    fun drainGlobalQueue(delayMs: Long = 250L) {
        if (delayMs > 0) SystemClock.sleep(delayMs)
        val done = CountDownLatch(1)
        check(Utilities.globalQueue.postRunnable { done.countDown() })
        check(done.await(10, TimeUnit.SECONDS)) { "globalQueue did not drain" }
    }

    fun msg(dialogId: Long, id: Int, text: String, groupedId: Long = 0L, entities: List<TLRPC.MessageEntity> = emptyList()): TLRPC.TL_message =
        TLRPC.TL_message().apply {
            this.id = id
            this.dialog_id = dialogId
            this.date = 1_700_000_000 + id
            this.grouped_id = groupedId
            this.message = text
            this.peer_id = if (dialogId < 0) TLRPC.TL_peerChannel().apply { channel_id = -dialogId }
            else TLRPC.TL_peerUser().apply { user_id = dialogId }
            this.from_id = this.peer_id
            if (entities.isNotEmpty()) {
                this.flags = this.flags or 128
                this.entities.addAll(entities)
            }
        }

    fun hashtagEntity(text: String, tag: String) = TLRPC.TL_messageEntityHashtag().apply {
        offset = text.indexOf(tag)
        length = tag.length
    }

    fun urlEntity(text: String, url: String) = TLRPC.TL_messageEntityUrl().apply {
        offset = text.indexOf(url)
        length = url.length
    }

    try {
        runOnMainSync {
            setSyntheticUser(995501L, 995501)
            SharedConfig.setLocalAdFilterEnabled(true)
            SharedConfig.setAdFilterBlockNotifications(true)
        }

        // ---- Part A: Real Android SQLite LocalAdFilter ----
        val dialogA = -95801L
        val filter = LocalAdFilter.getInstance(slot)
        filter.clearAll()
        val filterA = LocalAdFilter.getInstance(slot)

        val textA = "#推广 限时特惠 https://promo.example/deal"
        val item10 = msg(
            dialogA, 10, textA, groupedId = 7001L,
            entities = listOf(hashtagEntity(textA, "#推广"), urlEntity(textA, "https://promo.example/deal"))
        )
        val item11 = msg(dialogA, 11, "", groupedId = 7001L)
        val candidates = AdFilterMatcher.extractCandidates(dialogA, listOf(item10, item11))
        val tagCand = candidates.first { it.kind == AdFilterMatcher.KIND_HASHTAG && it.pattern == "推广" }
        val linkCand = candidates.first { it.kind == AdFilterMatcher.KIND_LINK_TARGET && it.pattern == "promo.example" }

        val added = filterA.markAsAd(
            dialogA, "测试频道A", false, listOf(item10, item11),
            listOf(tagCand.toRuleDraft(dialogA), linkCand.toRuleDraft(dialogA))
        )
        check(added == 2) { "Expected 2 rules added, got $added" }
        check(filterA.evaluate(dialogA, listOf(item10)).visibility == LocalAdFilter.Visibility.HIDDEN_MANUAL)
        check(filterA.evaluate(dialogA, listOf(item11)).visibility == LocalAdFilter.Visibility.HIDDEN_MANUAL)
        check(filterA.hiddenMessages.size == 1) { "Expected a single record of the album, got ${filterA.hiddenMessages.size}" }
        check(filterA.allRules.size == 2) { "Expected 2 rules, got ${filterA.allRules.size}" }

        val item12 = msg(dialogA, 12, "#推广 第二条广告", entities = listOf(hashtagEntity("#推广 第二条广告", "#推广")))
        repeat(3) {
            check(filterA.evaluate(dialogA, listOf(item12)).visibility == LocalAdFilter.Visibility.HIDDEN_RULE)
        }
        drainGlobalQueue(250L)
        val logs12 = filterA.blockedLogs.filter { it.dialogId == dialogA && it.mid == 12 }
        check(logs12.size == 1) { "Expected 1 blocked log for mid 12, got ${logs12.size}" }
        val totalHits = filterA.allRules.sumOf { it.hitCount }
        check(totalHits == 1) { "Expected idempotent total hitCount=1, got $totalHits" }

        filterA.restoreHiddenMessage(dialogA, 10, 7001L)
        check(filterA.evaluate(dialogA, listOf(item10)).visibility == LocalAdFilter.Visibility.VISIBLE)
        check(filterA.evaluate(dialogA, listOf(item11)).visibility == LocalAdFilter.Visibility.VISIBLE)
        check(filterA.allRules.all { it.enabled }) { "Rules should remain enabled after restoring album" }

        runOnMainSync { LocalAdFilter.setGlobalEnabled(false) }
        check(filterA.evaluate(dialogA, listOf(item12)).visibility == LocalAdFilter.Visibility.VISIBLE)
        check(filterA.allRules.size == 2 && filterA.blockedLogs.size == 1)
        runOnMainSync { LocalAdFilter.setGlobalEnabled(true) }
        check(filterA.evaluate(dialogA, listOf(item12)).visibility == LocalAdFilter.Visibility.HIDDEN_RULE)

        val secretDialog = DialogObject.makeEncryptedDialogId(88L)
        val secretMsg = msg(secretDialog, -101, "secret text")
        filterA.markAsAd(secretDialog, "私密", true, listOf(secretMsg), emptyList())
        val secretRecord = filterA.hiddenMessages.first { it.dialogId == secretDialog && it.mid == -101 }
        check(secretRecord.secret && secretRecord.preview.isEmpty()) { "Secret preview leaked: ${secretRecord.preview}" }

        // Account switch isolation
        runOnMainSync { setSyntheticUser(995502L, 995502) }
        val filterOther = LocalAdFilter.getInstance(slot)
        check(filterOther.allRules.isEmpty() && filterOther.hiddenMessages.isEmpty()) {
            "Account switch did not isolate LocalAdFilter DB"
        }
        runOnMainSync { setSyntheticUser(995501L, 995501) }
        LocalAdFilter.getInstance(slot).clearAll()

        // ---- Part B: Real NotificationsController interception ----
        val dialogB = -95802L
        val filterB = LocalAdFilter.getInstance(slot)
        filterB.addManualRule(dialogB, AdFilterMatcher.KIND_HASHTAG, "推广", "#推广")

        val renderer = object : NotificationsController(slot) {
            override fun showOrUpdateNotification(notifyAboutLast: Boolean) = Unit
            override fun isGlobalNotificationsEnabled(type: Int) = true
            init { showBadgeNumber = false }
        }
        val skipMethod = NotificationsController::class.java
            .getDeclaredMethod("skipNotification", MessageObject::class.java, Int::class.javaPrimitiveType)
            .apply { isAccessible = true }
        fun isSkipped(obj: MessageObject): Boolean = skipMethod.invoke(null, obj, slot) as Boolean
        @Suppress("UNCHECKED_CAST")
        val instancesField = NotificationsController::class.java.getDeclaredField("Instance").apply { isAccessible = true }
        val instances = instancesField.get(null) as Array<NotificationsController?>
        val prevController = instances[slot]
        val queueField = NotificationsController::class.java.getDeclaredField("notificationsQueue").apply { isAccessible = true }
        val notifyQueue = queueField.get(renderer) as DispatchQueue2

        fun drainNotify() {
            val done = CountDownLatch(1)
            check(notifyQueue.postRunnable { done.countDown() } && done.await(10, TimeUnit.SECONDS)) {
                "notificationsQueue did not drain"
            }
        }

        instances[slot] = renderer
        try {
            val adRaw = msg(dialogB, 19, "#推广 测试", entities = listOf(hashtagEntity("#推广 测试", "#推广")))
            val okRaw = msg(dialogB, 18, "正常消息")
            val adObj = MessageObject(slot, adRaw, false, false)
            val okObj = MessageObject(slot, okRaw, false, false)
            check(isSkipped(adObj)) { "Expected ad notification skipped" }
            check(!isSkipped(okObj)) { "Expected normal notification allowed" }

            // Incoming 2-item album batch where one item carries #推广 and the other is captionless
            val album20 = MessageObject(slot, msg(dialogB, 20, "#推广 相册标题", groupedId = 7002L), "preview", "fixture", null, false, false, true, false)
            val album21 = MessageObject(slot, msg(dialogB, 21, "", groupedId = 7002L), "preview", "fixture", null, false, false, true, false)
            val albumLatch = CountDownLatch(1)
            renderer.processNewMessages(arrayListOf(album20, album21), true, true, albumLatch)
            check(albumLatch.await(10, TimeUnit.SECONDS))
            drainNotify()
            check(renderer.pushMessagesSnapshot.none { it.dialogId == dialogB && (it.id == 20 || it.id == 21) }) {
                "Album batch ad leaked into notifications"
            }

            // FCM retroactive retraction: benign preview first, then full MTProto ad message
            val fcm501 = MessageObject(slot, msg(dialogB, 501, "新消息"), "新消息", "fixture", null, false, false, true, false)
            val fcmLatch = CountDownLatch(1)
            renderer.processNewMessages(arrayListOf(fcm501), true, true, fcmLatch)
            check(fcmLatch.await(10, TimeUnit.SECONDS))
            drainNotify()
            check(renderer.pushMessagesSnapshot.any { it.dialogId == dialogB && it.id == 501 }) {
                "Expected benign FCM preview 501 in snapshot"
            }

            val full501 = MessageObject(
                slot,
                msg(dialogB, 501, "#推广 完整广告正文", entities = listOf(hashtagEntity("#推广 完整广告正文", "#推广"))),
                false, false
            )
            val retractLatch = CountDownLatch(1)
            renderer.processNewMessages(arrayListOf(full501), true, false, retractLatch)
            check(retractLatch.await(10, TimeUnit.SECONDS))
            drainNotify()
            check(renderer.pushMessagesSnapshot.none { it.dialogId == dialogB && it.id == 501 }) {
                "FCM preview 501 was not retracted when MTProto ad arrived"
            }

            // Edited ad retraction: benign first, then edited into #推广
            val benign502 = MessageObject(slot, msg(dialogB, 502, "普通通知"), "普通通知", "fixture", null, false, false, true, false)
            val add502 = CountDownLatch(1)
            renderer.processNewMessages(arrayListOf(benign502), true, true, add502)
            check(add502.await(10, TimeUnit.SECONDS))
            drainNotify()
            check(renderer.pushMessagesSnapshot.any { it.dialogId == dialogB && it.id == 502 }) {
                "Expected benign notification 502 in snapshot"
            }

            val edited502 = MessageObject(
                slot,
                msg(dialogB, 502, "#推广 编辑为广告", entities = listOf(hashtagEntity("#推广 编辑为广告", "#推广"))),
                false, false
            )
            val edits = LongSparseArray<ArrayList<MessageObject>>()
            edits.put(dialogB, arrayListOf(edited502))
            renderer.processEditedMessages(edits)
            drainNotify()
            check(renderer.pushMessagesSnapshot.none { it.dialogId == dialogB && it.id == 502 }) {
                "Notification 502 was not retracted after editing into ad"
            }

            // Cold restore processLoadedUnreadMessages
            val unread503 = msg(dialogB, 503, "保留的未读消息")
            val unread504 = msg(dialogB, 504, "#推广 被过滤的未读", entities = listOf(hashtagEntity("#推广 被过滤的未读", "#推广")))
            val dialogs = LongSparseArray<Int>().apply { put(dialogB, 2) }
            renderer.processLoadedUnreadMessages(dialogs, arrayListOf(unread503, unread504), ArrayList(), ArrayList(), ArrayList(), ArrayList(), ArrayList())
            drainNotify()
            check(renderer.pushMessagesSnapshot.any { it.dialogId == dialogB && it.id == 503 }) {
                "Benign unread 503 missing after processLoadedUnreadMessages"
            }
            check(renderer.pushMessagesSnapshot.none { it.dialogId == dialogB && it.id == 504 }) {
                "Blocked unread 504 leaked in processLoadedUnreadMessages"
            }
        } finally {
            instances[slot] = prevController
        }

        // ---- Part C: Real Compose UI E2E on Emulator ----
        LocalAdFilter.getInstance(slot).clearAll()
        val uiDialog = -95803L
        val account = DialogAccount(slot, 995501L, 995501)
        val key = ChatKey(account, uiDialog)
        val text3 = "#推广 明天继续打折"
        val text2 = "#推广 限时特惠 https://promo.example/a"
        val text1 = "正常讨论消息"
        val rows = listOf(
            CachedMessage(3, text3, 1_700_000_003, false, true, source = msg(uiDialog, 3, text3, entities = listOf(hashtagEntity(text3, "#推广")))),
            CachedMessage(2, text2, 1_700_000_002, false, true, source = msg(uiDialog, 2, text2, entities = listOf(hashtagEntity(text2, "#推广"), urlEntity(text2, "https://promo.example/a")))),
            CachedMessage(1, text1, 1_700_000_001, false, true, source = msg(uiDialog, 1, text1))
        )
        val prefs = targetContext.getSharedPreferences("ad-filter-check-drafts", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val store = ChatDraftStore(prefs)
        var inSettings by mutableStateOf(false)

        show(activity) {
            if (!inSettings) {
                CachedChatBody(
                    target = key,
                    result = Result.success(rows),
                    store = store,
                    messageActions = ChatMessageActions(),
                    onRefresh = {}
                )
            } else {
                ExpressiveAdFilterSettingsScreen(slot)
            }
        }

        await("all 3 fixture messages render") { has(text1) && has(text2) && has(text3) }
        tap(text2)
        await("message action menu offers mark as ad") { has("标记为广告") }
        tap("标记为广告")
        await("mark ad dialog opens") { has("标记为广告并隐藏") }
        tap("#推广")
        tap("隐藏")
        await("both #推广 messages hidden and normal stays") { !has(text2) && !has(text3) && has(text1) }

        runOnMainSync { inSettings = true }
        await("settings shows rule #推广") { has("规则 (1)") && has("#标签 · #推广") }

        val hiddenTab = nodes().firstOrNull { it.text?.toString()?.startsWith("已隐藏消息 (") == true }
            ?: error("Hidden messages tab missing")
        tap(hiddenTab.text.toString())
        settle()
        await("restore button visible") { has("恢复显示") }
        tap("恢复显示")
        SystemClock.sleep(300)
        settle()
        if (has("同时停用这条规则？")) {
            tap("取消")
            await("disable rule dialog dismissed") { !has("同时停用这条规则？") }
        }

        runOnMainSync { inSettings = false }
        await("restored message reappears in chat") { has(text1) && (has(text2) || has(text3)) }

        // ---- Part D: What else goes on in chats with hidden ads ----
        checkAdFilterChats(activity, account, store)
    } finally {
        runOnMainSync {
            runCatching { LocalAdFilter.getInstance(slot).clearAll() }
            SharedConfig.setLocalAdFilterEnabled(origEnabled)
            SharedConfig.setAdFilterBlockNotifications(origBlockNotify)
            AdFreeController.setEnabled(origAdFree)
            if (origUser != null) {
                config.setCurrentUser(origUser)
            } else {
                UserConfig::class.java.getDeclaredField("currentUser").apply { isAccessible = true }.set(config, null)
            }
            config.clientUserId = origUid
            config.loginTime = origLoginTime
        }
    }
}
