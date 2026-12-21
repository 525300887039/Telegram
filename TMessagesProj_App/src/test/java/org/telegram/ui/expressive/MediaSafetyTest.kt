package org.telegram.ui.expressive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class MediaSafetyTest {
    private fun account(slot: Int, userId: Long, loginTime: Int = 1) = DialogAccount(slot, userId, loginTime)

    @Test
    fun longPhotoIsBlockedBeforePreparationWhenFilesAreForbidden() {
        assertNull(photoSendProblem(PhotoQuality.Standard, files = false))
        assertNull(photoSendProblem(PhotoQuality.Sharp, files = false))
        assertEquals(
            "图片长宽比超过 10，只能作为原图文件发送。当前会话暂不能发文件，请裁剪图片或移除附件。",
            photoSendProblem(PhotoQuality.Original, files = false)
        )
    }

    @Test
    fun reviewNamesTheBlockedMemberOfAnAlbum() {
        val first = DraftAttachment("/a.png", "a.png", "image/png", MediaKind.Photo, 1)
        val second = first.copy(path = "/long.png", name = "long.png")
        val review = reviewPhotos(listOf(first, second), files = false, qualities = mapOf(
            first.path to PhotoQuality.Standard,
            second.path to PhotoQuality.Original
        ))
        assertEquals("第 2 个附件的图片长宽比超过 10，只能作为原图文件发送。当前会话暂不能发文件，请裁剪图片或移除附件。", review.blockingReason)
    }

    private val screenshot = DraftAttachment("/shot.png", "shot.png", "image/png", MediaKind.Photo, 1)
    private val pictures = listOf(screenshot)

    private fun screenshotReview(height: Int, permission: (MediaKind) -> String?): PhotoReview {
        val files = usePhotoFiles(pictures, permission)
        return reviewPhotos(pictures, files, mapOf(screenshot.path to photoQuality(1080, height, files)))
    }

    @Test
    fun photoBanAllowsOnlyPicturesActuallySentAsDocuments() {
        val noPhotos: (MediaKind) -> String? = { if (it == MediaKind.Photo) "禁止照片" else null }
        for ((height, quality) in listOf(2400 to PhotoQuality.Standard, 4800 to PhotoQuality.Sharp)) {
            val review = screenshotReview(height, noPhotos)
            assertEquals(quality, review[screenshot.path])
            assertEquals("禁止照片", review.restriction(pictures, noPhotos))
        }
        for (height in listOf(8000, 12000)) {
            val review = screenshotReview(height, noPhotos)
            assertEquals(PhotoQuality.Original, review[screenshot.path])
            assertNull(review.restriction(pictures) { kind ->
                assertEquals(MediaKind.Document, kind)
                noPhotos(kind)
            })
        }
    }

    @Test
    fun fileBanKeepsReadablePhotosAndOnlyBlocksRequiredDocuments() {
        val noFiles: (MediaKind) -> String? = { if (it == MediaKind.Document) "禁止文件" else null }
        for ((height, quality) in listOf(2400 to PhotoQuality.Standard, 4800 to PhotoQuality.Sharp, 10800 to PhotoQuality.Sharp)) {
            val review = screenshotReview(height, noFiles)
            assertEquals(quality, review[screenshot.path])
            assertNull(review.restriction(pictures, noFiles))
        }
        val blocked = screenshotReview(10801, noFiles)
        assertTrue(blocked.restriction(pictures, noFiles).orEmpty().contains("不能发文件"))
    }

    @Test
    fun sharedRestrictionsNeverBecomeAFileBan() {
        for (problem in listOf(CHAT_PERMISSION_WAITING, CHAT_PERMISSION_CHECKING, "发送权限资料尚未加载。", checkNotNull(formatSlowmodeNotice(9)))) {
            for (height in listOf(2400, 4800, 8000, 12000)) {
                val review = screenshotReview(height) { problem }
                assertNull(review.blockingReason)
                assertEquals(photoQuality(1080, height), review[screenshot.path])
                assertEquals(problem, review.restriction(pictures) { problem })
            }
        }
    }

    @Test
    fun confirmedFormatSurvivesPermissionChangesAndRejectsMismatchedPreparation() {
        val noFiles: (MediaKind) -> String? = { if (it == MediaKind.Document) "禁止文件" else null }
        val original = screenshotReview(8000) { null }
        assertEquals("禁止文件", original.restriction(pictures, noFiles))
        assertEquals(CHAT_PERMISSION_WAITING, original.restriction(pictures) { CHAT_PERMISSION_WAITING })
        assertTrue(original.matchesPreparedPhoto(screenshot, MediaKind.Document, sharp = false))
        assertFalse(original.matchesPreparedPhoto(screenshot, MediaKind.Photo, sharp = true))
        val sharp = screenshotReview(8000, noFiles)
        assertNull(sharp.restriction(pictures) { null })
        assertEquals(PhotoQuality.Sharp, photoQuality(1080, 8000, sharp.files))
        assertTrue(sharp.matchesPreparedPhoto(screenshot, MediaKind.Photo, sharp = true))
        assertFalse(sharp.matchesPreparedPhoto(screenshot, MediaKind.Photo, sharp = false))
        assertFalse(sharp.matchesPreparedPhoto(screenshot, MediaKind.Document, sharp = false))
    }

    @Test
    fun mixedAlbumChecksEachActualKindAndShowsBothPhotoFormats() {
        val long = screenshot.copy(path = "/long.png")
        val video = screenshot.copy(path = "/movie.mp4", kind = MediaKind.Video)
        val items = listOf(long, video, screenshot)
        val review = reviewPhotos(items, files = true, qualities = mapOf(long.path to PhotoQuality.Original, screenshot.path to PhotoQuality.Standard))
        val checked = mutableListOf<MediaKind>()
        assertEquals("禁止照片", review.restriction(items) { kind ->
            checked += kind
            if (kind == MediaKind.Photo) "禁止照片" else null
        })
        assertEquals(listOf(MediaKind.Document, MediaKind.Video, MediaKind.Photo), checked)
        val note = attachmentNote(items, review).orEmpty()
        assertTrue(note.contains("原图文件") && note.contains("压缩图片") && note.contains("分成 2 条"))
    }

    @Test
    fun cacheScopeStopsCrossAccountDeletionAndAllowsTheCurrentAccount() {
        val owner = account(0, 101)
        assertNull(cacheScopeProblem(owner, 0, owner, otherAccount = false, locked = false))
        assertEquals("多个账号共用媒体目录，无法单独清理当前账号。已暂停清理，以免影响其他账号。", cacheScopeProblem(owner, 0, owner, otherAccount = true, locked = false))
        assertEquals("请先解锁，再清理缓存。", cacheScopeProblem(owner, 0, owner, otherAccount = false, locked = true))
        assertTrue(cacheScopeProblem(owner, 1, account(1, 202), otherAccount = false, locked = false).orEmpty().isNotBlank())
    }

    @Test
    fun cacheBoundarySkipsProtectedQueuedAndActiveFiles() {
        val root = Files.createTempDirectory("expressive-media-safety").toFile()
        try {
            val ordinary = File(root, "ordinary.jpg").apply { writeText("ordinary") }
            val queued = File(root, "queued.jpg").apply { writeText("queued") }
            val active = File(root, "active.jpg").apply { writeText("active") }
            val temp = File(root, "123_456.temp").apply { writeText("partial") }
            val visited = mutableListOf<String>()
            visitMediaCache(root, emptySet(), emptySet(), emptySet(), { false }) { error("No proven private root") }
            visitMediaCache(root, setOf(root.canonicalFile), setOf(root.canonicalFile), emptySet(), { false }) { error("Public folder") }
            visitMediaCache(root, setOf(root.canonicalFile), emptySet(), setOf(queued.canonicalPath), { it.name == active.name }) { visited += it.name }
            assertEquals(listOf(ordinary.name), visited)
            assertTrue(protectedCacheName(temp.name))
            assertFalse(protectedCacheName(ordinary.name))
        } finally {
            root.deleteRecursively()
        }
    }
}
