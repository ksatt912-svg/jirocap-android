package com.jirocap.app.engine.ai

import com.jirocap.app.data.local.CastCharacter
import com.jirocap.app.data.local.ContinuityState
import com.jirocap.app.data.local.NarratorPov
import com.jirocap.app.data.local.RecapBudgetMode
import com.jirocap.app.data.local.ScriptWritingConfig
import com.jirocap.app.data.local.SegmentEntity
import com.jirocap.app.data.local.TellingStyleMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun stage2CastingParserAndMapperUnifyIdsAcrossClips() {
        val raw = """
            {
              "cast": [
                {"cast_id": "P001", "name": "Li Yi", "name_my": "လီယိ", "other_names": ["Captain"], "gender": "male", "look": "black armor", "role": "Guard"},
                {"cast_id": "P002", "name": "Mei", "name_my": "မေ", "other_names": [], "gender": "female", "look": "red dress", "role": "Princess"}
              ],
              "mapping": [
                {"clip": 0, "id": "CHAR_001", "cast_id": "P001"},
                {"clip": 1, "id": "CHAR_009", "cast_id": "P001"},
                {"clip": 1, "id": "CHAR_010", "cast_id": "P002"}
              ]
            }
        """.trimIndent()
        val res = OriginalRecapEngine.parseStage2CastingJson(raw)
        assertEquals(2, res.cast.size)
        assertEquals("P001", res.mapping[1 to "CHAR_009"])

        val clipBeats = listOf(
            0 to SegmentEntity(projectId = "p1", orderIndex = 0, startMs = 1000L, endMs = 4000L, speakerId = "CHAR_001", actorsJson = """["CHAR_001"]""", targetsJson = "[]"),
            1 to SegmentEntity(projectId = "p1", orderIndex = 1, startMs = 60000L, endMs = 64000L, speakerId = "CHAR_009", actorsJson = """["CHAR_009"]""", targetsJson = """["CHAR_010"]""")
        )
        val mapped = OriginalRecapEngine.applyStage2CastingToBeats(clipBeats, res.mapping, res.cast)
        assertEquals("P001", mapped[0].speakerId)
        assertEquals("male", mapped[0].speakerGender)
        assertEquals("P001", mapped[1].speakerId)
        assertTrue(mapped[1].actorsJson.contains("P001"))
        assertTrue(mapped[1].targetsJson.contains("P002"))
    }

    @Test
    fun stage3BudgetComputationAndNonDestructiveSmartCacheFilter() {
        val shortBudget = OriginalRecapEngine.computeBeatBudget(1.0f, RecapBudgetMode.MEDIUM_DETAIL)
        assertEquals(2.5f, shortBudget.sayWithinSec, 0.01f)

        val normalBudget = OriginalRecapEngine.computeBeatBudget(4.0f, RecapBudgetMode.MEDIUM_DETAIL)
        assertEquals(5.6f, normalBudget.sayWithinSec, 0.01f)

        val condensedBudget = OriginalRecapEngine.computeBeatBudget(6.0f, RecapBudgetMode.CONDENSED)
        assertEquals(3.0f, condensedBudget.sayWithinSec, 0.01f)

        val beats = listOf(
            SegmentEntity(projectId = "p1", orderIndex = 0, beatId = "B1", startMs = 0, endMs = 2000, importanceScore = 2, dialogueMeaning = "Minor walk"),
            SegmentEntity(projectId = "p1", orderIndex = 1, beatId = "B2", startMs = 2000, endMs = 5000, importanceScore = 5, dialogueMeaning = "King reveals secret", speakerId = "P001")
        )
        val (allTagged, active) = OriginalRecapEngine.applyStage3BudgetFilter(beats, RecapBudgetMode.CONDENSED)
        assertEquals("Smart Cache must preserve all Stage 1 beats", 2, allTagged.size)
        assertTrue(allTagged[0].isSkipped)
        assertFalse(allTagged[1].isSkipped)
        assertEquals(1, active.size)
        assertTrue(active[0].afterSkippedEvidence.contains("Minor walk"))
    }

    @Test
    fun parsersHandleJsonNullGracefullyWithoutThrowing() {
        val nullStage1 = OriginalRecapEngine.parseStage1ClipJson("""{"beats":null,"characters":null}""", 0L, "p1")
        assertTrue(nullStage1.beats.isEmpty() && nullStage1.characters.isEmpty())

        val nullStage2 = OriginalRecapEngine.parseStage2CastingJson("""{"cast":null,"mapping":null}""")
        assertTrue(nullStage2.cast.isEmpty() && nullStage2.mapping.isEmpty())

        val nullStage3 = OriginalRecapEngine.parseStage3ScoresJson("""{"scores":null}""")
        assertTrue(nullStage3.isEmpty())

        val nullStage4 = OriginalRecapEngine.parseStage4BatchJson("""{"units":null,"continuity_state":null}""")
        assertTrue(nullStage4.units.isEmpty())
    }

    @Test
    fun stage4NarratorAndRepairPromptPreserveLedgerSourceEvidenceAndOnlyMergeRejected() {
        val b1 = SegmentEntity(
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
        val b2 = SegmentEntity(
            projectId = "p1",
            orderIndex = 1,
            beatId = "B002",
            startMs = 4000L,
            endMs = 8000L,
            dialogueMeaning = "Guard kneels",
            visualAction = "Kneels on stone floor",
            speakerId = "P001"
        )
        val cast = listOf(CastCharacter("P001", "Li Yi", "လီယိ", emptyList(), "male", "armor", "guard"))
        val cfg = ScriptWritingConfig(
            tellingStyle = TellingStyleMode.GRIPPING_TENSE,
            budgetMode = RecapBudgetMode.TO_THE_POINT,
            pov = NarratorPov.THIRD_PERSON
        )

        val prompt = OriginalRecapEngine.buildStage4NarratorPrompt(
            beats = listOf(b1, b2),
            cast = cast,
            ledger = listOf(ContinuityState("King entered hall", "King holds sword", listOf("Betrayal exposed"), listOf("Who sent assassin?"))),
            tailPreviousSection = "အခန်းထဲ ဝင်လိုက်တဲ့အချိန်",
            config = cfg
        )
        assertTrue(prompt.contains("WRITTEN CONTINUITY LEDGER"))
        assertTrue(prompt.contains("TAIL OF PREVIOUS WRITTEN SECTION"))
        assertTrue(prompt.contains("after_skipped"))
        assertTrue(prompt.contains("introduce"))

        val repair = OriginalRecapEngine.buildStage4RepairPrompt(
            rejectedReasons = mapOf("B002" to "banned ending ခင်ဗျာ"),
            acceptedFragments = mapOf("B001" to "ဘုရင်က ဓားဆွဲထုတ်လိုက်ပြီး"),
            rejectedBeats = listOf(b2),
            cast = cast,
            config = cfg
        )
        assertTrue(repair.contains("SOURCE EVIDENCE & TIMING BUDGET"))
        assertTrue(repair.contains("Guard kneels"))
        assertTrue(repair.contains("လီယိ"))

        val accepted = linkedMapOf("B001" to "ဘုရင်က ဓားဆွဲထုတ်လိုက်တော့တယ်။")
        val initialUnits = mapOf("B001" to "ဘုရင်က ဓားဆွဲထုတ်လိုက်တော့တယ်။", "B002" to "လီယိက ဒူးထောက်လိုက်ပါတယ်ခင်ဗျာ။")
        val repairedFromLlm = mapOf(
            "B001" to "OVERWRITE_ATTEMPT_SHOULD_BE_IGNORED",
            "B002" to "လီယိက ကြမ်းပြင်ပေါ် ချက်ချင်း ဒူးထောက်ချလိုက်တယ်။"
        )
        OriginalRecapEngine.mergeRepairedUnits(
            batch = listOf(b1, b2),
            initialUnits = initialUnits,
            accepted = accepted,
            rejectedReasons = mapOf("B002" to "banned ending"),
            repairedUnits = repairedFromLlm,
            initialPrevLine = null
        )
        assertEquals("ဘုရင်က ဓားဆွဲထုတ်လိုက်တော့တယ်။", accepted["B001"])
        assertEquals("လီယိက ကြမ်းပြင်ပေါ် ချက်ချင်း ဒူးထောက်ချလိုက်တယ်။", accepted["B002"])
    }

    @Test
    fun sliceReferenceCuesForClipConvertsPart1AndPart2AbsoluteTimesToClipRelativeSeconds() {
        val fullMovieCues = listOf(
            SegmentEntity(projectId = "p1", orderIndex = 0, startMs = 10_000L, endMs = 13_500L, originalText = "Part 1 opening line"),
            SegmentEntity(projectId = "p1", orderIndex = 1, startMs = 590_000L, endMs = 595_000L, originalText = "End of Part 1"),
            SegmentEntity(projectId = "p1", orderIndex = 2, startMs = 605_000L, endMs = 609_200L, originalText = "Part 2 starts here"),
            SegmentEntity(projectId = "p1", orderIndex = 3, startMs = 670_000L, endMs = 675_000L, originalText = "Later in Part 2")
        )

        // Part 1 Clip 1 (0s .. 55s)
        val p1Clip1 = OriginalRecapEngine.sliceReferenceCuesForClip(fullMovieCues, 0L, 55_000L)
        assertEquals(1, p1Clip1.size)
        assertEquals("[10.0s-13.5s] Part 1 opening line", p1Clip1[0])

        // Part 2 Clip 1 (600s .. 655s) -> 605s becomes 5.0s clip-relative!
        val p2Clip1 = OriginalRecapEngine.sliceReferenceCuesForClip(fullMovieCues, 600_000L, 655_000L)
        assertEquals(1, p2Clip1.size)
        assertEquals("[5.0s-9.2s] Part 2 starts here", p2Clip1[0])

        val promptWithRef = OriginalRecapEngine.buildStage1ClipPrompt(
            clipStartMs = 600_000L,
            clipDurationMs = 55_000L,
            recentBeats = emptyList(),
            storyMemory = "",
            referenceLines = p2Clip1
        )
        assertTrue(promptWithRef.contains("REFERENCE SUBTITLES FOR THIS 55s CLIP"))
        assertTrue(promptWithRef.contains("[5.0s-9.2s] Part 2 starts here"))
        assertFalse(promptWithRef.contains("There is NO Whisper transcript"))
    }
}
