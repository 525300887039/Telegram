package org.telegram.ui.expressive

import androidx.collection.LongSparseArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.telegram.messenger.NotificationCenter
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_update

/** Everyday defects of sending pictures, and of what stands around a message: names, views and votes. */
class ExpressiveSendingAndReadingTest {
    // ---- Pictures that are sent ----
    @Test
    fun aLongScreenshotIsOnlyMadeAsSmallAsItCanStillBeRead() {
        assertEquals("a usual screenshot", PhotoQuality.Standard, photoQuality(1080, 2400))
        assertEquals("a usual photo", PhotoQuality.Standard, photoQuality(4000, 3000))
        assertEquals("a small picture", PhotoQuality.Standard, photoQuality(600, 200))
        assertEquals("two screens", PhotoQuality.Sharp, photoQuality(1080, 4800))
        assertEquals(PhotoQuality.Sharp, photoQuality(1080, 6000))
        assertEquals("lying on its side", PhotoQuality.Sharp, photoQuality(6000, 1080))
        assertEquals("narrow from the start", PhotoQuality.Sharp, photoQuality(300, 2000))
        assertEquals("a whole conversation", PhotoQuality.Original, photoQuality(1080, 8000))
        assertEquals("cannot be read", PhotoQuality.Standard, photoQuality(0, 0))
    }

    @Test
    fun whereFilesAreNotAllowedALongPictureStaysAPhoto() {
        assertEquals(PhotoQuality.Sharp, photoQuality(1080, 8000, files = false))
        assertEquals(PhotoQuality.Standard, photoQuality(1080, 2400, files = false))
        // SendMessagesHelper makes a file of it by itself, so nothing else may be expected of it.
        assertEquals(PhotoQuality.Standard, photoQuality(100, 1000))
        assertEquals(PhotoQuality.Original, photoQuality(100, 1001))
        assertEquals(PhotoQuality.Original, photoQuality(1001, 100, files = false))
    }

    private fun attachment(name: String, kind: MediaKind) = DraftAttachment("/drafts/$name", name, "image/png", kind, 10)

    @Test
    fun anAlbumIsSplitAroundWhatCannotBeInIt() {
        fun parts(vararg kinds: MediaKind) = albumParts(kinds.toList()) { it == MediaKind.Gif }.map { part -> part.map { it.index } }
        assertEquals(listOf(listOf(0, 1, 2)), parts(MediaKind.Photo, MediaKind.Video, MediaKind.Photo))
        assertEquals(listOf(listOf(0)), parts(MediaKind.Gif))
        assertEquals(listOf(listOf(0), listOf(1), listOf(2)), parts(MediaKind.Gif, MediaKind.Gif, MediaKind.Photo))
        assertEquals(listOf(listOf(0, 1), listOf(2), listOf(3, 4)), parts(MediaKind.Photo, MediaKind.Photo, MediaKind.Gif, MediaKind.Photo, MediaKind.Video))
        assertTrue(parts().isEmpty())

        assertFalse(attachment("a", MediaKind.Video).standsAlone(null))
        assertFalse(attachment("a", MediaKind.Photo).standsAlone(null))
        assertFalse(attachment("a", MediaKind.Photo).standsAlone(PhotoQuality.Sharp))
        assertTrue(attachment("a", MediaKind.Photo).standsAlone(PhotoQuality.Original))
        assertTrue(attachment("a", MediaKind.Gif).standsAlone(null))
        assertTrue(attachment("a", MediaKind.Document).standsAlone(null))
    }

    @Test
    fun whatIsNotSentAsUsualIsToldBefore() {
        val photo = attachment("a.png", MediaKind.Photo)
        val other = attachment("b.png", MediaKind.Photo)
        val gif = attachment("c.gif", MediaKind.Gif)
        fun note(vararg items: DraftAttachment, quality: PhotoQuality = PhotoQuality.Standard) = attachmentNote(items.toList(), mapOf(photo.path to quality))
        assertNull(note(photo))
        assertNull(note(photo, other))
        assertNull("a GIF by itself moves, as expected", note(gif))
        assertEquals("长图会以高清发送，文字可以看清。", note(photo, other, quality = PhotoQuality.Sharp))
        assertEquals("图片很长，缩小后看不清文字，会作为原图文件发送。", note(photo, quality = PhotoQuality.Original))
        assertEquals("动图和很长的图片不能放进相册，会分成 2 条消息发送。", note(photo, other, quality = PhotoQuality.Original))
        assertEquals("动图和很长的图片不能放进相册，会分成 3 条消息发送。", note(photo, gif, other))
        assertNull(attachmentNote(emptyList(), emptyMap()))
    }

    @Test
    fun aGifFromTheGalleryIsNoPhoto() {
        assertEquals(MediaKind.Gif, pickedKind(MediaKind.Photo, "image/gif"))
        assertEquals(MediaKind.Gif, pickedKind(MediaKind.Photo, "IMAGE/GIF"))
        assertEquals(MediaKind.Video, pickedKind(MediaKind.Photo, "video/mp4"))
        assertEquals(MediaKind.Photo, pickedKind(MediaKind.Photo, "image/jpeg"))
        assertEquals(MediaKind.Photo, pickedKind(MediaKind.Photo, null))
        assertEquals("a file is sent as it is", MediaKind.Document, pickedKind(MediaKind.Document, "image/gif"))

        val draft = LocalChatDraft("").withAttachments(listOf(attachment("a.gif", MediaKind.Gif), attachment("b.png", MediaKind.Photo)))
        assertTrue("there is room for a photo beside it", draft.canAddCapture())
        assertFalse(LocalChatDraft("").withAttachments(listOf(attachment("a.txt", MediaKind.Document))).canAddCapture())
    }

    @Test
    fun aSharedGifHasTheNameThatMakesItMove() {
        fun name(raw: String?) = buildShareFileName(raw, "image/gif", MediaKind.Gif, 0)
        assertEquals("cat.gif", name("cat.gif"))
        assertEquals("cat.gif", name("cat.GIF"))
        assertEquals("cat.gif", name("cat.jpg"))
        assertEquals("cat.gif", name("cat"))
        assertEquals("分享动图_1.gif", name(null))
        assertEquals("cat.jpg", buildShareFileName("cat.jpg", "image/jpeg", MediaKind.Photo, 0))
    }

    @Test
    fun ofALongPictureTheLargestSizeIsLoaded() {
        fun size(width: Int, height: Int) = TLRPC.TL_photoSize().apply { w = width; h = height; location = TLRPC.TL_fileLocationToBeDeprecated() }
        val long = listOf(size(96, 320), size(240, 800), size(384, 1280), size(768, 2560))
        assertSame(long[3], selectDownloadPhotoSize(long))
        val usual = listOf(size(240, 320), size(600, 800), size(960, 1280), size(1920, 2560))
        assertSame(usual[2], selectDownloadPhotoSize(usual))
        assertSame("an avatar", usual[0], selectDownloadPhotoSize(usual, side = 320))
        val unknown = listOf(size(1280, 0), size(90, 90))
        assertSame("a size that does not say its height", unknown[0], selectDownloadPhotoSize(unknown))
    }

    @Test
    fun aSearchForAChatTakesEveryLetterAsItIs() {
        assertEquals("%猫%", likePattern(" 猫 "))
        assertEquals("%durov%", likePattern("@Durov"))
        assertEquals("%100\\%\\_a\\\\b%", likePattern("100%_a\\b"))
    }

    // ---- What stands around a message ----
    private fun message(build: TLRPC.Message.() -> Unit) = TLRPC.TL_message().apply { id = 5; message = "你好"; build() }
    private fun TLRPC.Message.cached() = cachedMessage(this, id, 100, false, 0)

    @Test
    fun aNameLeadsToWhoeverItIs() {
        assertEquals(PeerLink(7), message { from_id = TLRPC.TL_peerUser().apply { user_id = 7 } }.cached().writer)
        assertEquals(PeerLink(-8), message { from_id = TLRPC.TL_peerChannel().apply { channel_id = 8 } }.cached().writer)
        assertNull(message { }.cached().writer)

        fun origin(build: TLRPC.MessageFwdHeader.() -> Unit) = message { fwd_from = TLRPC.TL_messageFwdHeader().apply(build) }.cached().origin
        assertEquals(PeerLink(7), origin { from_id = TLRPC.TL_peerUser().apply { user_id = 7 } })
        assertEquals("at the post itself", PeerLink(-8, 41), origin { from_id = TLRPC.TL_peerChannel().apply { channel_id = 8 }; channel_post = 41 })
        assertNull("somebody who hides the account", origin { from_name = "某人" })
        assertNull(message { }.cached().origin)
    }

    @Test
    fun onlyTheChatWhoseCountsChangedLoadsAgain() {
        val here = LongSparseArray<Any>().apply { put(-9, Any()) }
        fun event(vararg args: Any?) = classifyChatEvent(NotificationCenter.didUpdateMessagesViews, args, -9)
        assertEquals(ChatEventKind.Reload, event(here, null, null, true))
        assertEquals("comments alone", ChatEventKind.Reload, event(null, null, here, false))
        assertEquals(ChatEventKind.Ignore, event(LongSparseArray<Any>().apply { put(-10, Any()) }, null, null, true))
        assertEquals(ChatEventKind.Ignore, event(null, null, null, true))
        assertEquals(ChatEventKind.Ignore, event())
    }

    @Test
    fun viewsAreShownAndCountedWhereTelegramHasThem() {
        val post = message { flags = TLRPC.MESSAGE_FLAG_HAS_VIEWS; views = 1234 }.cached()
        assertEquals(1234, post.views)
        assertTrue(post.hasCounts)
        val plain = message { views = 1234 }.cached()
        assertEquals("the number means nothing without its flag", 0, plain.views)
        assertFalse(plain.hasCounts)
        assertTrue("comments are counted the same way", message { replies = TLRPC.TL_messageReplies() }.cached().hasCounts)
    }

    @Test
    fun largeCountsAreShort() {
        assertEquals("0", shortCount(0))
        assertEquals("9999", shortCount(9_999))
        assertEquals("1万", shortCount(10_000))
        assertEquals("1.2万", shortCount(12_345))
        assertEquals("120万", shortCount(1_200_000))
        assertEquals("9999.9万", shortCount(99_999_999))
        assertEquals("1亿", shortCount(100_000_000))
        assertEquals("21.4亿", shortCount(Int.MAX_VALUE))
    }

    // ---- Votes ----
    private fun option(number: Int) = byteArrayOf(number.toByte())
    private fun votes(vararg voters: Int, own: Int = -1, min: Boolean = false) = TLRPC.TL_pollResults().apply {
        flags = 2 or 4
        this.min = min
        total_voters = voters.sum()
        voters.forEachIndexed { index, count ->
            results.add(TLRPC.TL_pollAnswerVoters().apply { option = option(index); this.voters = count; chosen = index == own })
        }
    }
    private fun poll(closed: Boolean = false, hash: Long = 1) = TLRPC.TL_poll().apply { this.closed = closed; this.hash = hash }

    @Test
    fun onlyVotesThatChangedAreWorthLoadingTheChatAgain() {
        val shown = TLRPC.TL_messageMediaPoll().apply { poll = poll(); results = votes(3, 1, own = 0) }
        fun changed(build: TL_update.TL_updateMessagePoll.() -> Unit) = pollChanged(shown, TL_update.TL_updateMessagePoll().apply(build))
        assertFalse(changed { results = votes(3, 1, own = 0) })
        assertFalse(changed { poll = poll(); results = votes(3, 1, own = 0) })
        assertTrue("one more", changed { results = votes(3, 2, own = 0) })
        assertTrue("moved from one to the other", changed { results = votes(2, 2, own = 0) })
        assertTrue("taken back elsewhere", changed { results = votes(3, 1) })
        assertFalse("a short answer does not know the own vote", changed { results = votes(3, 1, min = true) })
        assertTrue("closed", changed { poll = poll(closed = true); results = votes(3, 1, own = 0) })
        assertTrue("another text", changed { poll = poll(hash = 2) })
        assertFalse(changed { })
        // Before the own vote Telegram only tells how many there are.
        assertFalse(changed { results = TLRPC.TL_pollResults().apply { flags = 4; total_voters = 4 } })
        assertTrue(changed { results = TLRPC.TL_pollResults().apply { flags = 4; total_voters = 5 } })
        shown.results = null
        assertTrue("nothing was known", changed { results = votes(1) })
    }
}
