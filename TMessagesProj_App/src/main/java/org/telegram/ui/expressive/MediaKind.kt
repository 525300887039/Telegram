package org.telegram.ui.expressive

/**
 * Kind of a message's media or of a draft attachment. Code branches on these values, never on the Chinese
 * text. [label] is the user-visible name and also the persisted form (draft attachment JSON and the
 * "expressive_media_kind" message param), so a label must not change without migrating stored drafts.
 */
internal enum class MediaKind(val label: String) {
    Photo(ExChat.photo), Video(ExChat.video), Document(ExChat.file), Voice(ExMedia.voiceMessage), Audio(ExMedia.audio), Sticker(ExMedia.sticker), Gif("GIF"),
    Contact(Ex.tabContacts), Location(ExChat.location), WebPage(ExMedia.webpage), Dice(ExMedia.animatedEmoji), Poll(ExChat.poll), Story(ExMedia.story),
    Giveaway(ExMedia.giveaway), GiveawayResults(ExMedia.giveawayResults), PaidMedia(ExMedia.paidContent), Game(ExMedia.game), Invoice(ExMedia.invoice),
    Todo(ExMedia.checklist), Expired(ExMedia.timedMedia);

    /** String templates keep showing the label, as they did when kinds were plain strings. */
    override fun toString(): String = label

    companion object {
        fun fromLabel(label: String?): MediaKind? = entries.firstOrNull { it.label == label }
    }
}
