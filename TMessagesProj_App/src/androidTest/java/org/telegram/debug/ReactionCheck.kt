package org.telegram.debug

import org.telegram.ui.expressive.*

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Color
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.runtime.*
import kotlinx.coroutines.CompletableDeferred
import org.telegram.tgnet.TLRPC
import java.io.File
import java.util.Collections

/** Reactions on messages, stickers and albums: what a tap shows, to which message it goes and what happens if it is refused. Part of the "fixes" suite, fixtures only. */
internal fun ReadOnlyDialogsCheck.checkReactions(activity: Activity, folder: File, store: ChatDraftStore) {
    val image = File(folder, "reacted.png")
    Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).let { page -> page.eraseColor(Color.CYAN); image.outputStream().use { page.compress(Bitmap.CompressFormat.PNG, 100, it) }; page.recycle() }
    val picture = CachedMedia(MediaKind.Photo, "图片", file = image, image = image, width = 64, height = 64)
    val sticker = CachedMedia(MediaKind.Sticker, "贴纸 😀", file = image, image = image, isSticker = true, width = 64, height = 64)
    val sent = Collections.synchronizedList(ArrayList<Pair<Int, List<String>>>())
    val asked = Collections.synchronizedList(ArrayList<Int>())
    val pages = Collections.synchronizedList(ArrayList<String>())
    val opened = Collections.synchronizedList(ArrayList<Long>())
    var answer = CompletableDeferred<Unit>()
    /** Others have left [likes] on it. */
    fun row(id: Int, text: String, likes: Int = 0, media: CachedMedia? = null, group: Long = 0, mine: Boolean = false) = CachedMessage(
        id, text, 1_700_000_000 + id * 60, mine, true, source = TLRPC.TL_message().apply { this.id = id; message = text; grouped_id = group }, media = media,
        reactions = if (likes > 0) listOf(MessageReactionChip("👍", likes)) else emptyList()
    )
    var rows by mutableStateOf(listOf(row(10, "有人回应过", likes = 3)))
    val actions = ChatMessageActions(
        canReact = { true },
        setReactions = { message, reactions ->
            sent.add(message.id to reactions.map { it.emoji })
            answer.await()
            rows = rows.map { if (it.id == message.id) it.copy(reactions = withOwnReactions(it.reactions, reactions)) else it }
        },
        pollReactions = { asked.addAll(it.map(CachedMessage::id)) },
        reactionUsers = { _, offset ->
            pages.add(offset.orEmpty())
            ReactionUsers(listOf(ReactionUser(if (offset == null) 1 else 2, if (offset == null) "甲" else "乙", ReactionOption("👍"))), 2, next = "more")
        }
    )
    fun next(messages: List<CachedMessage>) {
        sent.clear()
        answer = CompletableDeferred()
        runOnMainSync { rows = messages }
    }
    show(activity) { CachedChatBody(ChatKey(DialogAccount(0, 101, 85), -9232), Result.success(rows), store, messageActions = actions, onOpenPeer = { id, _ -> opened.add(id) }, onRefresh = {}) }

    await("the reactions of others") { has("👍 3") }
    tap("👍 3")
    await("a pick shows before there is an answer") { has("👍 4") && sent.toList() == listOf(10 to listOf("👍")) }
    answer.completeExceptionally(ExpressiveRpcException(400, "REACTION_INVALID"))
    await("a refused one goes back and says why") { has("👍 3") && !has("👍 4") && has("这个会话不接受这个回应。") }
    await("the note leaves by itself") { !has("这个会话不接受这个回应。") }

    next(listOf(row(7, "", likes = 5, media = sticker)))
    await("a sticker has reactions") { has("👍 5") }
    tap("👍 5")
    await("joined on the sticker") { has("👍 6") && sent.toList() == listOf(7 to listOf("👍")) }
    answer.complete(Unit)
    settle()
    check(has("👍 6")) { "The reaction went away once it was taken" }
    check(nodes().first { it.isLongClickable }.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) { "The sticker cannot be held down" }
    await("held down, it is selected") { has("已选 1 条消息") }
    tapDescription("更多操作")
    await("the way to its menu") { hasPane("消息操作") }
    sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
    await("the menu is closed") { !hasPane("消息操作") && !has("已选 1 条消息") }

    // Telegram keeps those of an album on its first message.
    next(listOf(row(22, "", media = picture, group = 5), row(21, "相册", likes = 8, media = picture, group = 5)))
    await("an album has reactions") { has("👍 8") }
    tap("👍 8")
    await("joined on the album") { has("👍 9") && sent.toList() == listOf(21 to listOf("👍")) }
    answer.complete(Unit)
    next(listOf(row(22, "", media = picture, group = 5), row(21, "相册", media = picture, group = 5)))
    await("without reactions") { !has("👍 9") && has("相册") }
    tap("相册")
    await("the menu offers some") { hasPane("消息操作") && has("🎉") }
    tap("🎉")
    await("picked for the album") { has("🎉 1") && !hasPane("消息操作") && sent.toList() == listOf(21 to listOf("🎉")) }
    answer.complete(Unit)

    next(listOf(row(40, "看看是谁", likes = 2).apply { source!!.reactions = TLRPC.TL_messageReactions().apply { can_see_list = true } }))
    await("a message that tells who reacted") { has("👍 2") && has("看看是谁") }
    tap("看看是谁")
    await("the way to them") { has("查看回应的人") }
    tap("查看回应的人")
    await("everybody, page after page") { has("回应的人（2）") && has("甲") && has("乙") && !hasDescription("正在加载") }
    check(pages.toList() == listOf("", "more")) { "Asked for the pages $pages" }
    keepShot("reaction-users")
    tap("乙")
    await("one of them leads to their profile") { opened.toList() == listOf(2L) && !has("乙") && !hasPane("消息操作") }

    asked.clear()
    next(listOf(row(32, "自己的", mine = true), row(31, "别人的")))
    await("asks how those of others stand") { 31 in asked }
    check(32 !in asked) { "Asked for an own message, which Telegram reports by itself" }
}
