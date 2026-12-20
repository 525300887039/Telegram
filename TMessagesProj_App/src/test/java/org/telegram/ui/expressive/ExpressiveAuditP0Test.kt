package org.telegram.ui.expressive

import android.Manifest
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.telegram.messenger.MessagesController
import org.telegram.tgnet.SerializedData
import org.telegram.tgnet.TLRPC

class ExpressiveAuditP0Test {

    private fun roundTrip(filter: TLRPC.DialogFilter): TLRPC.DialogFilter {
        val out = SerializedData()
        filter.serializeToStream(out)
        val input = SerializedData(out.toByteArray())
        return TLRPC.DialogFilter.TLdeserialize(input, input.readInt32(false), false)
    }

    // ---- P0-1 IME composition ----
    @Test
    fun syncComposerValue_keepsCompositionWhenTextUnchanged() {
        val composing = TextFieldValue("ni hao", TextRange(6), composition = TextRange(3, 6))
        assertSame(composing, syncComposerValue(composing, "ni hao", TextRange(0)))
    }

    @Test
    fun syncComposerValue_resetsOnExternalRewrite() {
        val current = TextFieldValue("draft", TextRange(5), composition = TextRange(0, 5))
        val synced = syncComposerValue(current, "", TextRange(5))
        assertEquals("", synced.text)
        assertEquals(TextRange(0), synced.selection)
        assertNull(synced.composition)
    }

    @Test
    fun explicitEmojiReplacementConsumesSelectionEvenWhenTextIsIdentical() {
        val text = "中".repeat(4094) + "😀"
        val composing = TextFieldValue(text, TextRange(4096, 4094), composition = TextRange(4090, 4094))
        val (next, cursor) = insertAtSelection(text, composing.selection, "😀")
        assertEquals(4096, next.length)
        val rewritten = syncComposerValue(composing, next, composing.selection, cursor)
        assertEquals(TextRange(4096), rewritten.selection)
        assertNull(rewritten.composition)
        assertSame(rewritten, syncComposerValue(rewritten, next, TextRange.Zero))
    }

    @Test
    fun insertAtSelection_insertsAtCursorAndReplacesRange() {
        assertEquals("ab😀cd" to TextRange(4), insertAtSelection("abcd", TextRange(2), "😀"))
        assertEquals("a!d" to TextRange(2), insertAtSelection("abcd", TextRange(3, 1), "!"))
        assertEquals("abcd?" to TextRange(5), insertAtSelection("abcd", TextRange(99), "?"))
    }

    // ---- P0-2 file reference / auto-download retry ----
    private fun size(side: Int) = TLRPC.TL_photoSize().apply {
        w = side; h = side; type = "x"; location = TLRPC.TL_fileLocationToBeDeprecated()
    }

    @Test
    fun selectDownloadPhotoSize_prefers1280UnlessOriginalIsLocal() {
        val sizes = listOf(size(90), size(320), size(800), size(1280), size(2560))
        assertEquals(1280, selectDownloadPhotoSize(sizes)!!.w)
        assertEquals(2560, selectDownloadPhotoSize(sizes) { it.w == 2560 }!!.w)
        assertNull(selectDownloadPhotoSize(listOf(TLRPC.TL_photoStrippedSize())))
    }

    @Test
    fun shouldReleaseFailedAutoDownload_allowsLimitedRetries() {
        assertTrue(shouldReleaseFailedAutoDownload(0, canceled = false))
        assertTrue(shouldReleaseFailedAutoDownload(AUTO_DOWNLOAD_MAX_RETRIES - 1, canceled = false))
        assertFalse(shouldReleaseFailedAutoDownload(AUTO_DOWNLOAD_MAX_RETRIES, canceled = false))
        assertFalse(shouldReleaseFailedAutoDownload(0, canceled = true))
    }

    // ---- P0-3 dialog filter serialization ----
    @Test
    fun buildTlDialogFilter_roundTripKeepsTypesExclusionsColorAndEmoticon() {
        val internal = MessagesController.DIALOG_FILTER_FLAG_CONTACTS or MessagesController.DIALOG_FILTER_FLAG_GROUPS or
            MessagesController.DIALOG_FILTER_FLAG_BOTS or MessagesController.DIALOG_FILTER_FLAG_EXCLUDE_MUTED or
            MessagesController.DIALOG_FILTER_FLAG_EXCLUDE_ARCHIVED
        val remote = TLRPC.TL_dialogFilter().apply {
            id = 7; emoticon = "🐱"; title_noanimate = true
            title = TLRPC.TL_textWithEntities().apply { text = "工作" }
        }
        val built = buildTlDialogFilterFromInternalFlags(7, "工作", internal, emptyList(), emptyList(), emptyList(), existingColor = 0, remote = remote)
        val parsed = roundTrip(built) as TLRPC.TL_dialogFilter
        assertTrue(parsed.contacts); assertFalse(parsed.non_contacts); assertTrue(parsed.groups)
        assertFalse(parsed.broadcasts); assertTrue(parsed.bots)
        assertTrue(parsed.exclude_muted); assertFalse(parsed.exclude_read); assertTrue(parsed.exclude_archived)
        assertEquals(0, parsed.color)
        assertTrue(parsed.flags and (1 shl 27) != 0)
        assertEquals("🐱", parsed.emoticon)
        assertTrue(parsed.title_noanimate)
        assertEquals("工作", parsed.title.text)
    }

    @Test
    fun buildTlDialogFilter_noColorWhenUnset() {
        val built = buildTlDialogFilterFromInternalFlags(3, "A", MessagesController.DIALOG_FILTER_FLAG_CHANNELS, emptyList(), emptyList(), emptyList(), existingColor = -1)
        val parsed = roundTrip(built) as TLRPC.TL_dialogFilter
        assertTrue(parsed.broadcasts)
        assertEquals(0, parsed.flags and (1 shl 27))
    }

    @Test
    fun buildTlDialogFilter_keepsChatlistStructure() {
        val remote = TLRPC.TL_dialogFilterChatlist().apply { id = 9; has_my_invites = true; emoticon = "📚" }
        val built = buildTlDialogFilterFromInternalFlags(9, "共享", MessagesController.DIALOG_FILTER_FLAG_CHATLIST, emptyList(), emptyList(), emptyList(), remote = remote)
        assertTrue(built is TLRPC.TL_dialogFilterChatlist)
        val envelope = asUpdatableDialogFilter(built)
        val a = SerializedData(); built.serializeToStream(a)
        val b = SerializedData(); envelope.serializeToStream(b)
        assertArrayEquals(a.toByteArray(), b.toByteArray())
        val parsed = roundTrip(built) as TLRPC.TL_dialogFilterChatlist
        assertTrue(parsed.has_my_invites)
        assertEquals("📚", parsed.emoticon)
    }

    @Test
    fun buildFolderOrderWithDefault_keepsAllChatsFolder() {
        assertEquals(listOf(0, 5, 3), buildFolderOrderWithDefault(listOf(0, 3, 5), listOf(5, 3)))
        assertEquals(listOf(5, 0, 3), buildFolderOrderWithDefault(listOf(3, 0, 5), listOf(5, 3)))
        assertEquals(listOf(0, 4, 2), buildFolderOrderWithDefault(listOf(2, 4), listOf(4, 2)))
    }

    // ---- P0-4 passcode ----
    @Test
    fun computePasscodeRetrySeconds_neverOverflows() {
        assertEquals(0, computePasscodeRetrySeconds(0, 1000, 2000))
        assertEquals(5, computePasscodeRetrySeconds(5000, 10_000, 10_000))
        assertEquals(3, computePasscodeRetrySeconds(5000, 10_000, 12_100))
        assertEquals(0, computePasscodeRetrySeconds(5000, 10_000, 20_000))
        // Device rebooted: elapsedRealtime restarted below the stored base.
        assertEquals(30, computePasscodeRetrySeconds(30_000, 9_000_000, 1_000))
    }

    // ---- P0-5 Opus tail ----
    @Test
    fun shouldWriteOpusTail_onlyForKeptRecordings() {
        assertTrue(shouldWriteOpusTail(discarded = false))
        assertFalse(shouldWriteOpusTail(discarded = true))
    }

    // ---- P0-6 comment thread key ----
    @Test
    fun commentThreadKey_isDistinctButSharesStorageKey() {
        val account = DialogAccount(0, 42L, 1)
        val topic = ChatKey(account, -100L, 77L)
        val comments = ChatKey(account, -100L, 77L, isCommentThread = true)
        assertFalse(topic.isCommentThread)
        assertTrue(comments.isCommentThread)
        assertEquals(topic.storageKey, comments.storageKey)
        val root = buildCommentThreadRootPlaceholder(-100L, 77, null)
        assertEquals(77, root.id)
        assertEquals(-100L, root.dialog_id)
    }

    // ---- P0-7 auth slots ----
    @Test
    fun pickFreeAuthSlot_returnsNullWhenFull() {
        assertNull(pickFreeAuthSlot(3) { true })
        assertEquals(1, pickFreeAuthSlot(3) { it == 0 })
        assertEquals(0, pickFreeAuthSlot(3) { false })
    }

    // ---- P0-8 share staging ----
    @Test
    fun buildShareFileName_keepsNameAndExtension() {
        assertEquals("report.pdf", buildShareFileName("report.pdf", "application/pdf", MediaKind.Document, 0))
        assertEquals("photo.jpg", buildShareFileName("photo", "image/jpeg", MediaKind.Photo, 0))
        assertEquals("分享文件_2.pdf", buildShareFileName(null, "application/pdf", MediaKind.Document, 1))
        assertEquals("a_b_c.txt", buildShareFileName("a/b\\c.txt", "text/plain", MediaKind.Document, 0))
        assertEquals("song.mp3", buildShareFileName("song.mp3", "audio/mpeg", MediaKind.Document, 0) { null })
        assertEquals("blob", buildShareFileName("blob", "application/x-unknown", MediaKind.Document, 0) { null })
    }

    @Test
    fun shareHelpers_directShareAndGif() {
        val owner = DialogAccount(0, 123, 45)
        val shortcut = "did4_${owner.key}_-100123"
        assertEquals(-100123L, parseDirectShareShortcutId(shortcut, owner))
        assertEquals(0L, parseDirectShareShortcutId(shortcut, owner.copy(loginTime = 46)))
        assertEquals(0L, parseDirectShareShortcutId(shortcut, owner.copy(slot = 1)))
        assertEquals(0L, parseDirectShareShortcutId("did3_-100123", owner))
        assertEquals(0L, parseDirectShareShortcutId(null, owner))
        assertEquals(MediaKind.Gif, classifyShareKind("image/gif", "content://x/1"))
        assertEquals(MediaKind.Photo, classifyShareKind("image/png", "content://x/1"))
        assertEquals(MediaKind.Video, classifyShareKind("video/mp4", "content://x/1"))
        assertEquals(MediaKind.Document, classifyShareKind("application/zip", "content://x/1"))
    }

    // ---- P0-9 call permissions ----
    @Test
    fun requiredCallPermissions_addsCameraOnlyForVideo() {
        assertArrayEquals(arrayOf(Manifest.permission.RECORD_AUDIO), requiredCallPermissions(false) { false })
        assertArrayEquals(arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA), requiredCallPermissions(true) { false })
        assertEquals(0, requiredCallPermissions(true) { true }.size)
    }

    // ---- P0-11 profile / privacy ----
    @Test
    fun profileBio_onlySentWhenLoadedOrEdited() {
        assertFalse(shouldIncludeBioInProfileUpdate(bioLoaded = false, bioModified = false))
        assertTrue(shouldIncludeBioInProfileUpdate(bioLoaded = true, bioModified = false))
        assertTrue(shouldIncludeBioInProfileUpdate(bioLoaded = false, bioModified = true))
    }

    @Test
    fun findUnresolvedPrivacyUserIds_reportsMissingExceptionUsers() {
        val rules = listOf(
            TLRPC.TL_privacyValueAllowUsers().apply { users.addAll(listOf(1L, 2L)) },
            TLRPC.TL_privacyValueDisallowUsers().apply { users.addAll(listOf(2L, 3L)) },
            TLRPC.TL_privacyValueAllowContacts()
        )
        assertEquals(listOf(2L, 3L), findUnresolvedPrivacyUserIds(rules) { it == 1L })
        assertTrue(findUnresolvedPrivacyUserIds(null) { false }.isEmpty())
    }
}
