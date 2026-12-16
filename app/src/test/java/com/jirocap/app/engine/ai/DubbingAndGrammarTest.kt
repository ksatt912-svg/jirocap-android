package com.jirocap.app.engine.ai

import com.jirocap.app.data.local.CastCharacter
import com.jirocap.app.data.local.SegmentEntity
import com.jirocap.app.data.local.TtsEngineType
import com.jirocap.app.data.local.VoiceProfileEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DubbingAndGrammarTest {

    @Test
    fun burmeseGrammarAuditorFlagsBannedEndingsLiteraryMetaAndForeignScripts() {
        val badAudience = BurmeseGrammarAuditor.auditRecapLine("သူက ဓားဆွဲထုတ်လိုက်ပါတယ်ခင်ဗျာ။")
        assertTrue(badAudience.any { it.contains("audience-address") })

        val badInternalAudience = BurmeseGrammarAuditor.auditRecapLine("အဲ့ဒါ ကြောက်စရာကောင်းတယ်နော်။ နောက်တော့ သူ ထွက်ပြေးသွားတယ်။")
        assertTrue("Must catch sentence-internal audience particle", badInternalAudience.any { it.contains("audience-address") })

        val badLiterary = BurmeseGrammarAuditor.auditRecapLine("ထို့နောက် သူသည် အိမ်ပြန်သွားခဲ့သည်။")
        assertTrue(badLiterary.any { it.contains("literary") })

        val badStandaloneThee = BurmeseGrammarAuditor.auditRecapLine("သူသည် အခန်းထဲ ဝင်သွားတယ်။")
        assertTrue("Must catch standalone literary သည်", badStandaloneThee.any { it.contains("literary") })

        val badStandaloneHto = BurmeseGrammarAuditor.auditRecapLine("ထိုလူက တံခါးပိတ်လိုက်တယ်။")
        assertTrue("Must catch standalone literary ထို", badStandaloneHto.any { it.contains("literary") })

        val goodSitDown = BurmeseGrammarAuditor.auditRecapLine("သူက ထိုင်ခုံမှာ ဝင်ထိုင်ပြီး စကားစပြောလိုက်တယ်။")
        assertTrue("Must NOT false-positive on ထိုင် (sit): $goodSitDown", goodSitDown.isEmpty())

        val badMeta = BurmeseGrammarAuditor.auditRecapLine("ဒီမြင်ကွင်းမှာ ဘုရင်ကြီးကို ပြထားပါတယ်။")
        assertTrue(badMeta.any { it.contains("camera") })

        val badConsecutive = BurmeseGrammarAuditor.auditRecapLine(
            "သူက တံခါးဖွင့်လိုက်ပါတယ်။",
            previousLine = "မင်းသားက အခန်းရှေ့ရောက်လာပါတယ်။"
        )
        assertTrue(badConsecutive.any { it.contains("ပါတယ်") })

        val goodLine = BurmeseGrammarAuditor.auditRecapLine(
            "ဘုရင်က အစောင့်ရဲ့ ခါးကဓားကို ဆွဲထုတ်ပြီး လီယိကို ချိန်လိုက်တော့တယ်။"
        )
        assertTrue(goodLine.isEmpty())
    }

    @Test
    fun dubbingPronounAuditorCatchesGenderLeakWithoutFalsePositivesOnNormalWords() {
        val maleBad = BurmeseGrammarAuditor.auditDubbingPronouns("ရှင် ဘာလို့ ဒီကိုလာတာလဲ", "male")
        assertFalse(maleBad.isEmpty())

        val femaleBad = BurmeseGrammarAuditor.auditDubbingPronouns("ကျွန်တော် မသိဘူး ခင်ဗျား", "female")
        assertFalse(femaleBad.isEmpty())

        val maleGood = BurmeseGrammarAuditor.auditDubbingPronouns("ကျွန်တော် ခင်ဗျားကို ရှင်းပြပါမယ်", "male")
        assertTrue("Must NOT false-positive on ရှင်းပြ for male speaker: $maleGood", maleGood.isEmpty())

        val maleAlive = BurmeseGrammarAuditor.auditDubbingPronouns("သူ အသက်ရှင်နေသေးတယ်", "male")
        assertTrue("Must NOT false-positive on အသက်ရှင် for male speaker: $maleAlive", maleAlive.isEmpty())

        val femaleGood = BurmeseGrammarAuditor.auditDubbingPronouns("ကျွန်မ ရှင့်ကို မယုံတော့ဘူး ဗျူဟာပြောင်းမယ်", "female")
        assertTrue("Must NOT false-positive on ဗျူဟာ for female speaker: $femaleGood", femaleGood.isEmpty())
    }

    @Test
    fun dubbingVoiceCastingMapsMaleFemaleUnsureAndHonorsSplitVoicesFalse() {
        val voices = listOf(
            VoiceProfileEntity("edge_f", TtsEngineType.EDGE_TTS.id, "Nilar", "female", "my-MM-NilarNeural"),
            VoiceProfileEntity("edge_m", TtsEngineType.EDGE_TTS.id, "Thiha", "male", "my-MM-ThihaNeural")
        )
        val segments = listOf(
            SegmentEntity(projectId = "p1", orderIndex = 0, startMs = 0, endMs = 2000, speakerId = "S1", speakerGender = "male"),
            SegmentEntity(projectId = "p1", orderIndex = 1, startMs = 2000, endMs = 4000, speakerId = "S2", speakerGender = "female"),
            SegmentEntity(projectId = "p1", orderIndex = 2, startMs = 4000, endMs = 6000, speakerId = "S3", speakerGender = "unsure")
        )
        val cast = listOf(
            CastCharacter("S1", "Hero", "ဟီးရိုး", emptyList(), "male"),
            CastCharacter("S2", "Heroine", "ဟီးရိုးမ", emptyList(), "female"),
            CastCharacter("S3", "Crowd", "လူအုပ်", emptyList(), "unsure")
        )
        val mapped = DubbingStudioEngine.assignCastVoices(
            segments = segments,
            cast = cast,
            availableVoices = voices,
            unsureFallbackVoiceId = "my-MM-ThihaNeural",
            splitVoices = true
        )
        assertEquals("my-MM-ThihaNeural", mapped.updatedSegments[0].assignedVoiceId)
        assertEquals("my-MM-NilarNeural", mapped.updatedSegments[1].assignedVoiceId)
        assertEquals("my-MM-ThihaNeural", mapped.updatedSegments[2].assignedVoiceId)

        val singleVoice = DubbingStudioEngine.assignCastVoices(
            segments = segments,
            cast = cast,
            availableVoices = voices,
            unsureFallbackVoiceId = "my-MM-NilarNeural",
            splitVoices = false,
            singleVoiceId = "my-MM-NilarNeural"
        )
        assertTrue(singleVoice.updatedSegments.all { it.assignedVoiceId == "my-MM-NilarNeural" })
    }

    @Test
    fun resolvePreferredGenderVoicesPrefersBurmeseNativeAndExplicitPicks() {
        val mixedVoices = listOf(
            VoiceProfileEntity("edge_en_m", TtsEngineType.EDGE_TTS.id, "Andrew EN", "male", "en-US-AndrewMultilingualNeural"),
            VoiceProfileEntity("edge_en_f", TtsEngineType.EDGE_TTS.id, "Ava EN", "female", "en-US-AvaMultilingualNeural"),
            VoiceProfileEntity("edge_my_f", TtsEngineType.EDGE_TTS.id, "Nilar", "female", "my-MM-NilarNeural"),
            VoiceProfileEntity("edge_my_m", TtsEngineType.EDGE_TTS.id, "Thiha", "male", "my-MM-ThihaNeural")
        )

        val (defaultMale, defaultFemale) = DubbingStudioEngine.resolvePreferredGenderVoices(
            availableVoices = mixedVoices,
            unsureFallbackVoiceId = "my-MM-NilarNeural"
        )
        assertEquals("my-MM-ThihaNeural", defaultMale)
        assertEquals("my-MM-NilarNeural", defaultFemale)

        val (explicitMale, explicitFemale) = DubbingStudioEngine.resolvePreferredGenderVoices(
            availableVoices = mixedVoices,
            preferredMaleVoiceId = "en-US-AndrewMultilingualNeural",
            preferredFemaleVoiceId = "en-US-AvaMultilingualNeural",
            unsureFallbackVoiceId = "my-MM-NilarNeural"
        )
        assertEquals("en-US-AndrewMultilingualNeural", explicitMale)
        assertEquals("en-US-AvaMultilingualNeural", explicitFemale)
    }

    @Test
    fun vocalAttenuationDspPreservesAmbienceInDualMonoAudio() {
        val dualMono = ShortArray(2000) { i ->
            val frame = i / 2
            ((kotlin.math.sin(frame * 0.25) * 10_000.0).toInt()).toShort()
        }
        val attenuated = com.jirocap.app.engine.audio.VocalAttenuationDsp.attenuateStereoCenterVocals(
            interleavedStereo = dualMono,
            vocalSuppression = 0.85f
        )
        assertEquals(1000, attenuated.size)
        val peak = attenuated.maxOf { kotlin.math.abs(it.toInt()) }
        assertTrue("Dual-mono residual ambience must not collapse to silence (peak=$peak)", peak > 500)
    }
}
