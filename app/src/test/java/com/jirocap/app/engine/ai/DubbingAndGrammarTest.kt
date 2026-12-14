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

        val badLiterary = BurmeseGrammarAuditor.auditRecapLine("ထို့နောက် သူသည် အိမ်ပြန်သွားခဲ့သည်။")
        assertTrue(badLiterary.any { it.contains("literary") })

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
    fun dubbingPronounAuditorCatchesGenderLeakAndAllowsValidLines() {
        val maleBad = BurmeseGrammarAuditor.auditDubbingPronouns("ရှင် ဘာလို့ ဒီကိုလာတာလဲ", "male")
        assertFalse(maleBad.isEmpty())

        val femaleBad = BurmeseGrammarAuditor.auditDubbingPronouns("ကျွန်တော် မသိဘူး ခင်ဗျား", "female")
        assertFalse(femaleBad.isEmpty())

        val maleGood = BurmeseGrammarAuditor.auditDubbingPronouns("ကျွန်တော် ခင်ဗျားကို သတိပေးပြီးသားပဲ", "male")
        assertTrue(maleGood.isEmpty())

        val femaleGood = BurmeseGrammarAuditor.auditDubbingPronouns("ကျွန်မ ရှင့်ကို မယုံတော့ဘူး", "female")
        assertTrue(femaleGood.isEmpty())
    }

    @Test
    fun dubbingVoiceCastingMapsMaleFemaleAndUnsureFallback() {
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
            unsureFallbackVoiceId = "my-MM-ThihaNeural"
        )
        assertEquals("my-MM-ThihaNeural", mapped.updatedSegments[0].assignedVoiceId)
        assertEquals("my-MM-NilarNeural", mapped.updatedSegments[1].assignedVoiceId)
        assertEquals("my-MM-ThihaNeural", mapped.updatedSegments[2].assignedVoiceId)
    }
}
