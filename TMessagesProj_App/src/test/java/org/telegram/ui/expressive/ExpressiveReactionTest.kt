package org.telegram.ui.expressive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.telegram.tgnet.TLRPC

/** Which reactions are offered, how a pick shows before Telegram has it, and when an answer changes anything. */
class ExpressiveReactionTest {
    private val like = ReactionOption("👍")
    private val fire = ReactionOption("🔥")
    private val party = ReactionOption("🎉")

    private fun count(reaction: TLRPC.Reaction, number: Int, order: Int? = null) = TLRPC.TL_reactionCount().apply {
        this.reaction = reaction; count = number
        if (order != null) { chosen = true; chosen_order = order; flags = 1 }
    }
    private fun reactions(vararg rows: TLRPC.TL_reactionCount, min: Boolean = false) = TLRPC.TL_messageReactions().apply {
        results.addAll(rows); this.min = min
    }

    @Test
    fun menuOffersWhatTheChatAllows() {
        assertEquals(listOf(fire, like), quickReactions(allowed = listOf(like, fire), favorites = listOf(party, fire)))
        val row = CachedMessage(1, "", 0, false, true, reactions = listOf(MessageReactionChip("👍", 2), MessageReactionChip(PAID_REACTION, 9, paid = true)))
        assertEquals(listOf(like, fire), reactionChoices(listOf(like, fire), row, maxDifferent = 2))
        assertEquals(listOf(like), reactionChoices(listOf(like, fire), row, maxDifferent = 1))
    }

    @Test
    fun pickShowsBeforeTelegramHasIt() {
        val chips = listOf(MessageReactionChip("👍", 3, chosen = true), MessageReactionChip("🔥", 1), MessageReactionChip(PAID_REACTION, 9, paid = true))
        assertEquals(
            listOf(MessageReactionChip("👍", 2), MessageReactionChip("🔥", 2, chosen = true), chips[2]),
            withOwnReactions(chips, listOf(fire))
        )
        assertEquals(chips + MessageReactionChip("🎉", 1, chosen = true), withOwnReactions(chips, listOf(like, party)))
        assertEquals(emptyList<MessageReactionChip>(), withOwnReactions(listOf(MessageReactionChip("👍", 1, chosen = true)), emptyList()))
    }

    @Test
    fun onlyAnotherStateIsAChange() {
        val old = reactions(count(like.toTl(), 3, order = 1), count(fire.toTl(), 1))
        assertFalse(reactionsChanged(old, reactions(count(like.toTl(), 3, order = 1), count(fire.toTl(), 1))))
        assertTrue(reactionsChanged(old, reactions(count(like.toTl(), 4, order = 1), count(fire.toTl(), 1))))
        assertTrue(reactionsChanged(old, reactions(count(like.toTl(), 3), count(fire.toTl(), 1))))
        // A min answer does not know the own ones.
        assertFalse(reactionsChanged(old, reactions(count(like.toTl(), 3), count(fire.toTl(), 1), min = true)))
        assertTrue(reactionsChanged(null, reactions(count(like.toTl(), 1))))
    }

    @Test
    fun heartIsTheSameWithAndWithoutItsSelector() {
        val heart = Char(0x2764).toString()
        val fromServer = ReactionOption.fromTl(TLRPC.TL_reactionEmoji().apply { emoticon = heart })
        assertEquals(fromServer, ReactionOption.fromTl(TLRPC.TL_reactionEmoji().apply { emoticon = heart + Char(0xFE0F) }))
        assertTrue(fromServer in DEFAULT_QUICK_REACTIONS)
        assertEquals(heart + Char(0xFE0F), fromServer?.label)
    }

    @Test
    fun starsAreShownButAreNotAnOwnReaction() {
        val message = TLRPC.TL_message().apply { reactions = reactions(count(TLRPC.TL_reactionPaid(), 5, order = 1), count(like.toTl(), 2, order = 2)) }
        val chips = extractReactions(message)
        assertEquals(listOf(MessageReactionChip(PAID_REACTION, 5, chosen = true, paid = true), MessageReactionChip("👍", 2, chosen = true)), chips)
        assertEquals(listOf(like), ownReactions(CachedMessage(1, "", 0, false, true, source = message, reactions = chips)))
    }
}
