package org.telegram.ui.expressive

import androidx.media3.common.PlaybackException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExpressiveVideoControlsTest {

    @Test
    fun describeVideoPlaybackError_mapsNetworkFormatAndMissingFiles() {
        assertEquals(
            "流媒体加载失败，网络不稳定",
            describeVideoPlaybackError(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED, isStream = true)
        )
        assertEquals(
            "流媒体加载失败，网络不稳定",
            describeVideoPlaybackError(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT, isStream = true)
        )
        assertEquals(
            "流媒体加载失败，网络不稳定",
            describeVideoPlaybackError(PlaybackException.ERROR_CODE_TIMEOUT, isStream = true)
        )
        assertEquals(
            "视频读取失败，网络或存储异常",
            describeVideoPlaybackError(PlaybackException.ERROR_CODE_IO_UNSPECIFIED, isStream = false)
        )
        assertEquals(
            "暂不支持此视频格式或编码",
            describeVideoPlaybackError(PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED, isStream = true)
        )
        assertEquals(
            "暂不支持此视频格式或编码",
            describeVideoPlaybackError(PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED, isStream = false)
        )
        assertEquals(
            "文件已移除，恢复后重试",
            describeVideoPlaybackError(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND, isStream = false)
        )
        assertEquals(
            "文件已移除，恢复后重试",
            describeVideoPlaybackError(PlaybackException.ERROR_CODE_UNSPECIFIED, isStream = false, fileMissing = true)
        )
        assertEquals(
            "无法读取视频文件，请检查权限",
            describeVideoPlaybackError(PlaybackException.ERROR_CODE_IO_NO_PERMISSION, isStream = false)
        )
        assertEquals(
            "流媒体播放失败，可重试或下载到本地",
            describeVideoPlaybackError(PlaybackException.ERROR_CODE_UNSPECIFIED, isStream = true)
        )
        assertEquals(
            "播放失败，可重试",
            describeVideoPlaybackError(PlaybackException.ERROR_CODE_UNSPECIFIED, isStream = false)
        )
    }

    @Test
    fun shouldKeepPlaybackSource_releasesStreamOnLocalFallbackAndTransitionsToFile() {
        // Normal streaming keeps tg:// latched.
        assertTrue(shouldKeepPlaybackSource("tg", fileExists = false, localFallback = false))
        assertEquals(
            "tg://video",
            keepPlaybackSource("tg://video", { shouldKeepPlaybackSource("tg", false, localFallback = false) }) { "file:///video.mp4" }
        )

        // Switching to local fallback releases the failed tg:// URI while downloading (resolves to null).
        assertFalse(shouldKeepPlaybackSource("tg", fileExists = false, localFallback = true))
        assertNull(
            keepPlaybackSource("tg://video", { shouldKeepPlaybackSource("tg", false, localFallback = true) }) { null }
        )

        // Once the local file is downloaded, keepPlaybackSource transitions to file:// and keeps it while readable.
        assertEquals(
            "file:///video.mp4",
            keepPlaybackSource<String>(null, { shouldKeepPlaybackSource("file", true, localFallback = true) }) { "file:///video.mp4" }
        )
        assertTrue(shouldKeepPlaybackSource("file", fileExists = true, localFallback = true))
        assertFalse(shouldKeepPlaybackSource("file", fileExists = false, localFallback = true))
    }

    @Test
    fun computeSeekTargetMs_clampsToBounds() {
        assertEquals(0L, computeSeekTargetMs(positionMs = 4_000L, durationMs = 60_000L, deltaMs = -VIDEO_SEEK_STEP_MS))
        assertEquals(15_000L, computeSeekTargetMs(positionMs = 25_000L, durationMs = 60_000L, deltaMs = -VIDEO_SEEK_STEP_MS))
        assertEquals(35_000L, computeSeekTargetMs(positionMs = 25_000L, durationMs = 60_000L, deltaMs = VIDEO_SEEK_STEP_MS))
        assertEquals(60_000L, computeSeekTargetMs(positionMs = 55_000L, durationMs = 60_000L, deltaMs = VIDEO_SEEK_STEP_MS))
        assertEquals(20_000L, computeSeekTargetMs(positionMs = 10_000L, durationMs = 0L, deltaMs = VIDEO_SEEK_STEP_MS))
    }

    @Test
    fun doubleTapSeekDeltaMs_distinguishesLeftAndRightHalves() {
        assertEquals(-VIDEO_SEEK_STEP_MS, doubleTapSeekDeltaMs(tapX = 120f, widthPx = 1080))
        assertEquals(VIDEO_SEEK_STEP_MS, doubleTapSeekDeltaMs(tapX = 540f, widthPx = 1080))
        assertEquals(VIDEO_SEEK_STEP_MS, doubleTapSeekDeltaMs(tapX = 900f, widthPx = 1080))
        assertNull(doubleTapSeekDeltaMs(tapX = 100f, widthPx = 0))
    }

    @Test
    fun canRotateVideo_respectsPhoneTabletAndOrientation() {
        // Wide video on portrait phone -> can rotate.
        assertTrue(canRotateVideo(smallestScreenWidthDp = 390, screenWidthDp = 390, screenHeightDp = 844, videoWidth = 1920, videoHeight = 1080, landscape = false))
        // Portrait video on portrait phone -> no rotation needed.
        assertFalse(canRotateVideo(smallestScreenWidthDp = 390, screenWidthDp = 390, screenHeightDp = 844, videoWidth = 1080, videoHeight = 1920, landscape = false))
        // Already in landscape on phone -> allow rotating back to portrait.
        assertTrue(canRotateVideo(smallestScreenWidthDp = 390, screenWidthDp = 844, screenHeightDp = 390, videoWidth = 1920, videoHeight = 1080, landscape = true))
        // Tablet -> never shows rotation toggle.
        assertFalse(canRotateVideo(smallestScreenWidthDp = 600, screenWidthDp = 600, screenHeightDp = 960, videoWidth = 1920, videoHeight = 1080, landscape = false))
    }
}
