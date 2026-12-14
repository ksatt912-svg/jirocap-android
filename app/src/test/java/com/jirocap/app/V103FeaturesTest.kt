package com.jirocap.app

import com.jirocap.app.data.local.CropConfig
import com.jirocap.app.data.local.DelogoBox
import com.jirocap.app.data.local.FrameStyleMode
import com.jirocap.app.data.settings.AppSettings
import com.jirocap.app.engine.ai.ApiKeyRotator
import com.jirocap.app.engine.ai.GeminiModelCatalog
import com.jirocap.app.engine.video.DelogoCoordinateMath
import com.jirocap.app.engine.video.GlassFrameSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class V103FeaturesTest {

    @Before
    fun resetRotator() {
        ApiKeyRotator.clearCooldowns()
    }

    @Test
    fun appSettingsSupportsUnlimitedGeminiKeysAndActiveDefaults() {
        val raw = (1..35).joinToString("\n") { "AQ.key_$it" }
        val settings = AppSettings(geminiKeysRaw = raw)
        assertEquals(35, settings.geminiKeyList().size)
        assertEquals("gemini-3.5-flash-lite", settings.geminiTextModel)
        assertEquals("gemini-flash-lite-latest", settings.geminiFallbackModel)
        assertEquals("gemini-3.8-flash-tts", settings.geminiTtsModel)
        assertFalse(settings.geminiFallbackModel.contains("2.0-flash"))
        assertTrue(GeminiModelCatalog.curatedTextModels.any { it.id == "gemini-3.5-flash-lite" })
        assertTrue(GeminiModelCatalog.curatedTtsModels.any { it.id == "gemini-3.8-flash-tts" })
    }

    @Test
    fun apiKeyRotatorRotatesBeyondTwentyKeysWithPerModelCooldowns() {
        val keys = (1..25).map { "KEY_$it" }
        val picked = (1..25).mapNotNull { ApiKeyRotator.pickNextKey(keys, model = "gemini-3.5-flash-lite") }.toSet()
        assertEquals(25, picked.size)

        // Rate-limiting KEY_1 on model A must NOT block KEY_1 on model B
        val now = 1_000_000L
        ApiKeyRotator.markRateLimited("KEY_1", model = "gemini-3.8-flash", cooldownMs = 60_000L, nowMs = now)
        val pickModelA = ApiKeyRotator.pickNextKey(listOf("KEY_1", "KEY_2"), model = "gemini-3.8-flash", nowMs = now + 1000L)
        assertEquals("KEY_2", pickModelA)

        val pickModelB = ApiKeyRotator.pickNextKey(
            listOf("KEY_1", "KEY_2"),
            model = "gemini-3.5-flash-lite",
            excludeKeys = setOf("KEY_2"),
            nowMs = now + 1000L
        )
        assertEquals("KEY_1", pickModelB)

        // Invalid key is blocked globally across all models
        ApiKeyRotator.markInvalid("KEY_1", nowMs = now)
        val afterInvalid = ApiKeyRotator.pickNextKey(listOf("KEY_1", "KEY_2"), model = "gemini-3.5-flash-lite", nowMs = now + 1000L)
        assertEquals("KEY_2", afterInvalid)

        assertTrue(ApiKeyRotator.isQuotaZeroError("Quota exceeded for metric ... limit: 0, model: gemini-3.1-pro"))
        assertFalse(ApiKeyRotator.isQuotaZeroError("HTTP 429 rate limit exceeded, retry in 20s"))
    }

    @Test
    fun delogoBoxAllowsThinOnePointFivePercentHeightWithoutInflation() {
        val thinBox = DelogoBox(x = 0.05f, y = 0.88f, w = 0.90f, h = 0.015f).clamped()
        assertEquals(0.015f, thinBox.h, 0.0001f)

        val mapped = DelogoCoordinateMath.previewToSource(
            box = thinBox,
            crop = CropConfig(),
            srcW = 1920,
            srcH = 1080,
            outW = 1920,
            outH = 1080
        )!!
        assertEquals(0.015f, mapped.h, 0.002f)
    }

    @Test
    fun livingGlassFrameSpecsMatchStudioMaxThreeLayerPresets() {
        val living = GlassFrameSpec.forStyle(FrameStyleMode.GLASS_LIVING)
        val frosted = GlassFrameSpec.forStyle(FrameStyleMode.GLASS_FROSTED)
        val obsidian = GlassFrameSpec.forStyle(FrameStyleMode.GLASS_DARK)
        assertNotNull(living)
        assertNotNull(frosted)
        assertNotNull(obsidian)
        assertNull(GlassFrameSpec.forStyle(FrameStyleMode.SOLID_BORDER))

        assertTrue(living!!.outerClearEnabled)
        assertEquals(1.32f, living.bgZoom, 0.001f)
        assertFalse(frosted!!.outerClearEnabled)
        assertEquals(1.35f, frosted.bgZoom, 0.001f)
        assertTrue(obsidian!!.outerClearEnabled)
        assertTrue(obsidian.darkTint >= 0.30f)
    }
}
