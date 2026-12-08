package org.telegram.ui.expressive

/**
 * Kind of a message's media or of a draft attachment. Code branches on these values, never on the Chinese
 * text. [label] is the user-visible name and also the persisted form (draft attachment JSON and the
 * "expressive_media_kind" message param), so a label must not change without migrating stored drafts.
 */
internal enum class MediaKind(val label: String) {
    Photo("图片"), Video("视频"), Document("文件"), Voice("语音"), Audio("音频"), Sticker("贴纸"), Gif("GIF"),
    Contact("联系人"), Location("位置"), WebPage("网页"), Dice("动态表情"), Poll("投票"), Story("故事"),
    Giveaway("抽奖"), GiveawayResults("抽奖结果"), PaidMedia("付费内容"), Game("小游戏"), Invoice("账单"),
    Todo("待办清单"), Expired("限时媒体");

    /** String templates keep showing the label, as they did when kinds were plain strings. */
    override fun toString(): String = label

    companion object {
        fun fromLabel(label: String?): MediaKind? = entries.firstOrNull { it.label == label }
    }
}
