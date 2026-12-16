package org.telegram.ui.expressive

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.telegram.messenger.DialogObject
import org.telegram.messenger.MessageObject
import org.telegram.messenger.NotificationCenter
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_iv
import kotlin.math.abs

/** Photos, the viewer, link previews and messages made of blocks. */
class ExpressivePictureTest {
    private fun size(side: Int, height: Int = side * 3 / 4, type: String = "x") = TLRPC.TL_photoSize().apply {
        this.type = type; w = side; h = height; size = side * 100
        location = TLRPC.TL_fileLocationToBeDeprecated().apply { volume_id = -side.toLong(); local_id = type[0].code }
    }
    private fun stripped(vararg head: Byte) = TLRPC.TL_photoStrippedSize().apply { type = "i"; bytes = head + ByteArray(20); location = TLRPC.TL_fileLocationToBeDeprecated() }

    @Test
    fun picturesAreReadAsSharpAsAskedFor() {
        assertEquals(PictureScale(1, 1024), pictureScale(1280, 960, 1024)) // Halving alone gave 640.
        assertEquals(PictureScale(2, 1024), pictureScale(2560, 1440, 1024))
        assertEquals(PictureScale(1, 2560), pictureScale(2560, 1440, 2560))
        assertEquals("never larger than it is", PictureScale(1, 800), pictureScale(800, 600, 1024))
        // A tall screenshot keeps the width that one of 2.5 to 1 would have.
        val tall = pictureScale(1080, 8640, 1024)
        assertEquals(2, tall.sample)
        assertEquals(1024 / 2.5, tall.side / 8.0, 1.0)
        assertEquals("but fits into a texture", 4096, pictureScale(1000, 20000, 1024).side)
    }

    @Test
    fun hugePicturesAreReadInPart() {
        assertEquals(PictureScale(4, 2560), pictureScale(12000, 9000, 2560))
        // 25 million pixels at once are too many, so this one is a little less sharp than asked for.
        assertEquals(PictureScale(2, 2500), pictureScale(5000, 5000, 2560))
        for ((w, h) in listOf(12000 to 9000, 5000 to 5000, 30000 to 2000, 4000 to 3000, 1 to 9000, 9000 to 1)) for (wanted in listOf(160, 1024, 2560)) {
            val (sample, side) = pictureScale(w, h, wanted)
            assertTrue("$w x $h for $wanted", w.toLong() / sample * (h / sample) <= 16_000_000 && side in 1..maxOf(w, h) / sample)
        }
    }

    @Test
    fun picturesHaveTheirPlaceBeforeTheyAreHere() {
        assertEquals(1280f / 720, pictureRatio(1280, 720)!!, 0.001f)
        assertEquals(0.5f, pictureRatio(1080, 8640)!!, 0f)
        assertEquals(3f, pictureRatio(4000, 500)!!, 0f)
        assertNull(pictureRatio(0, 720))
    }

    @Test
    fun theTinyPictureComesFromTheMessage() {
        val strip = stripped(1, 30, 40)
        assertSame(strip.bytes, inlinePreview(listOf(size(320), strip, size(1280))))
        val file = TLRPC.TL_photoCachedSize().apply { bytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0, 0, 1) }
        assertSame(file.bytes, inlinePreview(listOf(file)))
        assertNull(inlinePreview(listOf(size(320), TLRPC.TL_photoStrippedSize())))
        assertNull(inlinePreview(null))
    }

    @Test
    fun whatIsAPicture() {
        assertTrue(CachedMedia(MediaKind.Photo, "").let { it.isPicture && it.transferOnPicture })
        assertTrue(CachedMedia(MediaKind.Video, "").isPicture)
        assertFalse(CachedMedia(MediaKind.Video, "", isRound = true).isPicture)
        assertTrue("sent as a file, not here yet", CachedMedia(MediaKind.Document, "", pictureFile = true).isPicture)
        assertFalse(CachedMedia(MediaKind.Document, "").isPicture)
        assertFalse("has to be loaded on purpose", CachedMedia(MediaKind.Photo, "", secretTtlSeconds = 5).transferOnPicture)
        assertTrue(CachedMedia(MediaKind.Gif, "", isGif = true).transferOnPicture)
    }

    // ---- The viewer ----
    private val page = Size(1000f, 2000f)
    private fun near(expected: Offset, actual: Offset) = assertTrue("$expected, not $actual", (expected - actual).getDistance() < 0.5f)

    @Test
    fun zoomKeepsThePointUnderTheFingers() {
        val zoom = PictureZoom().apply { fit(page, 1000, 2000) }
        val finger = Offset(800f, 500f)
        zoom.zoomTo(2f, finger)
        near(Offset(-300f, 500f), zoom.offset)
        // The same point of the picture, before and after.
        fun under(scale: Float, offset: Offset) = (finger - Offset(500f, 1000f) - offset) / scale
        val before = under(zoom.scale, zoom.offset)
        zoom.zoomTo(3f, finger)
        near(before, under(zoom.scale, zoom.offset))
    }

    @Test
    fun aZoomedPictureStaysOnThePage() {
        // 4 to 3 on a tall page: 1000 x 750, with room above and below.
        val zoom = PictureZoom().apply { fit(page, 1280, 960) }
        zoom.zoomTo(2f)
        zoom.move(Offset(5000f, 5000f))
        near(Offset(500f, 0f), zoom.offset) // 2000 x 1500 still leaves room there.
        zoom.zoomTo(4f)
        zoom.move(Offset(-9000f, -9000f))
        near(Offset(-1500f, -500f), zoom.offset)
        zoom.zoomTo(0.2f)
        assertEquals(1f, zoom.scale, 0f)
        near(Offset.Zero, zoom.offset)
    }

    @Test
    fun aDoubleTapMakesALongScreenshotReadable() {
        val zoom = PictureZoom().apply { fit(page, 1080, 8640) }
        zoom.toggle(Offset(500f, 0f))
        assertEquals("as wide as the page", 4f, zoom.scale, 0.01f)
        near(Offset(0f, 3000f), zoom.offset) // Its beginning, where it was tapped.
        zoom.zoomTo(99f)
        assertEquals(8f, zoom.scale, 0.01f)
        zoom.toggle(Offset.Zero)
        assertEquals(1f, zoom.scale, 0f)
        near(Offset.Zero, zoom.offset)
        val photo = PictureZoom().apply { fit(page, 1000, 1900) }
        photo.toggle(Offset(500f, 1000f))
        assertEquals(2.5f, photo.scale, 0.01f)
    }

    // ---- Link previews ----
    private fun link(type: String = "", media: TLRPC.TL_messageMediaWebPage.() -> Unit = {}, page: TLRPC.WebPage.() -> Unit = {}) =
        TLRPC.TL_messageMediaWebPage().apply {
            webpage = TLRPC.TL_webPage().apply { this.type = type; url = "https://example.com"; page() }
            media()
        }
    private fun photo() = TLRPC.TL_photo().apply { id = 9; sizes = arrayListOf(stripped(1), size(320, type = "m"), size(800), size(1280, type = "y"), size(2560, type = "w")) }
    private fun TLRPC.TL_messageMediaWebPage.picture() = linkPictureSize(this, webpage)?.w

    @Test
    fun aLinkPictureIsAsLargeAsItIsShown() {
        assertEquals(320, link("article") { photo = photo() }.picture())
        assertEquals(1280, link("photo") { photo = photo() }.picture())
        assertEquals(1280, link("article", { force_large_media = true }) { photo = photo() }.picture())
        assertEquals(320, link("photo", { force_small_media = true }) { photo = photo() }.picture())
        assertEquals(320, link("document") { document = TLRPC.TL_document().apply { thumbs = arrayListOf(size(90), size(320)) } }.picture())
        assertNull(link("article").picture())
    }

    @Test
    fun aLinkPreviewNeedsSomethingToShow() {
        fun preview(media: TLRPC.TL_messageMediaWebPage) = linkPreview(media, media.webpage, 0)
        val known = preview(link("article") { site_name = "Example"; title = "Title"; description = " Words " })!!
        assertEquals(listOf("Example", "Title", "Words"), listOf(known.site, known.title, known.detail))
        assertNull(known.link)
        val siteOnly = preview(link { site_name = "Example" })!!
        assertEquals("not said twice", listOf("", "Example"), listOf(siteOnly.site, siteOnly.title))
        assertNull(preview(link()))
        assertNull(preview(TLRPC.TL_messageMediaWebPage().apply { webpage = TLRPC.TL_webPagePending() }))
        assertNull(preview(TLRPC.TL_messageMediaWebPage().apply { webpage = TLRPC.TL_webPageEmpty() }))
    }

    @Test
    fun aChatNoticesThatItsLinkPreviewCame() {
        fun message(peer: Long) = TLRPC.TL_message().apply { dialog_id = peer }
        fun event(vararg peers: Long) = classifyChatEvent(NotificationCenter.didReceivedWebpages, arrayOf(ArrayList(peers.map(::message))), 7L)
        assertEquals(ChatEventKind.Reload, event(5, 7))
        assertEquals(ChatEventKind.Ignore, event(5))
        assertTrue(NotificationCenter.didReceivedWebpages in CHAT_OBSERVED_EVENTS.toList())
    }

    // ---- Secret chats ----
    @Test
    fun filesOfSecretChatsCanBeLoaded() {
        val secret = DialogObject.makeEncryptedDialogId(77)
        fun source(dialog: Long, state: Int = MessageObject.MESSAGE_SEND_STATE_SENT) = TLRPC.TL_message().apply {
            id = -210000; dialog_id = dialog; send_state = state
            media = TLRPC.TL_messageMediaPhoto().apply { photo = TLRPC.TL_photo().apply { sizes = arrayListOf(size(1280)) } }
        }
        fun offered(message: TLRPC.Message) = downloadAttachment(CachedMessage(message.id, "", 1, false, true, source = message))
        assertNotNull(offered(source(secret)))
        assertNull("still on its way out", offered(source(secret, MessageObject.MESSAGE_SEND_STATE_SENDING)))
        assertNull("no such message on the server", offered(source(42)))
    }

    // ---- Messages made of blocks ----
    private fun plain(text: String) = TL_iv.textPlain().apply { this.text = text }
    private fun bold(text: String) = TL_iv.textBold().apply { this.text = plain(text) }
    private fun paragraph(vararg parts: TL_iv.RichText) = TL_iv.pageBlockParagraph().apply { text = TL_iv.textConcat().apply { texts = arrayListOf(*parts) } }
    private fun rich(vararg blocks: TL_iv.PageBlock) = RichMessageText(TL_iv.RichMessage().apply { this.blocks = arrayListOf(*blocks) })
    private inline fun <reified T : TLRPC.MessageEntity> RichMessageText.marked() = entities.filterIsInstance<T>().map { text.substring(it.offset, it.offset + it.length) }

    @Test
    fun blocksBecomeText() {
        val message = rich(
            TL_iv.pageBlockHeading1().apply { text = plain("Heading") },
            paragraph(plain("Some "), bold("bold"), plain(" words")),
            TL_iv.pageBlockList().apply {
                items = arrayListOf(
                    TL_iv.TL_pageListItemText().apply { text = bold("one") },
                    TL_iv.TL_pageListItemText().apply { text = plain("done"); checkbox = true; checked = true },
                    TL_iv.TL_pageListItemBlocks().apply {
                        blocks = arrayListOf(paragraph(plain("outer")), TL_iv.pageBlockList().apply { items = arrayListOf(TL_iv.TL_pageListItemText().apply { text = plain("inner") }) })
                    }
                )
            },
            TL_iv.pageBlockOrderedList().apply {
                start = 3
                items = arrayListOf(TL_iv.TL_pageListOrderedItemText().apply { text = plain("three") }, TL_iv.TL_pageListOrderedItemText().apply { text = plain("x"); num = "9." })
            },
            TL_iv.pageBlockPreformatted().apply { text = plain("code()") }
        )
        assertEquals("Heading\n\nSome bold words\n• one\n☑ done\n• outer\n  • inner\n3. three\n9. x\n\ncode()", message.text)
        assertEquals(listOf("bold", "one", "Heading").sorted(), message.marked<TLRPC.TL_messageEntityBold>().sorted())
        assertEquals(listOf("code()"), message.marked<TLRPC.TL_messageEntityPre>())
    }

    @Test
    fun quotesTablesAndMedia() {
        val message = rich(
            paragraph(plain("before")),
            TL_iv.pageBlockBlockquoteBlocks().apply { blocks = arrayListOf(paragraph(plain("first")), paragraph(plain("second"))) },
            TL_iv.pageBlockTable().apply {
                title = plain("Table")
                rows = arrayListOf("a" to "b", "c" to "d").mapTo(ArrayList()) { (left, right) ->
                    TL_iv.pageTableRow().apply { cells = arrayListOf(left, right).mapTo(ArrayList()) { TL_iv.pageTableCell().apply { text = plain(it) } } }
                }
            },
            TL_iv.pageBlockPhoto().apply { caption = TL_iv.PageCaption().apply { text = plain("A view"); credit = TL_iv.textEmpty() } }
        )
        assertEquals("before\n\nfirst\n\nsecond\n\nTable\na | b\nc | d\n\n[图片]\n\nA view", message.text)
        assertEquals(listOf("first\n\nsecond"), message.marked<TLRPC.TL_messageEntityBlockquote>())
    }

    @Test
    fun aMessageOfBlocksIsReadAsText() {
        val source = TLRPC.TL_message().apply {
            message = ""
            rich_message = TL_iv.RichMessage().apply { blocks = arrayListOf(paragraph(plain("hello "), TL_iv.textSpoiler().apply { text = plain("secret") })) }
        }
        val row = cachedMessage(source, 5, 1, false, 0)
        assertEquals("hello secret", row.text)
        assertTrue(row.hasText && row.hasTextSpoiler)
        assertEquals("the preview in the chat list does not give it away", "hello •••", formatDialogPreview(source))
        source.rich_message = null
        assertEquals("消息", cachedMessage(source, 5, 1, false, 0).text)
    }
}
