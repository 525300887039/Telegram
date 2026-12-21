package org.telegram.debug

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import androidx.collection.LongSparseArray
import org.telegram.messenger.ExpressiveEntryIntent
import org.telegram.messenger.checkDatabaseMigration
import org.telegram.messenger.checkPushIdentity
import org.telegram.messenger.checkPushStorage
import org.telegram.messenger.checkNotificationReads
import org.telegram.messenger.readFixtureThrough
import org.telegram.messenger.readFixtureReactions
import org.telegram.messenger.support.LongSparseIntArray
import org.telegram.messenger.MessageObject
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.NotificationsController
import org.telegram.tgnet.TLRPC
import org.telegram.messenger.R
import org.telegram.ui.expressive.ExpressiveActivity
import org.telegram.ui.expressive.ExpressiveIncomingAction
import org.telegram.ui.expressive.ExpressiveLauncher
import org.telegram.ui.expressive.parseExpressiveIntent
import org.telegram.ui.expressive.DialogAccount
import org.telegram.ui.expressive.savedRoute
import org.telegram.ui.expressive.restorePendingRoute
import org.telegram.ui.expressive.parseExpressiveProxyUri
import org.telegram.ui.expressive.parseExpressiveUri
import org.telegram.ui.expressive.address
import org.telegram.ui.expressive.port
import org.telegram.ui.expressive.secret
import java.io.File

/** Standalone Manifest & ExpressiveIntentRouter verification on signed-out device. */
internal fun ReadOnlyDialogsCheck.checkLauncherNavigation() {
    fun report(text: String) = sendStatus(0, Bundle().apply { putString("stream", "Navigation: $text\n") })
    fun capture(name: String) {
        settle()
        android.os.SystemClock.sleep(300)
        uiAutomation.takeScreenshot()?.let { bitmap ->
            val image = bitmap.copy(Bitmap.Config.ARGB_8888, true)
            File(targetContext.filesDir, "navigation-$name.png").outputStream().use {
                image.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        }
    }

    check(ExpressiveEntryIntent.getMainActivityClass() == ExpressiveActivity::class.java)
    check(ExpressiveEntryIntent.createMainIntent(targetContext).component?.className == ExpressiveActivity::class.java.name)

    val launchIntent = checkNotNull(targetContext.packageManager.getLaunchIntentForPackage(targetContext.packageName)) {
        "PackageManager did not resolve a MAIN/LAUNCHER entry for ${targetContext.packageName}"
    }
    val launchComponent = checkNotNull(launchIntent.component)
    val resolvedInfo = targetContext.packageManager.getActivityInfo(launchComponent, 0)
    check(
        resolvedInfo.name == ExpressiveActivity::class.java.name ||
            resolvedInfo.targetActivity == ExpressiveActivity::class.java.name
    ) {
        "Resolved launcher entry ${launchComponent.flattenToShortString()} targets ${resolvedInfo.targetActivity}, expected ${ExpressiveActivity::class.java.name}"
    }
    android.os.ParcelFileDescriptor.AutoCloseInputStream(
        uiAutomation.executeShellCommand(
            "am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n ${launchComponent.flattenToShortString()}"
        )
    ).use { it.readBytes() }

    await("signed-out MAIN/LAUNCHER opens ExpressiveActivity directly with ExpressiveAuth") {
        has("Telegram Expressive")
    }
    settle()
    runOnMainSync {
        val drawable = targetContext.resources.getDrawable(R.drawable.compose_panel_shadow)
        check(drawable.intrinsicWidth > 0 && drawable.intrinsicHeight > 0)
    }
    check(!has("原版功能") && !has("林晓") && !has("演示") && !has("本地测试数据"))
    capture("signed-out-expressive-activity")
    report("standalone MAIN/LAUNCHER signed-out startup lands directly on ExpressiveActivity -> ExpressiveAuth")

    val openChatUser = parseExpressiveIntent(
        Intent("com.tmessages.openchat1001").apply {
            putExtra("userId", 777000L)
            putExtra("currentAccount", 0)
        }
    )
    check(openChatUser is ExpressiveIncomingAction.OpenChatById && openChatUser.dialogId == 777000L && openChatUser.accountSlot == 0)

    val openChatGroup = parseExpressiveIntent(
        Intent("com.tmessages.openchat1002").apply {
            putExtra("chatId", 123456L)
            putExtra("currentAccount", 0)
        }
    )
    check(openChatGroup is ExpressiveIncomingAction.OpenChatById && openChatGroup.dialogId == -123456L)

    val otherAccount = Intent("com.tmessages.openchat1003").apply {
        putExtra("chatId", 123456L)
        putExtra("currentAccount", 2)
        putExtra("topicId", 42L)
        putExtra("messageId", 81)
    }
    val other = parseExpressiveIntent(otherAccount)
    check(other is ExpressiveIncomingAction.OpenChatById && other.accountSlot == 2 &&
        other.topicId == 42L && other.anchorMessageId == 81) { "Signed-out notification was redirected to the selected account: $other" }
    check(parseExpressiveIntent(otherAccount.putExtra("currentAccount", -1)) == null)
    check(parseExpressiveIntent(otherAccount.putExtra("currentAccount", "bad")) == null)
    val grouped = parseExpressiveIntent(Intent("com.tmessages.openchat1004").putExtra("currentAccount", 2))
    check(grouped is ExpressiveIncomingAction.SwitchAccount && grouped.accountSlot == 2)
    val owner = DialogAccount(2, 222, 37)
    val tap = Intent("com.tmessages.openchat1005").putExtra("chatId", 123456L)
    ExpressiveEntryIntent.putNotificationTarget(tap, owner.slot, owner.userId, owner.loginTime, 81, 42L)
    val posted = parseExpressiveIntent(tap) as ExpressiveIncomingAction.OpenChatById
    check(posted.matches(owner) && !posted.matches(owner.copy(loginTime = 38)) && !posted.matches(owner.copy(userId = 333)))
    val restored = restorePendingRoute(posted.savedRoute()) as ExpressiveIncomingAction.OpenChatById
    check(restored.copy(token = posted.token) == posted && restored.topicId == 42L && restored.anchorMessageId == 81)
    val summary = Intent("com.tmessages.openchat1006")
    ExpressiveEntryIntent.putNotificationTarget(summary, owner.slot, owner.userId, owner.loginTime, 81, 42L)
    val summaryRoute = parseExpressiveIntent(summary) as ExpressiveIncomingAction.SwitchAccount
    check(!summary.hasExtra("messageId") && !summary.hasExtra("topicId"))
    check(restorePendingRoute(summaryRoute.savedRoute())?.matches(owner) == true)
    check(restorePendingRoute(Bundle()) == null)
    check(parseExpressiveIntent(Intent("com.tmessages.openchat1007").putExtra("chatId", 92).putExtra("topicId", 31))
        .let { it is ExpressiveIncomingAction.OpenChatById && it.dialogId == -92L && it.topicId == 31L })
    checkPushIdentity(targetContext)
    report("notification target, 64-bit push accounts, distinct unsent reply actions, grouped tap and route recreation")
    checkDatabaseMigration(targetContext.cacheDir)
    report("temporary SQLite: failed index replacement and busy reader rolled back; four indexes rebuilt and reopened")
    report("temporary SQLite: v177 upgrade and both interrupted v179 widget migrations preserved pending messages")
    report("restore: skip the visible topic, deduplicate pushes by channel/message or random id")
    fun push(channel: Long, id: Int, topic: Int, random: Long = 0): MessageObject {
        val row = TLRPC.TL_message().apply {
            this.id = id
            dialog_id = -channel
            peer_id = TLRPC.TL_peerChannel().apply { channel_id = channel }
            reply_to = TLRPC.TL_messageReplyHeader().apply { forum_topic = true; reply_to_top_id = topic }
            random_id = random
        }
        return MessageObject(0, row, "fixture", "fixture", null, false, false, true, false)
    }
    val controller = object : NotificationsController(0) {
        var allowStoryReactions = false
        override fun isGlobalNotificationsEnabled(type: Int) = allowStoryReactions || type != NotificationsController.TYPE_REACTIONS_STORIES
        // Signed-out system delivery would dismiss and erase the very rows this fixture is checking.
        var renders = 0
        var alerted = false
        override fun showOrUpdateNotification(notifyAboutLast: Boolean) { renders++; alerted = notifyAboutLast }
        init { showBadgeNumber = false }
    }
    val loaded = java.util.concurrent.CountDownLatch(1)
    val observer = NotificationCenter.NotificationCenterDelegate { _, _, _ -> loaded.countDown() }
    val center = NotificationCenter.getInstance(0)
    try {
        runOnMainSync {
            center.addObserver(observer, NotificationCenter.dialogsUnreadCounterChanged)
            controller.setOpenedDialogId(-9101, 70)
            controller.processLoadedUnreadMessages(LongSparseArray(), null, arrayListOf(
                push(9101, 8, 70), push(9101, 7, 71), push(9101, 7, 71), push(9102, 7, 71),
                push(9102, 0, 71, 123), push(9102, 0, 71, 123), push(9102, 0, 71, 124)
            ), null, null, null, null)
        }
        check(loaded.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "Missing restored notification count" }
        val topicKey = NotificationsController.getSharedPrefKey(-9101, 1)
        val dialogKey = NotificationsController.getSharedPrefKey(-5005, 0)
        check(controller.totalUnreadCount == 4 && topicKey == "-9101_1" && dialogKey == "-5005") {
            "Restored count=${controller.totalUnreadCount}, topic=$topicKey, dialog=$dialogKey"
        }
        report("mixed batch: count each distinct scheduled row, not regular rows or muted story reactions")
        fun scheduled(channel: Long, id: Int) = push(channel, id, 0).apply { messageOwner.from_scheduled = true }
        val processed = java.util.concurrent.CountDownLatch(1)
        runOnMainSync {
            controller.processNewMessages(arrayListOf(
                push(9105, 11, 0), scheduled(9103, 11), scheduled(9103, 11),
                scheduled(9103, -12).apply { isStoryReactionPush = true }, scheduled(9104, 11)
            ), true, false, processed)
        }
        check(processed.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "Missing mixed batch result" }
        check(controller.totalUnreadCount == 6) { "Mixed batch added ${controller.totalUnreadCount - 4} instead of 2" }
        report("restore: same random id in two dialogs, promote each placeholder once, reject other accounts")
        val reloaded = java.util.concurrent.CountDownLatch(1)
        val onReload = NotificationCenter.NotificationCenterDelegate { _, _, _ -> reloaded.countDown() }
        val foreign = push(9112, 17, 0).apply { currentAccount = 1; messageOwner.from_scheduled = true }
        try {
            runOnMainSync {
                center.addObserver(onReload, NotificationCenter.dialogsUnreadCounterChanged)
                controller.setOpenedDialogId(0, 0)
                controller.processLoadedUnreadMessages(LongSparseArray(), null, arrayListOf(
                    push(9110, 0, 70, 811), push(9111, 0, 70, 811), foreign
                ), null, null, null, null)
            }
            check(reloaded.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "Missing second restore" }
        } finally {
            runOnMainSync { center.removeObserver(onReload, NotificationCenter.dialogsUnreadCounterChanged) }
        }
        fun deliver(vararg rows: MessageObject) {
            val done = java.util.concurrent.CountDownLatch(1)
            runOnMainSync { controller.processNewMessages(arrayListOf(*rows), true, false, done) }
            check(done.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "Missing promotion result" }
        }
        fun promoted(channel: Long) = MessageObject(0, push(channel, 18, 70, 811).messageOwner.apply {
            message = "actual row"; from_scheduled = true
        }, false, false)
        // The counter event can reach the UI before the notification queue finishes its restore render.
        deliver(foreign)
        val before = controller.totalUnreadCount
        val renders = controller.renders
        deliver(promoted(9110), promoted(9111), promoted(9110))
        val after = controller.totalUnreadCount
        deliver(foreign, scheduled(9113, 19).apply { currentAccount = 1 })
        check(before == 2 && after == 2 && controller.totalUnreadCount == 2) {
            "Expected two dialogs; restored=$before, promoted=$after, after foreign=${controller.totalUnreadCount}"
        }
        check(controller.renders == renders + 1 && !controller.alerted) { "Promoted notification was stale or alerted again" }
        val promotedRows = controller.pushMessagesSnapshot
        check(promotedRows.size == 2 && promotedRows.all { !it.isFcmMessage && it.id == 18 && it.currentAccount == 0 })
        check(promotedRows.map { it.dialogId }.toSet() == setOf(-9110L, -9111L))
        controller.processEditedMessages(LongSparseArray<ArrayList<MessageObject>>().apply {
            put(-9110L, arrayListOf(promoted(9110).apply { currentAccount = 1 }))
        })
        deliver(promoted(9111))
        check(controller.pushMessagesSnapshot.none { it.currentAccount != 0 }) { "Foreign edit replaced a local row" }
        controller.removeNotificationsForTopic(-9110, 70)
        deliver(promoted(9111))
        check(controller.totalUnreadCount == 1) { "Removing a topic also affected another dialog" }
        deliver(promoted(9110))
        check(controller.totalUnreadCount == 2) { "Removed notification left a stale index" }
        report("live stories: deletion and read ranges stay in one dialog")
        fun live(channel: Long) = push(channel, 29, 0).apply {
            isLiveStoryPush = true
            messageOwner.date = (System.currentTimeMillis() / 1000).toInt()
        }
        deliver(live(9120), live(9121), live(9121))
        controller.processDeleteStory(-9120, 29)
        deliver(promoted(9111))
        check(controller.pushMessagesSnapshot.filter { it.isLiveStoryPush }.map { it.dialogId } == listOf(-9121L)) {
            "Deleting one live story removed its neighbor"
        }
        deliver(live(9120))
        controller.processReadStories(-9121, 29)
        deliver(promoted(9111))
        check(controller.pushMessagesSnapshot.filter { it.isLiveStoryPush }.map { it.dialogId } == listOf(-9120L)) {
            "Reading one live story affected a different dialog or left a stale index"
        }
        deliver(push(9120, 29, 0), live(9120))
        check(controller.pushMessagesSnapshot.count { it.dialogId == -9120L && it.id == 29 } == 2)
        controller.processReadMessages(null, -9120, 0, 29, false)
        deliver(foreign)
        check(controller.pushMessagesSnapshot.single { it.dialogId == -9120L }.isLiveStoryPush)
        check(controller.totalUnreadCount == 2) { "A story changed the chat unread count" }

        report("temporary SQLite: exact preview matches, random IDs, failed writes, live and grouped story restore")
        val (stored, stories) = checkPushStorage(targetContext.cacheDir)
        runOnMainSync { controller.processLoadedUnreadMessages(LongSparseArray(), null, stored, null, null, null, stories) }
        deliver(foreign)
        check(controller.pushMessagesSnapshot.count { it.dialogId == -9120L && it.id == 29 } == 2)
        check(controller.totalUnreadCount == 4) { "Live story counted as an unread message on restore" }
        val other = stories.single { it.date == stories.maxOf { s -> s.date } }
        val oldest = other.date
        val initialRenders = controller.renders
        controller.processIgnoreStories(-9120)
        controller.processReadStories(-9121, 27)
        deliver(foreign)
        check(other.date == oldest + 1000 && controller.renders == initialRenders + 2 && !controller.alerted) {
            "Grouped story read lost newer rows or affected another dialog"
        }
        check(!controller.pushMessagesSnapshot.single { it.dialogId == -9120L }.isLiveStoryPush)
        controller.processDeleteStory(-9121, 27)
        controller.processDeleteStory(-9121, 28)
        controller.processIgnoreStories(-9121)
        deliver(foreign)
        check(controller.renders == initialRenders + 3 && controller.totalUnreadCount == 4)
        report("live and grouped stories: same-ID chat row preserved; scoped ignore, partial read and delete passed")
        controller.allowStoryReactions = true
        runOnMainSync { controller.processLoadedUnreadMessages(LongSparseArray(), null, stored, null, null, null, null) }
        deliver(foreign)
        check(controller.pushMessagesSnapshot.single { it.isStoryReactionPush }.id == -29)
        check(controller.totalUnreadCount == 4) { "Story reaction counted as unread chat: ${controller.totalUnreadCount}" }
        fun reaction(channel: Long) = scheduled(channel, -29).apply { isStoryReactionPush = true }
        deliver(reaction(9112))
        controller.processIgnoreStoryReactions(-9111)
        deliver(foreign)
        check(controller.pushMessagesSnapshot.single { it.isStoryReactionPush }.dialogId == -9112L)
        deliver(reaction(9111))
        check(controller.pushMessagesSnapshot.count { it.isStoryReactionPush } == 2)
        controller.processIgnoreStoryReactions(0)
        controller.processIgnoreStories(-9120)
        deliver(foreign)
        check(controller.pushMessagesSnapshot.none { it.isStoryReactionPush || it.isLiveStoryPush })
        check(controller.totalUnreadCount == 4)
        report("story reactions: scoped and global dismissal preserve the chat count")
        val secret = org.telegram.messenger.DialogObject.makeEncryptedDialogId(3)
        fun encrypted(dialog: Long, id: Int) = TLRPC.TL_message().apply {
            this.id = id
            dialog_id = dialog
            peer_id = TLRPC.TL_peerUser().apply { user_id = 121 }
            message = "fixture"
            random_id = 913
        }
        val anonymous = MessageObject(0, encrypted(NotificationsController.globalSecretChatId, 0), "fixture", "", null, true, false, false, false)
        runOnMainSync { controller.processLoadedUnreadMessages(LongSparseArray(), null, arrayListOf(anonymous, push(9110, 0, 0, 913)), null, null, null, null) }
        deliver(foreign)
        val beforeSecret = controller.renders
        deliver(MessageObject(0, encrypted(secret, -2), false, false))
        check(controller.renders == beforeSecret + 1 && !controller.alerted)
        val resolved = controller.pushMessagesSnapshot
        check(resolved.size == 2 && resolved.single { it.dialogId == secret }.id == -2 && resolved.any { it.dialogId == -9110L }) {
            "Anonymous secret preview survived promotion: ${resolved.size} rows"
        }
        check(controller.totalUnreadCount == 2)
        controller.removeNotificationsForDialog(secret)
        deliver(foreign)
        check(controller.totalUnreadCount == 1 && controller.pushMessagesSnapshot.single().dialogId == -9110L)
        runOnMainSync {
            controller.setOpenedDialogId(secret, 0)
            controller.processLoadedUnreadMessages(LongSparseArray(), null, arrayListOf(anonymous), null, null, null, null)
        }
        deliver(MessageObject(0, encrypted(secret, -2), false, false))
        check(controller.totalUnreadCount == 0 && controller.pushMessagesSnapshot.isEmpty())
        report("anonymous encrypted preview respects the resolved chat and preserves unrelated channel pushes")
        runOnMainSync {
            controller.setOpenedDialogId(0, 0)
            controller.processLoadedUnreadMessages(LongSparseArray(), null, arrayListOf(
                push(9110, 17, 71), push(9110, 18, 70), push(9110, 19, 70), push(9110, 0, 70, 921)
            ), null, null, null, null)
        }
        controller.readFixtureThrough(70, -1)
        controller.processDialogsUpdateRead(LongSparseIntArray().apply { put(-9110, 0) })
        deliver(foreign)
        check(controller.totalUnreadCount == 3 && controller.pushMessagesSnapshot.map { it.id }.sorted() == listOf(0, 17, 19)) {
            "Zero count after a topic read erased a sibling, newer row or unresolved preview: ${controller.pushMessagesSnapshot.map { it.id }}"
        }
        controller.readFixtureThrough(0, 0)
        deliver(foreign)
        check(controller.totalUnreadCount == 2 && controller.pushMessagesSnapshot.map { it.id }.sorted() == listOf(0, 19))
        report("bounded notification read retains newer messages, unresolved previews and sibling topics")
        fun checkNotifications(vararg expected: Int) {
            deliver(foreign) // Drain the notification queue before reading the snapshot.
            val ids = controller.pushMessagesSnapshot.map { it.id }.sorted()
            check(ids == expected.sorted() && controller.totalUnreadCount == expected.size) {
                "Expected ${expected.toList()}, retained $ids, count=${controller.totalUnreadCount}"
            }
        }
        runOnMainSync {
            controller.processLoadedUnreadMessages(LongSparseArray(), null, arrayListOf(
                push(9110, 18, 70), push(9110, 19, 70), push(9110, 7, 71),
                push(9110, 5, 70).apply { isReactionPush = true }, push(9110, 6, 71).apply { isReactionPush = true }
            ), null, null, null, null)
        }
        checkNotifications(5, 6, 7, 18, 19)
        controller.readFixtureThrough(70, -1)
        checkNotifications(5, 6, 7, 19)
        controller.readFixtureThrough(0, 0)
        checkNotifications(5, 6, 19)
        controller.processReadMessages(LongSparseIntArray().apply { put(-9110, 18) }, 0, 0, 0, false)
        controller.processReadMessages(null, -9110, 0, 5, true)
        checkNotifications(5, 6, 19)
        report("message and topic reads preserve newer reactions to older messages in SQLite and memory")
        controller.readFixtureReactions(71, listOf(5))
        controller.readFixtureReactions(70, emptyList())
        checkNotifications(5, 6, 19)
        controller.readFixtureReactions(70, listOf(5, 6, 19))
        checkNotifications(6, 19)
        controller.processDialogsUpdateRead(LongSparseIntArray().apply { put(-9110, 0) })
        checkNotifications(6, 19)
        controller.processReadMessages(LongSparseIntArray().apply { put(-9110, 19) }, 0, 0, 0, false)
        checkNotifications(6)
        controller.readFixtureReactions(70, null)
        checkNotifications(6)
        controller.readFixtureReactions(71, null)
        checkNotifications()
        runOnMainSync {
            controller.processLoadedUnreadMessages(LongSparseArray(), null, arrayListOf(
                push(9110, 5, 70).apply { isReactionPush = true }, push(9110, 6, 71).apply { isReactionPush = true },
                push(9111, 5, 70).apply { isReactionPush = true }, push(9110, 19, 70)
            ), null, null, null, null)
        }
        controller.readFixtureReactions(0, null)
        checkNotifications(5, 19)
        check(controller.pushMessagesSnapshot.single { it.isReactionPush }.dialogId == -9111L)
        controller.removeNotificationsForDialog(-9111)
        checkNotifications(19)
        controller.removeDeletedHisoryFromNotifications(LongSparseIntArray().apply { put(-9110, 19) })
        checkNotifications()
        report("explicit reaction reads are scoped by dialog, topic and id and survive count updates")
        runOnMainSync {
            controller.processLoadedUnreadMessages(LongSparseArray(), null, arrayListOf(
                push(9110, 18, 70), push(9110, 19, 70), push(9110, 0, 70, 921),
                scheduled(9110, 17), push(9110, 5, 70).apply { isReactionPush = true }
            ), null, null, null, null)
        }
        checkNotifications(0, 5, 17, 18, 19)
        val beforeInbox = controller.renders
        controller.processReadMessages(LongSparseIntArray().apply { put(-9110, 18) }, 0, 0, 0, false)
        checkNotifications(0, 5, 17, 19)
        check(controller.renders > beforeInbox && !controller.alerted) { "Read without a count update left a stale system notification" }
        controller.processDialogsUpdateRead(LongSparseIntArray().apply { put(-9110, 0) })
        checkNotifications(0, 5, 17, 19)
        controller.removeNotificationsForDialog(-9110)
        checkNotifications()
        report("read boundaries survive a late zero count and redraw without a count change")
    } finally {
        runOnMainSync {
            center.removeObserver(observer, NotificationCenter.dialogsUnreadCounterChanged)
            center.removeObserver(controller, NotificationCenter.fileLoaded)
        }
    }
    checkNotificationReads(::report)
    val historyIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://t.me/telegram")).apply {
        addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
    }
    check(parseExpressiveIntent(historyIntent) == null)

    val tmeUser = parseExpressiveUri(Uri.parse("https://t.me/telegram/42"))
    check(tmeUser is ExpressiveIncomingAction.OpenUsername && tmeUser.username == "telegram" && tmeUser.anchorMessageId == 42)

    val privatePost = parseExpressiveUri(Uri.parse("https://t.me/c/987654/77"))
    check(privatePost is ExpressiveIncomingAction.OpenPrivateChannelPost && privatePost.channelId == 987654L && privatePost.anchorMessageId == 77)

    val invitePlus = parseExpressiveUri(Uri.parse("https://t.me/+AbCdEf123"))
    check(invitePlus is ExpressiveIncomingAction.JoinInviteHash && invitePlus.hash == "AbCdEf123")

    val tgResolve = parseExpressiveUri(Uri.parse("tg://resolve?domain=durov&post=9"))
    check(tgResolve is ExpressiveIncomingAction.OpenUsername && tgResolve.username == "durov" && tgResolve.anchorMessageId == 9)

    val tgOpenMsg = parseExpressiveUri(Uri.parse("tg://openmessage?user_id=777000&message_id=5"))
    check(tgOpenMsg is ExpressiveIncomingAction.OpenChatById && tgOpenMsg.dialogId == 777000L && tgOpenMsg.anchorMessageId == 5)

    val tgProxy = parseExpressiveUri(Uri.parse("tg://proxy?server=1.2.3.4&port=443&secret=dd001122"))
    check(tgProxy is ExpressiveIncomingAction.OpenSettings && tgProxy.proxyUri != null)
    val parsedProxy = parseExpressiveProxyUri((tgProxy as ExpressiveIncomingAction.OpenSettings).proxyUri!!)
    check(parsedProxy != null && parsedProxy.address == "1.2.3.4" && parsedProxy.port == 443 && parsedProxy.secret == "dd001122")

    check(parseExpressiveUri(Uri.parse("tg://settings")) is ExpressiveIncomingAction.OpenSettings)

    val sendShare = parseExpressiveIntent(
        Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "hello phase c")
        }
    )
    check(sendShare is ExpressiveIncomingAction.OpenShare && sendShare.pending.text == "hello phase c")

    for (activated in listOf(false, true)) for (locked in listOf(false, true))
        for (top in listOf(false, true)) for (visited in listOf(false, true)) {
            check(ExpressiveLauncher.shouldOpen(activated, locked, top, visited) == (activated && !locked && top && !visited))
        }

    report("all ExpressiveEntryIntent, ExpressiveIntentRouter URI/notification/share/history-flag, and guard checks passed")
}
