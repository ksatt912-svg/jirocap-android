package com.jirocap.app.engine.ai

import com.jirocap.app.data.local.CastCharacter
import com.jirocap.app.data.local.ContinuityState
import com.jirocap.app.data.local.NarratorPov
import com.jirocap.app.data.local.RecapBudgetMode
import com.jirocap.app.data.local.ScriptWritingConfig
import com.jirocap.app.data.local.SegmentEntity
import com.jirocap.app.data.local.TellingStyleMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OriginalRecapEngineTest {

    @Test
    fun stage1PromptAndParserSupportMixedBeatsAndActorsTargets() {
        val prompt = OriginalRecapEngine.buildStage1ClipPrompt(
            clipStartMs = 55_000L,
            clipDurationMs = 55_000L,
            recentBeats = emptyList(),
            storyMemory = "Hero entered the palace"
        )
        assertTrue(prompt.contains("There is NO Whisper transcript"))
        assertTrue(prompt.contains("dialogue`, `visual`, or `mixed`"))
        assertTrue(prompt.contains("actors/targets"))

        val raw = """
            ```json
            {
              "beats": [
                {
                  "start_sec": 2.0,
                  "end_sec": 7.5,
                  "kind": "mixed",
                  "source_dialogue": "Stop right there!",
                  "dialogue_meaning": "He orders him to stop immediately",
                  "speaker": "CHAR_001",
                  "visual_action": "Draws sword and blocks the doorway",
                  "actors": ["CHAR_001"],
                  "targets": ["CHAR_002"]
                }
              ],
              "characters": [
                {"id": "CHAR_001", "name": "Li Yi", "role_hint": "Guard Captain", "look": "black armor"}
              ]
            }
            ```
        """.trimIndent()
        val parsed = OriginalRecapEngine.parseStage1ClipJson(raw, clipStartMs = 55_000L, projectId = "p1")
        assertEquals(1, parsed.beats.size)
        assertEquals("mixed", parsed.beats[0].beatKind)
        assertEquals(57_000L, parsed.beats[0].startMs)
        assertEquals(62_500L, parsed.beats[0].endMs)
        assertEquals("CHAR_001", parsed.beats[0].speakerId)
        assertEquals(1, parsed.characters.size)
    }

    @Test
    fun stage2CastingParserUnifiesCastIdsWithBurmeseNameMy() {
        val raw = """
            {
              "cast": [
                {"cast_id": "P001", "name": "Li Yi", "name_my": "လီယိ", "other_names": ["Captain"], "gender": "male", "look": "black armor", "role": "Guard"}
              ],
              "mapping": [
                {"clip": 0, "id": "CHAR_001", "cast_id": "P001"}
              ]
            }
        """.trimIndent()
        val res = OriginalRecapEngine.parseStage2CastingJson(raw)
        assertEquals(1, res.cast.size)
        assertEquals("P001", res.cast[0].castId)
        assertEquals("လီယိ", res.cast[0].nameMy)
        assertEquals("P001", res.mapping[0 to "CHAR_001"])
    }

    @Test
    fun stage3BudgetComputationEnforcesMediumDetailOnePointFourXMinTwoPointFiveSec() {
        val shortBudget = OriginalRecapEngine.computeBeatBudget(1.0f, RecapBudgetMode.MEDIUM_DETAIL)
        assertEquals(2.5f, shortBudget.sayWithinSec, 0.01f)

        val normalBudget = OriginalRecapEngine.computeBeatBudget(4.0f, RecapBudgetMode.MEDIUM_DETAIL)
        assertEquals(5.6f, normalBudget.sayWithinSec, 0.01f)

        val condensedBudget = OriginalRecapEngine.computeBeatBudget(6.0f, RecapBudgetMode.CONDENSED)
        assertEquals(3.0f, condensedBudget.sayWithinSec, 0.01f)
    }

    @Test
    fun stage4NarratorAndRepairPromptPreserveLedgerAndAcceptedFragments() {
        val segs = listOf(
            SegmentEntity(
                projectId = "p1",
                orderIndex = 0,
                beatId = "B001",
                startMs = 0L,
                endMs = 4000L,
                dialogueMeaning = "The king draws his sword",
                visualAction = "Draws sword",
                afterSkippedEvidence = "Guards arrived earlier",
                introduceCastIdsJson = """["P001"]"""
            )
        )
        val prompt = OriginalRecapEngine.buildStage4NarratorPrompt(
            beats = segs,
            cast = listOf(CastCharacter("P001", "Li Yi", "လီယိ", emptyList(), "male", "armor", "guard")),
            ledger = listOf(ContinuityState("King entered hall", "King holds sword", listOf("Betrayal exposed"), listOf("Who sent assassin?"))),
            tailPreviousSection = "အခန်းထဲ ဝင်လိုက်တဲ့အချိန်",
            config = ScriptWritingConfig(
                tellingStyle = TellingStyleMode.GRIPPING_TENSE,
                budgetMode = RecapBudgetMode.TO_THE_POINT,
                pov = NarratorPov.THIRD_PERSON
            )
        )
        assertTrue(prompt.contains("WRITTEN CONTINUITY LEDGER"))
        assertTrue(prompt.contains("TAIL OF PREVIOUS WRITTEN SECTION"))
        assertTrue(prompt.contains("after_skipped"))
        assertTrue(prompt.contains("introduce"))
        assertTrue(prompt.contains("Gripping and tense"))

        val repair = OriginalRecapEngine.buildStage4RepairPrompt(
            rejectedReasons = mapOf("B002" to "banned ending ခင်ဗျာ"),
            acceptedFragments = mapOf("B001" to "ဘုရင်က ဓားဆွဲထုတ်လိုက်ပြီး")
        )
        assertTrue(repair.contains("YOUR PREVIOUS ANSWER WAS REJECTED"))
        assertTrue(repair.contains("ALREADY ACCEPTED FRAGMENTS"))
        assertTrue(repair.contains("B002"))
    }
}
