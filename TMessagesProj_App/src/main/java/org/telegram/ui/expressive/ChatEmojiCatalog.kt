package org.telegram.ui.expressive

import android.graphics.Paint
import androidx.compose.ui.text.TextRange
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.telegram.messenger.EmojiData

/** One kind of emoji. [sign] stands for it in the row above them. */
internal class EmojiSection(val name: String, val sign: String, val emoji: List<String>)

/** In the order of the lists of the core. */
private val EMOJI_KINDS = listOf(
    ExMedia.smileysPeople to "😀", ExMedia.animalsNature to "🐻", ExMedia.foodDrink to "🍎", ExMedia.activities to "⚽",
    ExMedia.travelPlaces to "🚗", ExMedia.objects to "💡", ExMedia.symbols to "❤️", ExMedia.flags to "🏁"
)

/** All that the core knows, except what [drawable] refuses: the fonts of an older system would show a box in its place. */
internal fun emojiSections(drawable: (String) -> Boolean): List<EmojiSection> = EMOJI_KINDS.mapIndexed { index, (name, sign) ->
    EmojiSection(name, sign, EmojiData.dataColored[index].filter(drawable))
}.filter { it.emoji.isNotEmpty() }

internal object EmojiCatalog {
    /** Empty until they were loaded once. */
    @Volatile
    var sections: List<EmojiSection> = emptyList()
        private set

    /** Each of some thousand glyphs is looked up, so not on the main thread. */
    suspend fun load(): List<EmojiSection> = sections.ifEmpty {
        withContext(Dispatchers.Default) {
            val paint = Paint()
            emojiSections(paint::hasGlyph).map { EmojiSection(it.name, it.sign, it.emoji.map(RecentEmoji::inColour).distinct()) }
        }.also { sections = it }
    }
}

/** The invisible character that makes one emoji of several. */
private const val JOINER = 0x200D
private val MARKS = setOf(
    Character.NON_SPACING_MARK.toInt(), Character.ENCLOSING_MARK.toInt(), Character.COMBINING_SPACING_MARK.toInt()
)

/** An accent, the colour of a skin, the letters of a flag's name: nothing that stands on its own. */
private fun Int.belongsToPrevious(): Boolean =
    this in 0x200C..JOINER || this in 0x1F3FB..0x1F3FF || this in 0xE0020..0xE007F || Character.getType(this) in MARKS

private fun Int.isFlagLetter(): Boolean = this in 0x1F1E6..0x1F1FF

/** Where the character begins that ends at [end], with everything that is a part of it. */
internal fun characterStart(text: String, end: Int): Int {
    var start = end
    while (start > 0) {
        var point: Int
        do {
            point = text.codePointBefore(start)
            start -= Character.charCount(point)
        } while (start > 0 && point.belongsToPrevious())
        if (point.isFlagLetter()) {
            // Two letters make a flag, counted from the first one in the row.
            var before = start
            while (before > 0 && text.codePointBefore(before).isFlagLetter()) before -= 2
            return if ((start - before) % 4 == 2) start - 2 else start
        }
        if (start == 0 || text[start - 1].code != JOINER || point < 0x2190) return start
    }
    return start
}

/** What the delete key leaves: the text without what is selected, or else without the character before the cursor. */
internal fun deleteBefore(text: String, selection: TextRange): Pair<String, TextRange> {
    val range = clampTextRange(selection, text.length)
    val from = if (range.collapsed) characterStart(text, range.end) else range.min
    return text.removeRange(from, range.max) to TextRange(from)
}
