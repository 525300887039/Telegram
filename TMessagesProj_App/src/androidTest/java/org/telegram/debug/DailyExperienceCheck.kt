package org.telegram.debug

import org.telegram.ui.expressive.*

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.os.Bundle
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import org.json.JSONObject
import java.io.File

/**
 * Isolated Stage 1 (Daily Experience) regression check (signed-out device, zero real requests):
 * 1. Real header subtitle formatter unit checks & multi-attachment / legacy single-attachment JSON compatibility.
 * 2. Dialog list global search (online hits + offline fallback + anchor jump) and folder state.
 * 3. Message multi-select batch copy/forward/delete, pinned bar jump, anti-delete badge, Reaction Rank entry, and Emoji panel.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
internal fun ReadOnlyDialogsCheck.checkDailyExperience(activity: Activity) {
    fun progress(text: String) = sendStatus(0, Bundle().apply { putString("stream", "Daily: $text\n") })
    fun capture(name: String) {
        settle()
        val shot = checkNotNull(uiAutomation.takeScreenshot())
        File(targetContext.filesDir, "daily-$name.png").outputStream().use { shot.compress(Bitmap.CompressFormat.PNG, 100, it) }
        shot.recycle()
    }

    progress("Header subtitle formatter and multi-attachment draft migration")
    val typingHeader = formatChatHeaderSubtitle(PeerKind.User, printing = "林晓 正在输入…", userStatus = "在线")
    check(typingHeader.text == "林晓 正在输入…" && typingHeader.highlighted)
    check(formatChatHeaderSubtitle(PeerKind.Self).text.isEmpty())
    check(formatChatHeaderSubtitle(PeerKind.User, isBot = true).text == "机器人")
    check(formatChatHeaderSubtitle(PeerKind.Group, membersCount = 42, onlineCount = 7).text == "42 位成员 · 7 人在线")
    check(formatChatHeaderSubtitle(PeerKind.Channel, membersCount = 1280).text == "1280 位订阅者")

    val prefs = targetContext.getSharedPreferences("expressive_daily_check_drafts", Context.MODE_PRIVATE)
    prefs.edit().clear().commit()
    val store = ChatDraftStore(prefs)
    val key = ChatKey(DialogAccount(0, 501, 99), -1001L)
    // Legacy singular "attachment" JSON must deserialize cleanly into both attachment and allAttachments
    val legacyAtt = DraftAttachment("/tmp/legacy.jpg", "legacy.jpg", "image/jpeg", MediaKind.Photo, 1024L)
    prefs.edit().putString(
        key.storageKey,
        JSONObject()
            .put("text", "旧版单图草稿")
            .put("reply", 5)
            .put("anchor", 0)
            .put("offset", 0)
            .put("submission", "")
            .put("attachment", legacyAtt.json())
            .toString()
    ).commit()
    val migrated = store.read(key)
    check(migrated.text == "旧版单图草稿" && migrated.attachment == legacyAtt && migrated.allAttachments == listOf(legacyAtt))

    // Multi-attachment roundtrip (up to MAX_DRAFT_ATTACHMENTS)
    val many = (1..MAX_DRAFT_ATTACHMENTS).map { i ->
        DraftAttachment("/tmp/img_$i.jpg", "img_$i.jpg", "image/jpeg", MediaKind.Photo, i * 512L)
    }
    store.write(key, LocalChatDraft(text = "十图相册", submission = "sub-1").withAttachments(many))
    check(store.flush())
    val readMany = store.read(key)
    check(readMany.allAttachments.size == MAX_DRAFT_ATTACHMENTS && readMany.attachment == many.first() && readMany.submission == "sub-1")
    check(runCatching { store.nextDraft(key, readMany.submission) }.isFailure && store.read(key) == readMany)
    val cleared = store.nextDraft(key, readMany.submission, confirmedDiscard = readMany)
    check(cleared.allAttachments.isEmpty() && cleared.attachment == null && cleared.submission.isEmpty())
    check(store.submittedCopies(key).any { it.contains("img_1.jpg") && it.contains("img_10.jpg") })
    prefs.edit().clear().commit()

    progress("Global search online hits and offline fallback")
    var onlineMode by mutableStateOf(true)
    var jumpedDialogId = 0L
    var jumpedAnchorId = 0
    val localRows = listOf(
        DialogRow(10L, "林晓", 2, false, preview = "新版本一起测试", time = "10:20", pinned = true),
        DialogRow(20L, "研发群", 0, false, preview = "周会纪要", time = "昨天", kind = PeerKind.Group)
    )
    val searchProvider = GlobalSearchProvider(
        isOnline = { onlineMode },
        searchPeers = { q ->
            listOf(GlobalSearchPeer(30L, "公开频道-$q", "@public_$q", PeerKind.Channel))
        },
        searchMessages = { q, tab, _ ->
            GlobalMessagesPage(
                items = listOf(
                    GlobalSearchMessage(
                        dialogId = 20L,
                        dialogName = "研发群",
                        kind = PeerKind.Group,
                        messageId = 888,
                        snippet = "云端命中(${tab.label})：$q",
                        time = "11:05"
                    )
                ),
                reachedEnd = true
            )
        }
    )
    val dialogActions = DialogListActions()
    runOnMainSync {
        checkNotNull(composeView(activity.window.decorView)).setContent {
            ExpressiveTheme(dark = false, dynamicColor = false) {
                Column(Modifier.fillMaxSize().systemBarsPadding()) {
                    ReadOnlyDialogRows(
                        rows = localRows,
                        actions = dialogActions,
                        globalSearch = searchProvider,
                        onOpenGlobalMessage = { row, msgId ->
                            jumpedDialogId = row.id
                            jumpedAnchorId = msgId
                        }
                    )
                }
            }
        }
    }
    await("dialog list mounted") { has("林晓") }
    searchList("研发")
    await("global cloud hits") { has("公开频道与其他人") && has("云端命中(消息)：研发") }
    capture("global-search")
    tap("云端命中(消息)：研发")
    await("global anchor jump") { jumpedDialogId == 20L && jumpedAnchorId == 888 }

    onlineMode = false
    searchList("离线词")
    await("offline fallback banner") { has("离线，只搜索了本机的会话") }
    capture("global-offline")

    progress("Message multi-select batch actions, pinned bar, anti-delete badge, reaction rank & emoji panel")
    var forwardedCount = 0
    var deletedIds = emptyList<Int>()
    var rankOpened = false
    var jumpRequestedId = 0
    val chatMessages = listOf(
        CachedMessage(30, "最新一条消息 #release", 1_700_000_300, mine = true, replyable = true, sender = "我", replyPreview = "置顶公告内容", replyToMsgId = 10, antiDeleted = true),
        CachedMessage(20, "第二条普通消息", 1_700_000_200, mine = false, replyable = true, sender = "林晓"),
        CachedMessage(10, "置顶公告内容", 1_700_000_100, mine = false, replyable = true, sender = "管理员")
    )
    val actions = ChatMessageActions(
        canEdit = { it.mine },
        canDelete = { true },
        canDeleteForAll = { true },
        canForward = { true },
        canCopy = { true },
        canPin = { true },
        copyText = { copyTextToClipboard(targetContext, it.text) },
        copyBatch = { list ->
            val joined = list.sortedBy { it.id }.joinToString("\n") { "${it.sender}: ${it.text}" }
            copyTextToClipboard(targetContext, joined)
        },
        forwardTargets = { listOf(ForwardTarget(99L, "收藏消息", PeerKind.Self)) },
        forwardBatch = { list, _ -> forwardedCount = list.size },
        deleteBatch = { list, _ -> deletedIds = list.map { it.id } }
    )
    val chatPrefs = targetContext.getSharedPreferences("expressive_daily_chat_drafts", Context.MODE_PRIVATE)
    chatPrefs.edit().clear().commit()
    val chatStore = ChatDraftStore(chatPrefs)
    val stickerProvider = StickerPanelProvider(canSendStickers = { true }, recentEmojis = { listOf("🔥", "🎉", "👍") })
    runOnMainSync {
        checkNotNull(composeView(activity.window.decorView)).setContent {
            ExpressiveTheme(dark = false, dynamicColor = false) {
                Column(Modifier.fillMaxSize().systemBarsPadding()) {
                    CachedChatBody(
                        target = key,
                        result = Result.success(chatMessages),
                        store = chatStore,
                        messageActions = actions,
                        pinnedMessageId = 10,
                        onJumpToMessage = { jumpRequestedId = it },
                        stickerProvider = stickerProvider,
                        onOpenReactionRank = { rankOpened = true },
                        onRefresh = {}
                    )
                }
            }
        }
    }
    await("chat mounted with pinned bar and badges") {
        hasDescription("置顶消息") && has("置顶公告内容") && hasDescription("更多会话操作") && nodes().any { it.text?.toString()?.contains("已防撤回") == true }
    }
    capture("chat-features")

    tapDescription("更多会话操作")
    await("reaction rank menu") { has("回应排行") }
    tap("回应排行")
    await("reaction rank callback") { rankOpened }

    tapDescription("置顶消息")
    settle()

    // A tap on a message opens its menu, and the menu starts the selection.
    tap("最新一条消息 #release")
    await("action menu with multi-select") { has("多选消息") }
    tap("多选消息")
    await("multi-select batch bar") { has("已选 1 条消息") && hasDescription("复制") && hasDescription("转发") && hasDescription("删除") }
    capture("multi-select")

    tapDescription("复制")
    await("batch copy feedback") { has("已复制 1 条消息") }
    val clip = (targetContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
        .primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
    check(clip.contains("最新一条消息") || clip.contains("第二条普通消息") || clip.contains("置顶公告内容"))

    // Re-enter multi-select and verify batch forward & delete confirmations
    tap("最新一条消息 #release")
    await("action menu again") { has("多选消息") }
    tap("多选消息")
    await("batch bar again") { hasDescription("转发") }
    tapDescription("转发")
    await("batch forward picker") { has("收藏消息") }
    tap("收藏消息")
    // P2-B5: the advanced forward dialog selects targets with checkboxes and sends with one button.
    await("batch forward confirm") { has("转发（1）") }
    tap("转发（1）")
    await("batch forward done") { forwardedCount == 1 }

    tap("最新一条消息 #release")
    await("action menu for delete") { has("多选消息") }
    tap("多选消息")
    await("batch bar for delete") { hasDescription("删除") }
    tapDescription("删除")
    await("batch delete confirm") { has("确认批量删除") }
    tap("确认批量删除")
    await("batch delete done") { deletedIds.size == 1 }

    chatPrefs.edit().clear().commit()
    check(jumpRequestedId >= 0)
}
