package org.telegram.ui.expressive

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the pages share since 2026-12-23. */
class ExpressivePartsTest {
    @Test
    fun waiting_isToldInAUnitThatFits() {
        assertEquals("1 秒", waitText(1))
        assertEquals("99 秒", waitText(99))
        assertEquals("a wait must not be told too short", "2 分钟", waitText(100))
        assertEquals("59 分钟", waitText(59 * 60))
        assertEquals("2 小时", waitText(100 * 60))
        assertEquals("24 小时", waitText(86_213))
        assertEquals("2 天", waitText(48 * 3600))
        assertEquals("操作过于频繁，请 24 小时后再试。", tooOftenText(86_213))
    }

    @Test
    fun waiting_isReadFromWhatTheServerSays() {
        assertEquals(86_213, waitAskedFor("FLOOD_WAIT_86213"))
        assertEquals(30, waitAskedFor("SLOWMODE_WAIT_30"))
        assertEquals(12, waitAskedFor("FLOOD_PREMIUM_WAIT_12"))
        assertNull(waitAskedFor("FLOOD_WAIT_X"))
        assertNull(waitAskedFor("PEER_FLOOD"))
        assertEquals("操作过于频繁，请 2 分钟后再试。", formatExpressiveRpcError(ExpressiveRpcException(420, "FLOOD_WAIT_100"), "没有成功"))
    }

    @Test
    fun failures_areToldInWords() {
        assertEquals("名称不能为空。", failureText(IllegalStateException("名称不能为空。"), "没有保存"))
        assertEquals("操作过于频繁，请 2 分钟后再试。", failureText(ExpressiveRpcException(420, "FLOOD_WAIT_100"), "没有保存"))
        for (error in listOf(IllegalArgumentException("Failed to find configured root"), IllegalStateException(), java.io.FileNotFoundException("/data/a: open failed"))) {
            assertEquals("what the system says is not for the reader", "没有保存，请重试。（${error.javaClass.simpleName}）", failureText(error, "没有保存"))
        }
    }

    @Test
    fun ownBubble_canBeReadWhateverItsColour() {
        // As a phone with a vivid wallpaper has it: the bubble and the accent are hardly apart.
        val vivid = ExpressiveLightColors.copy(primary = Color(0xFF6B3FD4), primaryContainer = Color(0xFF8559F0), onPrimaryContainer = Color.White)
        for (scheme in listOf(ExpressiveLightColors, ExpressiveDarkColors, vivid)) {
            val papers = listOf(scheme.primaryContainer) + BubbleColorChoice.entries.flatMap { listOfNotNull(it.paper(dark = false), it.paper(dark = true)) }
            for (paper in papers) {
                val colors = bubbleColors(scheme, paper)
                assertTrue("words on $paper", contrast(colors.ink, paper) >= 4.5f)
                assertTrue("links on $paper", contrast(colors.scheme.primary, paper) >= 4.5f)
                assertTrue("a button on $paper", contrast(colors.scheme.onPrimary, colors.scheme.primary) >= 4.5f)
                assertTrue("what failed on $paper", contrast(colors.scheme.error, paper) >= 4.5f)
                assertTrue("a chosen answer on $paper", contrast(colors.scheme.primaryContainer, paper) >= 4.5f)
                assertTrue("the words of a chosen answer on $paper", contrast(colors.scheme.onPrimaryContainer, colors.scheme.primaryContainer) >= 4.5f)
            }
        }
        val usual = bubbleColors(ExpressiveLightColors, ExpressiveLightColors.primaryContainer)
        assertEquals("the accent stays where it can be read", ExpressiveLightColors.primary, usual.scheme.primary)
        assertEquals(ExpressiveLightColors.onPrimaryContainer, usual.ink)
    }

    @Test
    fun ownBubble_saysWhenItWasSentSoThatItCanBeRead() {
        for ((scheme, dark) in listOf(ExpressiveLightColors to false, ExpressiveDarkColors to true)) for (choice in BubbleColorChoice.entries) {
            val colors = bubbleColors(scheme, choice.paper(dark) ?: scheme.primaryContainer)
            assertTrue("$choice, dark $dark", contrast(colors.ink.copy(alpha = SIDE_INK).compositeOver(colors.paper), colors.paper) >= 4.5f)
        }
    }

    @Test
    fun containers_takeTheAccentWhateverTheSystemGives() {
        // What Android has as long as it does not mix the colours of its wallpaper.
        val day = ExpressiveLightColors.copy(
            primary = Color(0xFF2A4174), primaryContainer = Color(0xFF5E73A9), onPrimaryContainer = Color.White,
            secondaryContainer = Color(0xFF6E7488), onSecondaryContainer = Color.White, tertiaryContainer = Color(0xFF8A6A89), onTertiaryContainer = Color.White,
            errorContainer = Color(0xFFDA342E), onErrorContainer = Color.White
        )
        val night = ExpressiveDarkColors.copy(
            primary = Color(0xFFB7CAFF), primaryContainer = Color(0xFF7A90C8), onPrimaryContainer = Color.Black,
            secondaryContainer = Color(0xFF8A90A5), onSecondaryContainer = Color.Black, tertiaryContainer = Color(0xFFA886A6), onTertiaryContainer = Color.Black,
            errorContainer = Color(0xFFFF5449), onErrorContainer = Color.Black
        )
        for ((given, usual) in listOf(day to ExpressiveLightColors, night to ExpressiveDarkColors)) {
            val scheme = given.withReadableContainers(usual)
            assertEquals("the accent stays that of the system", given.primary, scheme.primary)
            for ((ground, ink) in listOf(
                scheme.primaryContainer to scheme.onPrimaryContainer, scheme.secondaryContainer to scheme.onSecondaryContainer,
                scheme.tertiaryContainer to scheme.onTertiaryContainer, scheme.errorContainer to scheme.onErrorContainer
            )) {
                assertTrue("a button on $ground", contrast(scheme.primary, ground) >= 4.5f)
                assertTrue("words on $ground", contrast(ink, ground) >= 4.5f)
            }
        }
        for (usual in listOf(ExpressiveLightColors, ExpressiveDarkColors)) assertSame("nothing to change", usual, usual.withReadableContainers(day))
    }

    @Test
    fun ownBubble_keepsItsColourInTheDark() {
        assertNull(BubbleColorChoice.Theme.paper(dark = true))
        for (dark in listOf(false, true)) {
            fun paper(choice: BubbleColorChoice) = checkNotNull(choice.paper(dark))
            with(paper(BubbleColorChoice.Blue)) { assertTrue("blue, dark $dark", blue > green && green > red) }
            with(paper(BubbleColorChoice.Green)) { assertTrue("green, dark $dark", green > red && green > blue) }
            with(paper(BubbleColorChoice.Purple)) { assertTrue("purple, dark $dark", blue > red && red > green) }
            with(paper(BubbleColorChoice.Orange)) { assertTrue("orange, dark $dark", red > green && green > blue) }
            with(paper(BubbleColorChoice.Pink)) { assertTrue("pink, dark $dark", red > blue && blue > green) }
        }
    }

    @Test
    fun picture_isWideEnoughForManyWords() {
        assertEquals(PictureRoom.Alone, PictureRoom.above(0))
        assertEquals(PictureRoom.FewWords, PictureRoom.above(60))
        assertEquals(PictureRoom.ManyWords, PictureRoom.above(61))
        val upright = PictureRoom.ManyWords.run { leastWidth / leastRatio }
        assertTrue("$upright is too high for a tablet that lies", upright <= 400.dp)
    }

    @Test
    fun savedPictures_haveNamesOfTheirOwn() {
        fun photo(id: Int, date: Int) = CachedMessage(id, "", date, mine = false, replyable = true, media = CachedMedia(MediaKind.Photo, "图片", ""))
        val names = listOf(photo(7, 1_700_000_000), photo(8, 1_700_000_000), photo(7, 1_700_000_001)).map(::exportName)
        assertTrue(names[0], Regex("Telegram_\\d{8}_\\d{6}_7").matches(names[0]))
        assertNotEquals(names[0], names[1])
        assertNotEquals(names[0], names[2])
    }
}
