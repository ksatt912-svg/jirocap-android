package com.jirocap.app.engine.video

import com.jirocap.app.data.local.AspectRatioMode
import com.jirocap.app.data.local.CropConfig
import com.jirocap.app.data.local.DelogoBox
import com.jirocap.app.data.local.DelogoMode
import com.jirocap.app.data.local.ScaleFitMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DelogoCoordinateMathTest {

    @Test
    fun identityCropMapsPreviewBoxUnchanged() {
        val box = DelogoBox(x = 0.70f, y = 0.05f, w = 0.20f, h = 0.10f, mode = DelogoMode.DELOGO)
        val mapped = DelogoCoordinateMath.previewToSource(
            box = box,
            crop = CropConfig(),
            srcW = 1920,
            srcH = 1080,
            outW = 1920,
            outH = 1080
        )!!
        assertEquals(0.70f, mapped.x, 0.005f)
        assertEquals(0.05f, mapped.y, 0.005f)
        assertEquals(0.20f, mapped.w, 0.005f)
        assertEquals(0.10f, mapped.h, 0.005f)
    }

    @Test
    fun mirroredPreviewBoxInvertsHorizontallyIntoSourceSpace() {
        val box = DelogoBox(x = 0.10f, y = 0.10f, w = 0.20f, h = 0.10f)
        val mapped = DelogoCoordinateMath.previewToSource(
            box = box,
            crop = CropConfig(mirrorVideoOnly = true),
            srcW = 1280,
            srcH = 720,
            outW = 1280,
            outH = 720
        )!!
        // [0.10..0.30] mirrored becomes [0.70..0.90]
        assertEquals(0.70f, mapped.x, 0.005f)
        assertEquals(0.20f, mapped.w, 0.005f)
        assertEquals(0.10f, mapped.y, 0.005f)
    }

    @Test
    fun zoomedPortraitFillCropMapsCenterBoxWithoutNanOrOutOfBounds() {
        val box = DelogoBox(x = 0.30f, y = 0.40f, w = 0.40f, h = 0.20f)
        val crop = CropConfig(
            aspectRatio = AspectRatioMode.PORTRAIT_9_16,
            scaleMode = ScaleFitMode.FILL_CROP,
            zoom = 1.5f,
            panX = 0.1f,
            panY = -0.05f,
            mirrorVideoOnly = true
        )
        val mapped = DelogoCoordinateMath.previewToSource(
            box = box,
            crop = crop,
            srcW = 1920,
            srcH = 1080,
            outW = 720,
            outH = 1280
        )!!
        assertTrue(mapped.x in 0f..1f)
        assertTrue(mapped.y in 0f..1f)
        assertTrue(mapped.w > 0.01f && mapped.x + mapped.w <= 1.001f)
        assertTrue(mapped.h > 0.01f && mapped.y + mapped.h <= 1.001f)
    }

    @Test
    fun boxInFitBlurLetterboxPaddingReturnsNullInsteadOfEdgeArtifact() {
        // 16:9 landscape video fit inside 9:16 portrait canvas: top 34% is pure blur letterbox
        val topLetterbox = DelogoBox(x = 0.20f, y = 0.02f, w = 0.40f, h = 0.10f)
        val crop = CropConfig(
            aspectRatio = AspectRatioMode.PORTRAIT_9_16,
            scaleMode = ScaleFitMode.FIT_BLUR
        )
        val mapped = DelogoCoordinateMath.previewToSource(
            box = topLetterbox,
            crop = crop,
            srcW = 1920,
            srcH = 1080,
            outW = 720,
            outH = 1280
        )
        assertNull("Box purely inside letterbox bar must be skipped", mapped)
    }

    @Test
    fun nanAndInfiniteInputsAreSanitizedSafely() {
        val nanBox = DelogoBox(x = Float.NaN, y = Float.POSITIVE_INFINITY, w = Float.NaN, h = Float.NEGATIVE_INFINITY)
        val nanCrop = CropConfig(zoom = Float.NaN, panX = Float.POSITIVE_INFINITY, panY = Float.NaN)
        val mapped = DelogoCoordinateMath.previewToSource(
            box = nanBox,
            crop = nanCrop,
            srcW = 1280,
            srcH = 720,
            outW = 1280,
            outH = 720
        )
        assertNotNull(mapped)
        assertTrue(mapped!!.x.isFinite() && mapped.y.isFinite() && mapped.w.isFinite() && mapped.h.isFinite())
    }
}
