package org.telegram.debug

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import androidx.collection.LongSparseArray
import org.telegram.messenger.ExpressiveEntryIntent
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
    report("notification target, account reuse, grouped tap and pending route recreation")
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
        override fun isGlobalNotificationsEnabled(type: Int) = type != NotificationsController.TYPE_REACTIONS_STORIES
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
    } finally {
        runOnMainSync {
            center.removeObserver(observer, NotificationCenter.dialogsUnreadCounterChanged)
            center.removeObserver(controller, NotificationCenter.fileLoaded)
        }
    }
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
