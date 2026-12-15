package com.jirocap.app.engine.video

import com.jirocap.app.data.local.AspectRatioMode
import com.jirocap.app.data.local.ExportResolution
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoOrientationUtilsTest {

    @Test
    fun normalizeRotationDegreesMapsStandardAndWrappedAngles() {
        assertEquals(0, VideoOrientationUtils.normalizeRotationDegrees(0))
        assertEquals(90, VideoOrientationUtils.normalizeRotationDegrees(90))
        assertEquals(180, VideoOrientationUtils.normalizeRotationDegrees(180))
        assertEquals(270, VideoOrientationUtils.normalizeRotationDegrees(270))
        assertEquals(0, VideoOrientationUtils.normalizeRotationDegrees(360))
        assertEquals(270, VideoOrientationUtils.normalizeRotationDegrees(-90))
        assertEquals(90, VideoOrientationUtils.normalizeRotationDegrees(-270))
        assertEquals(90, VideoOrientationUtils.normalizeRotationDegrees(450))
    }

    @Test
    fun resolveDisplayDimensionsSwapsRotatedPortraitToUpright9By16() {
        // Phone-recorded or Media3-landscape-encoded 9:16 portrait (1920x1080 + rotation=90/270)
        assertEquals(1080 to 1920, VideoOrientationUtils.resolveDisplayDimensions(1920, 1080, 90))
        assertEquals(1080 to 1920, VideoOrientationUtils.resolveDisplayDimensions(1920, 1080, 270))
        // Already physically upright 9:16 portrait (1080x1920 + rotation=0)
        assertEquals(1080 to 1920, VideoOrientationUtils.resolveDisplayDimensions(1080, 1920, 0))
    }

    @Test
    fun resolveDisplayDimensionsPreserves16By9LandscapeForAllRotations() {
        // Standard 16:9 landscape (rotation=0 or 180)
        assertEquals(1920 to 1080, VideoOrientationUtils.resolveDisplayDimensions(1920, 1080, 0))
        assertEquals(1920 to 1080, VideoOrientationUtils.resolveDisplayDimensions(1920, 1080, 180))
        // 16:9 landscape stored with 90/270 metadata (1080x1920 + rotation=90/270)
        assertEquals(1920 to 1080, VideoOrientationUtils.resolveDisplayDimensions(1080, 1920, 90))
        assertEquals(1920 to 1080, VideoOrientationUtils.resolveDisplayDimensions(1080, 1920, 270))
    }

    @Test
    fun portraitAndLandscapeExportSizesStayUprightForOriginalAndExplicitRatios() {
        // 1. Portrait 9:16 input stored sideways (1920x1080 rot=90) -> ORIGINAL 720p must be 720x1280 portrait
        val (pW, pH) = VideoOrientationUtils.resolveDisplayDimensions(1920, 1080, 90)
        assertEquals(720 to 1280, DelogoCoordinateMath.resolveOutputSize(pW, pH, AspectRatioMode.ORIGINAL, ExportResolution.HD_720P))
        assertTrue(VideoOrientationUtils.isPortraitOutput(pW, pH, AspectRatioMode.ORIGINAL, ExportResolution.HD_720P))

        // 2. Landscape 16:9 input (1920x1080 rot=0) -> ORIGINAL 720p & 1080p must stay landscape (never sideways!)
        val (lW, lH) = VideoOrientationUtils.resolveDisplayDimensions(1920, 1080, 0)
        assertEquals(1280 to 720, DelogoCoordinateMath.resolveOutputSize(lW, lH, AspectRatioMode.ORIGINAL, ExportResolution.HD_720P))
        assertEquals(1920 to 1080, DelogoCoordinateMath.resolveOutputSize(lW, lH, AspectRatioMode.ORIGINAL, ExportResolution.FHD_1080P))
        assertFalse(VideoOrientationUtils.isPortraitOutput(lW, lH, AspectRatioMode.ORIGINAL, ExportResolution.HD_720P))

        // 3. Landscape 16:9 stored with rot=90 (1080x1920 rot=90) -> ORIGINAL 720p must be 1280x720 landscape
        val (lrW, lrH) = VideoOrientationUtils.resolveDisplayDimensions(1080, 1920, 90)
        assertEquals(1280 to 720, DelogoCoordinateMath.resolveOutputSize(lrW, lrH, AspectRatioMode.ORIGINAL, ExportResolution.HD_720P))
        assertFalse(VideoOrientationUtils.isPortraitOutput(lrW, lrH, AspectRatioMode.ORIGINAL, ExportResolution.HD_720P))

        // 4. Explicit aspect overrides: 16:9 -> 9:16 is portrait, 9:16 -> 16:9 is landscape
        assertEquals(720 to 1280, DelogoCoordinateMath.resolveOutputSize(lW, lH, AspectRatioMode.PORTRAIT_9_16, ExportResolution.HD_720P))
        assertTrue(VideoOrientationUtils.isPortraitOutput(lW, lH, AspectRatioMode.PORTRAIT_9_16, ExportResolution.HD_720P))
        assertEquals(1280 to 720, DelogoCoordinateMath.resolveOutputSize(pW, pH, AspectRatioMode.LANDSCAPE_16_9, ExportResolution.HD_720P))
        assertFalse(VideoOrientationUtils.isPortraitOutput(pW, pH, AspectRatioMode.LANDSCAPE_16_9, ExportResolution.HD_720P))
    }

    @Test
    fun encoderCompatibilityErrorDetectsOnlyEncoderErrors() {
        assertTrue(VideoOrientationUtils.isEncoderCompatibilityError(4001))
        assertTrue(VideoOrientationUtils.isEncoderCompatibilityError(4002))
        assertTrue(VideoOrientationUtils.isEncoderCompatibilityError(4003))
        assertFalse(VideoOrientationUtils.isEncoderCompatibilityError(7001))
        assertFalse(VideoOrientationUtils.isEncoderCompatibilityError(3001))
    }
}
