package org.telegram.debug

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import org.telegram.messenger.ExpressiveEntryIntent
import org.telegram.messenger.R
import org.telegram.ui.expressive.ExpressiveActivity
import org.telegram.ui.expressive.ExpressiveIncomingAction
import org.telegram.ui.expressive.ExpressiveLauncher
import org.telegram.ui.expressive.parseExpressiveIntent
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
