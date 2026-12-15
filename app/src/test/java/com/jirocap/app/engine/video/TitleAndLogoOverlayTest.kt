package com.jirocap.app.engine.video

import com.jirocap.app.data.local.LogoOverlayConfig
import com.jirocap.app.data.local.RenderConfigEntity
import com.jirocap.app.data.local.TitleOverlayConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TitleAndLogoOverlayTest {

    @Test
    fun legacyTitleJsonSanitizesMissingWidthAndAlignment() {
        // Older saved projects won't have maxWidthFraction or textAlign in JSON
        val legacyJson = """{"enabled":true,"text":"Test Title","fontSizeSp":14.0,"posX":0.35,"posY":0.08}"""
        val parsed = RenderConfigEntity.decodeTitleConfig(legacyJson)
        assertTrue(parsed.enabled)
        assertEquals("Test Title", parsed.text)
        assertEquals(14f, parsed.fontSizeSp, 0.01f)
        assertEquals(0.72f, parsed.maxWidthFraction, 0.001f)
        assertEquals("center", parsed.textAlign)
    }

    @Test
    fun titleConfigClampsCompactFontSizesAndBounds() {
        val cfg = TitleOverlayConfig(
            enabled = true,
            text = "Line 1\nLine 2",
            fontSizeSp = 11f,
            maxWidthFraction = 0.65f,
            textAlign = "left",
            posX = 0.01f,
            posY = 0.99f
        ).sanitized()
        assertEquals(11f, cfg.fontSizeSp, 0.01f)
        assertEquals(0.65f, cfg.maxWidthFraction, 0.01f)
        assertEquals("left", cfg.textAlign)
        assertEquals(0.04f, cfg.posX, 0.001f)
        assertEquals(0.96f, cfg.posY, 0.001f)
    }

    @Test
    fun logoConfigRoundTripsAndHandlesEmptyJsonSafely() {
        val empty = RenderConfigEntity.decodeLogoConfig("{}")
        assertFalse(empty.enabled)
        assertEquals(0.14f, empty.sizeFraction, 0.001f)
        assertEquals(0.94f, empty.opacity, 0.001f)

        val logo = LogoOverlayConfig(
            enabled = true,
            imagePath = "/data/local/logo.png",
            sizeFraction = 0.16f,
            opacity = 0.88f,
            posX = 0.87f,
            posY = 0.10f
        )
        val json = RenderConfigEntity.encodeLogoConfig(logo)
        val decoded = RenderConfigEntity.decodeLogoConfig(json)
        assertTrue(decoded.enabled)
        assertEquals("/data/local/logo.png", decoded.imagePath)
        assertEquals(0.16f, decoded.sizeFraction, 0.001f)
        assertEquals(0.88f, decoded.opacity, 0.001f)
        assertEquals(0.87f, decoded.posX, 0.001f)
        assertEquals(0.10f, decoded.posY, 0.001f)
    }

    @Test
    fun clampNormalizedCenterKeepsOverlayInsideSafeFrameMargins() {
        // 400x100 box inside 1080x1920 frame with 5.5% frame margin
        val (xTopLeft, yTopLeft) = OverlayPositionMath.clampNormalizedCenter(
            posX = 0.0f,
            posY = 0.0f,
            boxW = 400,
            boxH = 100,
            frameW = 1080,
            frameH = 1920,
            safeMargin = 0.055f
        )
        val leftEdge = xTopLeft - (400f / 1080f) * 0.5f
        val topEdge = yTopLeft - (100f / 1920f) * 0.5f
        assertTrue("Left edge $leftEdge must stay >= 0.055", leftEdge >= 0.0549f)
        assertTrue("Top edge $topEdge must stay >= 0.055", topEdge >= 0.0549f)

        val (xBotRight, yBotRight) = OverlayPositionMath.clampNormalizedCenter(
            posX = 1.0f,
            posY = 1.0f,
            boxW = 400,
            boxH = 100,
            frameW = 1080,
            frameH = 1920,
            safeMargin = 0.055f
        )
        val rightEdge = xBotRight + (400f / 1080f) * 0.5f
        val bottomEdge = yBotRight + (100f / 1920f) * 0.5f
        assertTrue("Right edge $rightEdge must stay <= 0.945", rightEdge <= 0.9451f)
        assertTrue("Bottom edge $bottomEdge must stay <= 0.945", bottomEdge <= 0.9451f)
    }
}
