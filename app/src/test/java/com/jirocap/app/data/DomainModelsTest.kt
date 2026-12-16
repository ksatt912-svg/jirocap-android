package com.jirocap.app.data

import com.jirocap.app.data.local.AntiHashFilterMode
import com.jirocap.app.data.local.DelogoBox
import com.jirocap.app.data.local.DelogoMode
import com.jirocap.app.data.local.FairUseConfig
import com.jirocap.app.data.local.RenderConfigEntity
import com.jirocap.app.data.local.TitleOverlayConfig
import com.jirocap.app.data.local.TtsEngineType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DomainModelsTest {

    @Test
    fun ttsEngineListContainsStrictlyFourEnginesAndZeroElevenLabs() {
        val engines = TtsEngineType.entries
        assertEquals(4, engines.size)
        assertTrue(engines.contains(TtsEngineType.EDGE_TTS))
        assertTrue(engines.contains(TtsEngineType.NARA_OFFLINE))
        assertTrue(engines.contains(TtsEngineType.GEMINI_TTS))
        assertTrue(engines.contains(TtsEngineType.VOXCPM2))
        assertFalse(engines.any { it.name.contains("ELEVEN", ignoreCase = true) })
        assertFalse(engines.any { it.label.contains("Eleven", ignoreCase = true) })
    }

    @Test
    fun fairUseDefaultsMatchStudio99Spec() {
        val cfg = FairUseConfig()
        assertFalse(cfg.enabled)
        assertEquals(1500L, cfg.pieceDurationMs)
        assertEquals(55, cfg.keepPercent)
        assertFalse(cfg.autoFreezeEnabled)
        assertEquals(1.35f, cfg.freezeMaxSlowMo, 0.001f)
        assertFalse(cfg.shouldWarnHighKeepPercent)
        assertTrue(cfg.copy(keepPercent = 70).shouldWarnHighKeepPercent)
    }

    @Test
    fun titleOverlayFormatsMyanmarNumeralsAndCounts() {
        val title = TitleOverlayConfig(
            enabled = true,
            text = "ဇာတ်လမ်းအကျဉ်း",
            episodeTagTemplate = "အပိုင်း {mm} ({n}/{total})",
            episodeNumber = 12,
            totalEpisodes = 20
        )
        assertEquals("အပိုင်း ၁၂ (12/20)", title.formatEpisodeTag())
    }

    @Test
    fun delogoBoxesSerializeDeserializeAndCapAtFour() {
        val boxes = (1..6).map { i ->
            DelogoBox(
                id = "b$i",
                x = 0.1f * i,
                y = 0.05f,
                w = 0.2f,
                h = 0.1f,
                mode = if (i % 2 == 0) DelogoMode.GAUSSIAN_BLUR else DelogoMode.DELOGO
            )
        }
        val json = RenderConfigEntity.encodeDelogoBoxes(boxes)
        val parsed = RenderConfigEntity.decodeDelogoBoxes(json)
        assertEquals(4, parsed.size)
        assertEquals(DelogoMode.DELOGO, parsed[0].mode)
        assertEquals(DelogoMode.GAUSSIAN_BLUR, parsed[1].mode)
    }

    @Test
    fun renderConfigAndTitleDefaultToCapCutYellowStrokeAndSubtleAntiHashFilter() {
        val rc = RenderConfigEntity(projectId = "p_style")
        assertEquals(0xFFF3FF53L, rc.subtitleTextColorHex)
        assertEquals(0xFF000000L, rc.subtitleOutlineColorHex)
        assertFalse(rc.subtitleBoxEnabled)
        assertEquals(AntiHashFilterMode.SUBTLE.id, rc.antiHashFilterId)

        val title = TitleOverlayConfig()
        assertEquals(0xFFF3FF53L, title.textColorHex)
        assertEquals(0xFF000000L, title.strokeColorHex)

        assertEquals(AntiHashFilterMode.OFF, AntiHashFilterMode.fromId("off"))
        assertEquals(AntiHashFilterMode.WARM_CINEMA, AntiHashFilterMode.fromId("warm"))
        assertEquals(AntiHashFilterMode.SUBTLE, AntiHashFilterMode.fromId("unknown_id"))
    }
}
