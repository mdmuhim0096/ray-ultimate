package com.example

import com.example.core.model.MediaType
import com.example.core.util.CrashReportStore
import com.example.core.util.MediaSampleFlagMapper
import com.example.data.media.MediaImportValidator
import com.example.data.media.MediaStorageManager
import com.example.domain.model.CanvasFitMode
import com.example.domain.model.ChromaKeySettings
import com.example.domain.model.TimelineProjectData
import com.example.domain.model.TimelineRangeGuards
import com.example.domain.model.VideoClipItem
import com.example.engine.video.ChromaKeyMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EditorSafetyGuardsTest {

    @Test
    fun `resolveEffectBounds handles clips longer than 30 seconds without inverted range`() {
        val longClipMs = 220_770L // 3:40 video clip
        val edgeStart = TimelineRangeGuards.resolveEffectBounds(
            clipDurationMs = longClipMs,
            requestedStartMs = 220_570L,
            requestedDurationMs = 2_000L
        )
        assertTrue(edgeStart.minEndMs < edgeStart.maxEndMs)
        assertTrue(edgeStart.startMs in 0L..edgeStart.maxStartMs)
        assertTrue(edgeStart.endMs in edgeStart.minEndMs..edgeStart.maxEndMs)
        assertTrue(edgeStart.durationMs >= 300L)

        val midStart = TimelineRangeGuards.resolveEffectBounds(
            clipDurationMs = longClipMs,
            requestedStartMs = 60_000L,
            requestedDurationMs = 90_000L
        )
        assertEquals(60_000L, midStart.startMs)
        assertEquals(150_000L, midStart.endMs)
        assertTrue(midStart.maxEndMs >= longClipMs)
    }

    @Test
    fun `resolveEffectBounds handles zero and short clip durations safely`() {
        listOf(0L, 100L, 450L, 500L, 1_200L).forEach { dur ->
            val bounds = TimelineRangeGuards.resolveEffectBounds(
                clipDurationMs = dur,
                requestedStartMs = 999L,
                requestedDurationMs = 5_000L
            )
            assertTrue("Expected positive maxStartMs for $dur", bounds.maxStartMs >= 100L)
            assertTrue("Expected minEndMs < maxEndMs for $dur", bounds.minEndMs < bounds.maxEndMs)
            assertTrue(bounds.startMs in 0L..bounds.maxStartMs)
            assertTrue(bounds.endMs in bounds.minEndMs..bounds.maxEndMs)
        }
    }

    @Test
    fun `resolveTrimBounds recovers from inverted or undersized clip bounds`() {
        val inverted = TimelineRangeGuards.resolveTrimBounds(
            originalDurationMs = 400L,
            trimStartMs = 9_000L,
            trimEndMs = 100L
        )
        assertTrue(inverted.maxStartMs >= 100L)
        assertTrue(inverted.startMs in 0L..inverted.maxStartMs)
        assertTrue(inverted.endMs >= inverted.minEndMs)
        assertTrue(inverted.minEndMs < inverted.maxDurationMs)
    }

    @Test
    fun `resolveSourceSplitPoint handles slow motion and too-short clips without throwing`() {
        val tooShort = TimelineRangeGuards.resolveSourceSplitPoint(
            trimStartMs = 1_000L,
            trimEndMs = 1_350L,
            localOffsetMs = 175L,
            speed = 1f,
            minSegmentMs = 200L
        )
        assertNull(tooShort)

        val slowMo = TimelineRangeGuards.resolveSourceSplitPoint(
            trimStartMs = 0L,
            trimEndMs = 2_000L,
            localOffsetMs = 4_000L,
            speed = 0.25f,
            minSegmentMs = 200L
        )
        assertNotNull(slowMo)
        assertTrue(slowMo!! in 200L..1_800L)
    }

    @Test
    fun `resolveTimelineLayout caps max width and bounds ruler labels for very long videos`() {
        val oneHourMetrics = TimelineRangeGuards.resolveTimelineLayout(
            totalDurationMs = 3_600_000L,
            zoom = 4.0f
        )
        assertTrue(oneHourMetrics.widthDp <= 40_000f)
        assertTrue(oneHourMetrics.widthDp >= 360f)
        assertTrue(oneHourMetrics.pxPerMs > 0f)
        assertTrue(oneHourMetrics.maxSeconds / oneHourMetrics.labelStepSec <= 180)
        assertTrue(oneHourMetrics.maxSeconds / oneHourMetrics.tickStepSec <= 600)

        val shortMetrics = TimelineRangeGuards.resolveTimelineLayout(
            totalDurationMs = 1_500L,
            zoom = 1.0f
        )
        assertEquals(6_000L, shortMetrics.totalMs)
        assertTrue(shortMetrics.widthDp >= 360f)
    }

    @Test
    fun `sanitizeExtension strips unsafe characters and falls back by media type`() {
        assertEquals("mp4", MediaStorageManager.sanitizeExtension("mp4", "clip.mov", MediaType.VIDEO))
        assertEquals("mov", MediaStorageManager.sanitizeExtension(null, "vacation.mov?token=123", MediaType.VIDEO))
        assertEquals("mp4", MediaStorageManager.sanitizeExtension("///", "no_extension", MediaType.VIDEO))
        assertEquals("jpg", MediaStorageManager.sanitizeExtension("", "photo", MediaType.IMAGE))
        assertEquals("m4a", MediaStorageManager.sanitizeExtension(null, "audio..!!!", MediaType.AUDIO))
    }

    @Test
    fun `MediaImportValidator rejects empty inaccessible and malformed containers`() {
        assertTrue(MediaImportValidator.isAllowedScheme("content"))
        assertTrue(MediaImportValidator.isAllowedScheme("file"))
        assertFalse(MediaImportValidator.isAllowedScheme("http"))
        assertFalse(MediaImportValidator.isAllowedScheme(null))

        assertTrue(MediaImportValidator.validateLocalFileState(true, true, true, 1024L).isSuccess)
        assertTrue(MediaImportValidator.validateLocalFileState(true, true, true, 0L).isFailure)
        assertTrue(MediaImportValidator.validateLocalFileState(false, true, true, 1024L).isFailure)
        assertTrue(MediaImportValidator.validateLocalFileState(true, false, true, 1024L).isFailure)
        assertTrue(MediaImportValidator.validateLocalFileState(true, true, false, 1024L).isFailure)

        assertTrue(MediaImportValidator.validateVideoContainerMetadata(true, 3200L, 1920, 1080).isSuccess)
        assertTrue(MediaImportValidator.validateVideoContainerMetadata(false, 3200L, 0, 0).isFailure)
        assertTrue(MediaImportValidator.validateVideoContainerMetadata(true, 0L, 0, 0).isFailure)
        assertTrue(MediaImportValidator.validateVideoContainerMetadata(true, 1000L, 0, 0).isSuccess)
        assertTrue(MediaImportValidator.validateVideoContainerMetadata(true, 0L, 1280, 720).isSuccess)

        assertTrue(MediaImportValidator.validateImageDimensions(1080, 1920).isSuccess)
        assertTrue(MediaImportValidator.validateImageDimensions(0, 1920).isFailure)
        assertTrue(MediaImportValidator.validateImageDimensions(1080, 0).isFailure)
    }

    @Test
    fun `MediaSampleFlagMapper translates sync and partial flags without leaking encrypted or EOS bits`() {
        val sampleSync = 1
        val sampleEncrypted = 2
        val samplePartial = 4
        val bufferKeyFrame = 1
        val bufferPartial = 8

        assertEquals(
            0,
            MediaSampleFlagMapper.mapFlags(sampleEncrypted, sampleSync, samplePartial, bufferKeyFrame, bufferPartial)
        )
        assertEquals(
            bufferKeyFrame,
            MediaSampleFlagMapper.mapFlags(sampleSync, sampleSync, samplePartial, bufferKeyFrame, bufferPartial)
        )
        assertEquals(
            bufferPartial,
            MediaSampleFlagMapper.mapFlags(samplePartial, sampleSync, samplePartial, bufferKeyFrame, bufferPartial)
        )
        assertEquals(
            bufferKeyFrame or bufferPartial,
            MediaSampleFlagMapper.mapFlags(
                sampleSync or sampleEncrypted or samplePartial,
                sampleSync,
                samplePartial,
                bufferKeyFrame,
                bufferPartial
            )
        )
    }

    @Test
    fun `CrashReportStore formatErrorSummary unwraps nested causes and ignores @UNSET`() {
        val root = IllegalArgumentException("width and height must be > 0")
        val wrapped = RuntimeException("@UNSET", root)
        val top = IllegalStateException("   ", wrapped)

        val summary = CrashReportStore.formatErrorSummary(top, "Fallback")
        assertEquals("width and height must be > 0 (IllegalArgumentException)", summary)

        val unsetOnly = RuntimeException("@UNSET")
        assertEquals("Export fallback", CrashReportStore.formatErrorSummary(unsetOnly, "Export fallback"))

        val exportMsg = CrashReportStore.formatExportError("ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED", wrapped)
        assertEquals(
            "width and height must be > 0 (IllegalArgumentException) (ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED)",
            exportMsg
        )
        assertFalse(exportMsg.startsWith("@UNSET"))
    }

    @Test
    fun `resolveFilmstripSampleTimes stays inside trim range and orders monotonically`() {
        val times = TimelineRangeGuards.resolveFilmstripSampleTimes(
            trimStartMs = 90_000L,
            trimEndMs = 120_000L,
            frameCount = 8
        )
        assertEquals(8, times.size)
        assertTrue(times.all { it in 90_000L..120_000L })
        assertTrue(times.zipWithNext().all { (a, b) -> a <= b })
        assertEquals(1, TimelineRangeGuards.resolveFilmstripSampleTimes(5_000L, 5_000L, 1).size)
    }

    @Test
    fun `computeVisibleFilmstripTiles culls offscreen tiles cleanly`() {
        val visible = TimelineRangeGuards.computeVisibleFilmstripTiles(
            clipStartDp = 100f,
            clipWidthDp = 6400f, // 100 tiles of 64dp
            tileWidthDp = 64f,
            viewportStartDp = 1000f,
            viewportEndDp = 1320f,
            bufferTiles = 2
        )
        assertFalse(visible.isEmpty())
        assertTrue(visible.first >= 0)
        assertTrue(visible.last <= 99)
        assertTrue(visible.count() < 20)

        val offscreen = TimelineRangeGuards.computeVisibleFilmstripTiles(
            clipStartDp = 0f,
            clipWidthDp = 320f,
            tileWidthDp = 64f,
            viewportStartDp = 900f,
            viewportEndDp = 1200f,
            bufferTiles = 1
        )
        assertTrue(offscreen.isEmpty())
    }

    @Test
    fun `ChromaKeyMath mapBackgroundUv preserves aspect ratio for FILL and FIT`() {
        val fillPortraitInLandscape = ChromaKeyMath.mapBackgroundUv(
            u = 0.5f,
            v = 0.0f,
            inputAspect = 16f / 9f,
            bgAspect = 9f / 16f,
            fillMode = CanvasFitMode.FILL
        )
        assertEquals(0.5f, fillPortraitInLandscape.first, 0.001f)
        // Center-crop crops top/bottom of portrait image when placed in 16:9 frame
        assertTrue(fillPortraitInLandscape.second > 0.25f)

        val fitPortraitInLandscape = ChromaKeyMath.mapBackgroundUv(
            u = 0.0f,
            v = 0.5f,
            inputAspect = 16f / 9f,
            bgAspect = 9f / 16f,
            fillMode = CanvasFitMode.FIT
        )
        assertEquals(0.5f, fitPortraitInLandscape.second, 0.001f)
        // Letterbox maps left edge outside [0..1]
        assertTrue(fitPortraitInLandscape.first < 0f)
    }

    @Test
    fun `ChromaKeySettings JSON round-trip preserves VFX background fields and defaults legacy payloads`() {
        val clip = VideoClipItem(
            id = "c1",
            assetId = "a1",
            sourceUri = "file:///tmp/green.mp4",
            displayName = "green.mp4",
            mediaType = MediaType.VIDEO,
            originalDurationMs = 5_000L,
            trimStartMs = 0L,
            trimEndMs = 5_000L,
            chromaKey = ChromaKeySettings(
                enabled = true,
                keyColorArgb = 0xFF18A842L,
                tolerance = 0.34f,
                softness = 0.16f,
                backgroundImageUri = "file:///data/user/0/bg.jpg",
                backgroundImagePath = "/data/user/0/bg.jpg",
                backgroundFitMode = CanvasFitMode.FIT
            )
        )
        val encoded = TimelineProjectData.toJson(TimelineProjectData(videoClips = listOf(clip)))
        val decoded = TimelineProjectData.fromJson(encoded).videoClips.single().chromaKey
        assertTrue(decoded.enabled)
        assertTrue(decoded.hasBackgroundImage)
        assertEquals("/data/user/0/bg.jpg", decoded.backgroundImagePath)
        assertEquals("file:///data/user/0/bg.jpg", decoded.backgroundImageUri)
        assertEquals(CanvasFitMode.FIT, decoded.backgroundFitMode)

        val legacyJson = """{"videoClips":[{"id":"c1","assetId":"a1","sourceUri":"file:///tmp/a.mp4","displayName":"a.mp4","mediaType":"VIDEO","originalDurationMs":4000,"trimStartMs":0,"trimEndMs":4000,"chromaKey":{"enabled":true,"keyColorArgb":4278255360,"tolerance":0.25,"softness":0.1}}]}"""
        val legacyDecoded = TimelineProjectData.fromJson(legacyJson).videoClips.single().chromaKey
        assertTrue(legacyDecoded.enabled)
        assertFalse(legacyDecoded.hasBackgroundImage)
        assertNull(legacyDecoded.backgroundImagePath)
        assertEquals(CanvasFitMode.FILL, legacyDecoded.backgroundFitMode)
    }
}
