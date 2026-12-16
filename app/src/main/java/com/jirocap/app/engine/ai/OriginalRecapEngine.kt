package com.jirocap.app.engine.ai

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.util.Base64
import com.google.gson.Gson
import com.google.gson.JsonParser
import com.jirocap.app.data.local.CastCharacter
import com.jirocap.app.data.local.ContinuityState
import com.jirocap.app.data.local.NarratorPov
import com.jirocap.app.data.local.RecapBudgetMode
import com.jirocap.app.data.local.ScriptWritingConfig
import com.jirocap.app.data.local.SegmentEntity
import com.jirocap.app.data.local.SegmentStatus
import com.jirocap.app.data.settings.AppSettings
import com.jirocap.app.engine.audio.AudioExtractor
import com.jirocap.app.util.DiagnosticsLogger
import com.jirocap.app.util.TaskPauseController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

data class Stage1ClipCharacter(
    val localId: String,
    val name: String,
    val roleHint: String,
    val look: String,
    val evidence: String = ""
)

data class Stage1ClipResult(
    val beats: List<SegmentEntity>,
    val characters: List<Stage1ClipCharacter>
)

internal data class Stage23Checkpoint(
    val allBeats: List<SegmentEntity> = emptyList(),
    val cast: List<CastCharacter> = emptyList()
)

internal data class Stage4BatchCheckpoint(
    val units: Map<String, String> = emptyMap(),
    val statuses: Map<String, String> = emptyMap(),
    val nextContinuityState: ContinuityState = ContinuityState(),
    val tailText: String = ""
)

data class Stage2CastingResult(
    val cast: List<CastCharacter>,
    val mapping: Map<Pair<Int, String>, String>
)

data class BeatTimingBudget(
    val sayWithinSec: Float,
    val maxLetters: Int
)

data class Stage4BatchResult(
    val units: Map<String, String>,
    val nextContinuityState: ContinuityState
)

/**
 * Faithful Studio 99 4-Stage Original Recap Pipeline:
 * Stage 1: 55s clip multimodal analysis (audio WAV + JPEG keyframes -> dialogue | visual | mixed beats, actors/targets, CHAR_###).
 * Stage 2: Cross-clip Casting Editor unifying CHAR_### -> P001 with locked Burmese name_my and remapping all beats.
 * Stage 3: Beat Importance Scoring (1..5 rubric) + non-destructive budget filtering (`isSkipped`) so Smart Cache never loses beats.
 * Stage 4: Final Burmese Storyteller Narrator with WRITTEN CONTINUITY LEDGER, TAIL, and source-grounded Self-Repair.
 */
object OriginalRecapEngine {
    const val CLIP_WINDOW_MS = 55_000L
    const val CLIP_OVERLAP_MS = 3_000L
    private const val MYANMAR_CHARS_PER_SEC = 13.5f
    private val gson = Gson()

    fun computeBeatBudget(beatDurationSec: Float, budgetMode: RecapBudgetMode): BeatTimingBudget {
        val safeDur = beatDurationSec.coerceAtLeast(1.0f)
        val saySec = when (budgetMode) {
            RecapBudgetMode.CONDENSED -> max(1.5f, safeDur * 0.50f)
            RecapBudgetMode.TO_THE_POINT -> max(1.8f, safeDur * 0.85f)
            RecapBudgetMode.MEDIUM_DETAIL -> max(2.5f, safeDur * 1.40f)
            RecapBudgetMode.FULL_SMART_SYNC -> max(3.0f, safeDur * 2.20f)
        }
        val maxLetters = (saySec * MYANMAR_CHARS_PER_SEC).roundToInt().coerceIn(22, 360)
        return BeatTimingBudget(sayWithinSec = (saySec * 10f).roundToInt() / 10f, maxLetters = maxLetters)
    }

    /**
     * Slices full-movie reference SRT cues overlapping a 55s clip window (`clipStartMs..clipEndMs`)
     * into clip-relative timestamped lines (0.0s..clipDurSec), so Auto 10-Min Parts (Part 1, Part 2, ...)
     * automatically receive only the exact dialogue cues for each clip.
     */
    fun sliceReferenceCuesForClip(
        allCues: List<SegmentEntity>,
        clipStartMs: Long,
        clipEndMs: Long,
        maxLines: Int = 55,
        maxChars: Int = 3_800
    ): List<String> {
        if (allCues.isEmpty() || clipEndMs <= clipStartMs) return emptyList()
        val clipDurSec = (clipEndMs - clipStartMs) / 1000.0
        val out = mutableListOf<String>()
        var totalChars = 0
        for (cue in allCues) {
            if (cue.endMs <= clipStartMs || cue.startMs >= clipEndMs) continue
            val txt = cue.originalText.trim()
            if (txt.isEmpty()) continue
            val relStart = ((cue.startMs - clipStartMs) / 1000.0).coerceIn(0.0, clipDurSec)
            val relEnd = ((cue.endMs - clipStartMs) / 1000.0).coerceIn(relStart, clipDurSec)
            val line = String.format(java.util.Locale.US, "[%.1fs-%.1fs] %s", relStart, relEnd, txt)
            if (out.size >= maxLines || totalChars + line.length > maxChars) break
            out += line
            totalChars += line.length + 1
        }
        return out
    }

    fun buildStage1ClipPrompt(
        clipStartMs: Long,
        clipDurationMs: Long,
        recentBeats: List<SegmentEntity>,
        storyMemory: String,
        referenceLines: List<String> = emptyList()
    ): String = buildString {
        val clipDurSec = String.format("%.1f", clipDurationMs / 1000.0)
        val clipStartSec = String.format("%.1f", clipStartMs / 1000.0)
        appendLine("You are the ONLY transcript/timestamp/visual-evidence engine for a video storytelling system.")
        if (referenceLines.isEmpty()) {
            appendLine("There is NO Whisper transcript. Listen to the clip audio yourself and inspect the actual video frames yourself.")
        } else {
            appendLine("An OPTIONAL subtitle/dialogue reference for this clip is provided below (in clip-relative seconds).")
            appendLine("Use it to preserve exact character names, terms, spoken meaning, and tight dialogue timestamps, while STILL inspecting the attached video frames and audio for visual/VFX actions, speaker appearance (CHAR_###), and silent scenes.")
        }
        appendLine("CLIP FILE-TIME START: ${clipStartSec}s | CLIP DURATION: ${clipDurSec}s")
        appendLine("RETURN A CHRONOLOGICAL `beats` TIMELINE THAT COVERS THE WHOLE CLIP, from 0.0 to ${clipDurSec}s.")
        if (referenceLines.isNotEmpty()) {
            appendLine("REFERENCE SUBTITLES FOR THIS 55s CLIP (clip-relative seconds):")
            referenceLines.forEach { appendLine("  $it") }
        }
        appendLine("NON-NEGOTIABLE TIMESTAMP RULES:")
        appendLine("1. YOU own the timestamps. Use actual video/audio timing relative to clip start.")
        appendLine("2. Dialogue: listen to audio and transcribe EVERY meaningful spoken line/turn with exact start_sec and end_sec.")
        appendLine("3. Visual/VFX: timestamp plot-relevant concrete actions (door actions, entering/leaving, hits, grabs, object use, phone/system screens, transformations, explosions, holograms).")
        appendLine("4. If dialogue and visual action truly happen at the same time, return ONE `mixed` beat covering that moment with BOTH fields.")
        appendLine("5. Beats MUST be chronological and MUST NOT overlap one another.")
        appendLine("6. Tight timestamps are more important than covering decorative footage. DO NOT create beats for camera angles, aerial/wide shots, scenery, road layout, traffic, background architecture, or generic 'we see'.")
        appendLine("DIALOGUE & VISUAL FIELDS:")
        appendLine("- kind: `dialogue`, `visual`, or `mixed`.")
        appendLine("- source_dialogue: exact words heard in the SPOKEN language, never translated, never copied from on-screen text.")
        appendLine("- dialogue_meaning: faithful meaning in clear English.")
        appendLine("- visual_action: ONLY plot-relevant concrete action/effect.")
        appendLine("- actors/targets must say WHO did WHAT to WHOM when visible and supported.")
        appendLine("IDENTITY / FIDELITY:")
        appendLine("- characters: EVERY person who speaks or acts in this clip under the same CHAR_### or NEW_1, NEW_2 ID.")
        appendLine("- Never invent a name, relationship, motive, cause, action, result, spoken line, or VFX.")
        appendLine("- name: only a personal name spoken or shown on screen; put labels like 'Young Woman', 'Host', 'Father' in role_hint.")
        if (storyMemory.isNotBlank()) {
            appendLine("STORY CONTEXT MEMORY:")
            appendLine(storyMemory)
        }
        if (recentBeats.isNotEmpty()) {
            appendLine("RECENT VERIFIED BEATS BEFORE/OVERLAPPING THIS CLIP (context only; their times are FILE times):")
            recentBeats.takeLast(5).forEach {
                appendLine("- [${it.startMs / 1000.0}s..${it.endMs / 1000.0}s] (${it.beatKind}) ${it.dialogueMeaning.ifBlank { it.visualAction }}")
            }
        }
        appendLine("""Return ONLY valid JSON: {"beats":[{"start_sec":0.0,"end_sec":4.2,"kind":"mixed","source_dialogue":"...","dialogue_meaning":"...","speaker":"CHAR_001","visual_action":"...","actors":["CHAR_001"],"targets":["CHAR_002"]}],"characters":[{"id":"CHAR_001","name":"","role_hint":"Young Man","look":"black coat","identity_evidence":"..."}],"registry_updates":[],"uncertainties":[]}""")
    }

    fun parseStage1ClipJson(rawJson: String, clipStartMs: Long, projectId: String): Stage1ClipResult {
        val cleaned = LlmTranslationEngine.extractJsonBlock(rawJson)
        val rootEl = LlmTranslationEngine.parseJsonLenient(cleaned)
        val root = rootEl?.takeIf { it.isJsonObject }?.asJsonObject ?: return Stage1ClipResult(emptyList(), emptyList())
        val beats = mutableListOf<SegmentEntity>()
        val beatsArr = root.get("beats")?.takeIf { it.isJsonArray }?.asJsonArray
        if (beatsArr != null) {
            for ((idx, el) in beatsArr.withIndex()) {
                if (!el.isJsonObject) continue
                val o = el.asJsonObject
                val sSec = o.get("start_sec")?.takeIf { it.isJsonPrimitive }?.asString?.toDoubleOrNull() ?: 0.0
                val eSec = o.get("end_sec")?.takeIf { it.isJsonPrimitive }?.asString?.toDoubleOrNull() ?: (sSec + 2.0)
                val absStart = clipStartMs + (sSec * 1000.0).toLong().coerceAtLeast(0L)
                val absEnd = (clipStartMs + (eSec * 1000.0).toLong()).coerceAtLeast(absStart + 500L)
                val kind = o.get("kind")?.takeIf { it.isJsonPrimitive }?.asString?.lowercase() ?: "mixed"
                val srcDlg = o.get("source_dialogue")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                val dlgMean = o.get("dialogue_meaning")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                val visAct = o.get("visual_action")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                val speaker = o.get("speaker")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                val actors = o.get("actors")?.takeIf { it.isJsonArray }?.toString() ?: "[]"
                val targets = o.get("targets")?.takeIf { it.isJsonArray }?.toString() ?: "[]"
                beats += SegmentEntity(
                    projectId = projectId,
                    orderIndex = idx,
                    beatId = "B${idx + 1}",
                    beatKind = kind,
                    startMs = absStart,
                    endMs = absEnd,
                    originalText = srcDlg.ifBlank { dlgMean.ifBlank { visAct } },
                    dialogueMeaning = dlgMean,
                    visualAction = visAct,
                    actorsJson = actors,
                    targetsJson = targets,
                    speakerId = speaker,
                    status = SegmentStatus.TRANSCRIBED.name
                )
            }
        }
        val chars = mutableListOf<Stage1ClipCharacter>()
        val charsArr = root.get("characters")?.takeIf { it.isJsonArray }?.asJsonArray
        if (charsArr != null) {
            for (el in charsArr) {
                if (!el.isJsonObject) continue
                val o = el.asJsonObject
                val id = o.get("id")?.takeIf { it.isJsonPrimitive }?.asString ?: continue
                chars += Stage1ClipCharacter(
                    localId = id,
                    name = o.get("name")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty(),
                    roleHint = o.get("role_hint")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty(),
                    look = o.get("look")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty(),
                    evidence = o.get("identity_evidence")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                )
            }
        }
        return Stage1ClipResult(beats, chars)
    }

    fun buildStage2CastingPrompt(
        castSoFar: List<CastCharacter>,
        clipCharacters: Map<Int, List<Stage1ClipCharacter>>
    ): String = buildString {
        appendLine("You are the casting editor for a Burmese storytelling recap of a long video. An automatic analysis looked at the video in short clips, so its character IDs (CHAR_###) are NOT fully reliable across clips.")
        appendLine("Decide who each clip's IDs really are:")
        appendLine("- The same person in different clips gets the same cast_id. Match by name first (on-screen text, dialogue), then look (gender, age, hair, clothes), role and relations.")
        appendLine("- A person not in the cast yet gets a new cast_id (format P001). A system, spirit, pet or creature gets its own entry.")
        appendLine("- Never put two different people under one cast_id. Lock ONE Burmese script spelling in name_my.")
        if (castSoFar.isNotEmpty()) {
            appendLine("CAST SO FAR (keep their cast_id):")
            castSoFar.forEach { c ->
                appendLine("- ${c.castId}: ${c.name} / ${c.nameMy} (${c.gender}) | ${c.look} | ${c.role}")
            }
        }
        appendLine("THE NEXT CLIPS IN STORY ORDER:")
        clipCharacters.forEach { (clipIdx, list) ->
            appendLine("Clip $clipIdx:")
            list.forEach { ch ->
                appendLine("  - ${ch.localId}: name='${ch.name}', role='${ch.roleHint}', look='${ch.look}', evidence='${ch.evidence}'")
            }
        }
        appendLine("""Return ONLY valid JSON: {"cast":[{"cast_id":"P001","name":"","name_my":"","other_names":[],"gender":"male","look":"","role":""}],"mapping":[{"clip":0,"id":"CHAR_001","cast_id":"P001"}]}""")
    }

    fun parseStage2CastingJson(rawJson: String): Stage2CastingResult {
        val cleaned = LlmTranslationEngine.extractJsonBlock(rawJson)
        val rootEl = LlmTranslationEngine.parseJsonLenient(cleaned)
        val root = rootEl?.takeIf { it.isJsonObject }?.asJsonObject ?: return Stage2CastingResult(emptyList(), emptyMap())
        val cast = mutableListOf<CastCharacter>()
        root.get("cast")?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { el ->
            if (!el.isJsonObject) return@forEach
            val o = el.asJsonObject
            val cid = o.get("cast_id")?.takeIf { it.isJsonPrimitive }?.asString ?: return@forEach
            val others = mutableListOf<String>()
            o.get("other_names")?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { n ->
                if (n.isJsonPrimitive) others += n.asString
            }
            cast += CastCharacter(
                castId = cid,
                name = o.get("name")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty(),
                nameMy = o.get("name_my")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty(),
                otherNames = others,
                gender = o.get("gender")?.takeIf { it.isJsonPrimitive }?.asString?.lowercase() ?: "unknown",
                look = o.get("look")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty(),
                role = o.get("role")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            )
        }
        val mapping = LinkedHashMap<Pair<Int, String>, String>()
        root.get("mapping")?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { el ->
            if (!el.isJsonObject) return@forEach
            val o = el.asJsonObject
            val clip = o.get("clip")?.takeIf { it.isJsonPrimitive }?.asString?.toIntOrNull() ?: return@forEach
            val localId = o.get("id")?.takeIf { it.isJsonPrimitive }?.asString ?: return@forEach
            val castId = o.get("cast_id")?.takeIf { it.isJsonPrimitive }?.asString ?: return@forEach
            mapping[clip to localId] = castId
        }
        return Stage2CastingResult(cast, mapping)
    }

    /**
     * Applies Stage 2's cross-clip `(clipIdx, CHAR_###) -> P###` mapping onto every Stage 1 beat's
     * `speakerId`, `actorsJson`, `targetsJson`, and `speakerGender`.
     */
    fun applyStage2CastingToBeats(
        beatsWithClipIdx: List<Pair<Int, SegmentEntity>>,
        mapping: Map<Pair<Int, String>, String>,
        cast: List<CastCharacter>
    ): List<SegmentEntity> {
        val castById = cast.associateBy { it.castId }

        fun remapId(clipIdx: Int, localId: String): String {
            if (localId.isBlank()) return ""
            return mapping[clipIdx to localId] ?: localId
        }

        fun remapJsonArray(clipIdx: Int, jsonArrayStr: String): String {
            val el = runCatching { JsonParser.parseString(jsonArrayStr) }.getOrNull() ?: return "[]"
            if (!el.isJsonArray) return "[]"
            val remapped = el.asJsonArray.mapNotNull { item ->
                item.takeIf { it.isJsonPrimitive }?.asString?.let { remapId(clipIdx, it) }
            }
            return gson.toJson(remapped)
        }

        return beatsWithClipIdx
            .sortedBy { it.second.startMs }
            .mapIndexed { idx, (clipIdx, beat) ->
                val newSpeaker = remapId(clipIdx, beat.speakerId)
                val newGender = castById[newSpeaker]?.gender?.takeIf { it.isNotBlank() } ?: beat.speakerGender
                beat.copy(
                    orderIndex = idx,
                    beatId = "B${idx + 1}",
                    speakerId = newSpeaker,
                    speakerGender = newGender,
                    actorsJson = remapJsonArray(clipIdx, beat.actorsJson),
                    targetsJson = remapJsonArray(clipIdx, beat.targetsJson)
                )
            }
    }

    fun buildStage3ScoringPrompt(
        beats: List<SegmentEntity>,
        cast: List<CastCharacter>
    ): String = buildString {
        appendLine("You rate how much each beat of a video matters to its story, for a narrated recap that may leave minor beats out or tell them briefly.")
        appendLine("CHARACTER REGISTRY:")
        cast.forEach { appendLine("- ${it.castId}: ${it.nameMy.ifBlank { it.name }} (${it.role})") }
        appendLine("Score EVERY beat_id from 1 to 5:")
        appendLine("5 = a turning point, reveal, decision, the outcome of a fight, or a line the later story depends on")
        appendLine("4 = an important plot action or dialogue")
        appendLine("3 = ordinary story progress")
        appendLine("2 = minor: a reaction, a repetition, small talk, atmosphere, one blow inside a longer fight")
        appendLine("1 = filler: a recap of earlier episodes, a channel intro/outro or ad, scenery, a comic aside nothing later refers to")
        appendLine("Leaving out every beat scored 1-2 must keep the story understandable: who did what, why, and what came of it.")
        appendLine("BEATS IN CHRONOLOGICAL ORDER:")
        beats.forEach { b ->
            val t = String.format("%.1f", b.startMs / 1000.0)
            val d = String.format("%.1f", (b.endMs - b.startMs) / 1000.0)
            appendLine("- ${b.beatId} (t=${t}s, d=${d}s, ${b.beatKind}) speaker=${b.speakerId}: ${b.dialogueMeaning} | ${b.visualAction}")
        }
        appendLine("""Return JSON only: {"scores": {"<beat_id>": <1-5>}} with every beat_id once.""")
    }

    fun parseStage3ScoresJson(rawJson: String): Map<String, Int> {
        val cleaned = LlmTranslationEngine.extractJsonBlock(rawJson)
        val rootEl = LlmTranslationEngine.parseJsonLenient(cleaned) ?: return emptyMap()
        if (!rootEl.isJsonObject) return emptyMap()
        val scoresObj = rootEl.asJsonObject.get("scores")?.takeIf { it.isJsonObject }?.asJsonObject ?: return emptyMap()
        val out = LinkedHashMap<String, Int>()
        for ((k, v) in scoresObj.entrySet()) {
            val score = v.takeIf { it.isJsonPrimitive }?.asString?.toIntOrNull()
            if (score != null) {
                out[k] = score.coerceIn(1, 5)
            }
        }
        return out
    }

    fun buildStage4NarratorPrompt(
        beats: List<SegmentEntity>,
        cast: List<CastCharacter>,
        ledger: List<ContinuityState>,
        tailPreviousSection: String,
        config: ScriptWritingConfig,
        nextContextBeats: List<SegmentEntity> = emptyList()
    ): String = buildString {
        appendLine("You are the FINAL Burmese movie/storytelling narrator writer.")
        appendLine("The source timeline below was created DIRECTLY by Gemini from the original video's audio + frames.")
        appendLine("Its timestamps are already final. DO NOT realign, reorder, merge, or move content between beat IDs.")
        appendLine("For EACH beat_id, write exactly one natural Burmese narration fragment belonging ONLY to that beat.")
        appendLine()
        when (config.budgetMode) {
            RecapBudgetMode.CONDENSED -> appendLine("- CONDENSED STORY. Every beat has say_within_sec and max_letters, about half of its screen time: stay within them. Tell the plot briefly but completely: who does what to whom, and the point of every spoken line in a few words. Never skip, split, or merge beats.")
            RecapBudgetMode.TO_THE_POINT -> appendLine("- TO THE POINT. Every beat has say_within_sec and max_letters. Still tell who does what to whom, the point of every spoken line, and every visual action with fewer words. A beat with after_skipped follows dropped scenes: begin with one short natural bridge using ONLY the supplied skipped evidence. A beat with introduce is the first time those people appear: introduce them briefly using name/role/look from CAST.")
            RecapBudgetMode.MEDIUM_DETAIL -> appendLine("- MEDIUM DETAIL. Every beat has say_within_sec and max_letters (1.4x each beat's footage, minimum 2.5 seconds): stay within those limits. Keep who does what to whom, dialogue point, visual actions, plus supported feelings and reasons.")
            RecapBudgetMode.FULL_SMART_SYNC -> appendLine("- LENGTH IS ALLOWED. Smart Sync will retime VIDEO to this narration; do not shorten away meaning for timing.")
        }
        appendLine()
        appendLine("TELLING STYLE (never changes facts, order, or beat boundaries; no greeting, intro, or outro):")
        appendLine("- ${config.tellingStyle.promptGuidance}")
        appendLine("- POV: ${if (config.pov == NarratorPov.FIRST_PERSON) "first person (the teller lived the story: ကျွန်တော်/ကျွန်မ)" else "third person storyteller"}")
        if (config.customStyleNote.isNotBlank()) {
            appendLine("- Custom note: ${config.customStyleNote}")
        }
        if (config.referenceSample.isNotBlank()) {
            appendLine("A sample of narration the user likes. Copy only its way of telling (words, sentence length, rhythm, how sentences join), never its people, events or facts:")
            appendLine(config.referenceSample)
        }
        appendLine()
        appendLine("BURMESE STORYTELLER NATURAL FLOW RULES:")
        appendLine("- Chain closely linked beats with natural connectors (ပြီး / တော့ / ပေမဲ့ / တဲ့အခါ / ရင်း / လို့ / တာကြောင့်) so consecutive beats sound like ONE smooth voice-over.")
        appendLine("- Do NOT end every sentence with 'ပါတယ်'. Vary endings: လိုက်တယ်, သွားတယ်, ခဲ့တယ်, နေတယ်, တော့တယ်, ပါတော့တယ်, တာပေါ့, လေ. Never use ပါတယ် on two sentences in a row.")
        appendLine("- NEVER end with audience particles: no ခင်ဗျာ, ခင်ဗျ, ရှင်, ရှင့်, နော်.")
        appendLine("- Avoid formal literary Burmese: no သည်, ၏, ၌, ၍, ထို, ၎င်း, ထိုသို့, သို့သော်, ထို့နောက်, ဖြစ်ကြောင်း, ပြောကြားခဲ့သည်.")
        appendLine("- NEVER narrate the footage/camera: no ပြထားပါတယ်, ပြသထားပါတယ်, မြင်ရပါတယ်, တွေ့ရပါတယ်, ပုံရိပ်, ဗီဒီယိုထဲမှာ, ဒီမြင်ကွင်းမှာ.")
        appendLine("- Do NOT use quotation marks for character speech; integrate into reported speech (သူက ... လို့ ပြောတယ် / မေးတယ် / သတိပေးတယ်).")
        appendLine("- WHO IS WHO: spell names strictly as CAST name_my in Burmese script only (never Latin, Gujarati, Khmer, Thai). Once named, use သူ/သူမ/သူ့ when clear.")
        if (cast.isNotEmpty()) {
            appendLine("CAST:")
            cast.forEach { appendLine("- ${it.castId}: name_my='${it.nameMy}' (${it.gender}) role='${it.role}' look='${it.look}'") }
        }
        if (ledger.isNotEmpty()) {
            appendLine("WRITTEN CONTINUITY LEDGER (facts established in the actual narration, oldest first):")
            ledger.takeLast(6).forEachIndexed { idx, st ->
                appendLine("Section ${idx + 1}: recap=${st.recap} | end_state=${st.endState} | new_facts=${st.newFacts} | open_threads=${st.openThreads}")
            }
        }
        if (tailPreviousSection.isNotBlank()) {
            appendLine("TAIL OF PREVIOUS WRITTEN SECTION (continuity only; never repeat it):")
            appendLine(tailPreviousSection)
        }
        appendLine("GEMINI SOURCE BEATS IN EXACT CHRONOLOGICAL ORDER:")
        beats.forEach { b ->
            val durSec = ((b.endMs - b.startMs).coerceAtLeast(1000L)) / 1000f
            val budget = computeBeatBudget(durSec, config.budgetMode)
            val extras = buildString {
                if (b.afterSkippedEvidence.isNotBlank()) append(" after_skipped=\"${b.afterSkippedEvidence}\"")
                if (b.introduceCastIdsJson != "[]" && b.introduceCastIdsJson.isNotBlank()) append(" introduce=${b.introduceCastIdsJson}")
            }
            appendLine("- ${b.beatId} (d=${String.format("%.1f", durSec)}s, say_within_sec=${budget.sayWithinSec}, max_letters=${budget.maxLetters}$extras) speaker=${b.speakerId} actors=${b.actorsJson} targets=${b.targetsJson}: ${b.dialogueMeaning} | ${b.visualAction}")
        }
        if (nextContextBeats.isNotEmpty()) {
            appendLine("NEXT SOURCE CONTEXT (READ-ONLY):")
            nextContextBeats.take(3).forEach { appendLine("- ${it.beatId}: ${it.dialogueMeaning.ifBlank { it.visualAction }}") }
        }
        appendLine("""Return JSON ONLY: {"units":{"B1":"..."},"continuity_state":{"recap":"1-2 factual sentences","end_state":"...","new_facts":[],"open_threads":[]}}""")
        appendLine("Under `units`, return EXACTLY every beat_id once and no extra keys.")
    }

    fun buildStage4RepairPrompt(
        rejectedReasons: Map<String, String>,
        acceptedFragments: Map<String, String>,
        rejectedBeats: List<SegmentEntity> = emptyList(),
        cast: List<CastCharacter> = emptyList(),
        config: ScriptWritingConfig = ScriptWritingConfig()
    ): String = buildString {
        appendLine("YOUR PREVIOUS ANSWER WAS REJECTED. FIX THESE BEATS:")
        rejectedReasons.forEach { (id, reason) -> appendLine("- $id: $reason") }
        appendLine("REPAIR ONLY THESE STILL-MISSING/INVALID BEATS. Return ONLY those beat IDs under units. Do not rewrite already accepted beats.")
        appendLine("Any repair must keep natural Burmese storyteller style: no ခင်ဗျာ/ခင်ဗျ/ရှင်/နော် endings, no literary သည်/၏/ထို, and no monotonous ပါတယ် on consecutive sentences.")
        if (cast.isNotEmpty()) {
            appendLine("CAST:")
            cast.forEach { appendLine("- ${it.castId}: name_my='${it.nameMy}' (${it.gender}) role='${it.role}'") }
        }
        if (rejectedBeats.isNotEmpty()) {
            appendLine("SOURCE EVIDENCE & TIMING BUDGET FOR REJECTED BEATS (preserve exact facts):")
            rejectedBeats.forEach { b ->
                val durSec = ((b.endMs - b.startMs).coerceAtLeast(1000L)) / 1000f
                val budget = computeBeatBudget(durSec, config.budgetMode)
                appendLine("- ${b.beatId} (say_within_sec=${budget.sayWithinSec}, max_letters=${budget.maxLetters}) speaker=${b.speakerId} actors=${b.actorsJson} targets=${b.targetsJson}: ${b.dialogueMeaning} | ${b.visualAction}")
            }
        }
        if (acceptedFragments.isNotEmpty()) {
            appendLine("ALREADY ACCEPTED FRAGMENTS (keep them; the repaired beats must continue smoothly between them and never repeat them):")
            acceptedFragments.forEach { (id, text) -> appendLine("- $id: $text") }
        }
        appendLine("""Return JSON ONLY: {"units":{"<beat_id>":"..."}}""")
    }

    fun parseStage4BatchJson(rawJson: String): Stage4BatchResult {
        val cleaned = LlmTranslationEngine.extractJsonBlock(rawJson)
        val rootEl = LlmTranslationEngine.parseJsonLenient(cleaned)
        val root = rootEl?.takeIf { it.isJsonObject }?.asJsonObject
            ?: return Stage4BatchResult(emptyMap(), ContinuityState())
        val units = LinkedHashMap<String, String>()
        root.get("units")?.takeIf { it.isJsonObject }?.asJsonObject?.entrySet()?.forEach { (k, v) ->
            if (v.isJsonPrimitive) units[k] = v.asString.trim()
        }
        val csObj = root.get("continuity_state")?.takeIf { it.isJsonObject }?.asJsonObject
        val state = if (csObj != null) {
            ContinuityState(
                recap = csObj.get("recap")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty(),
                endState = csObj.get("end_state")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty(),
                newFacts = csObj.get("new_facts")?.takeIf { it.isJsonArray }?.asJsonArray
                    ?.mapNotNull { it.takeIf { p -> p.isJsonPrimitive }?.asString }.orEmpty().take(4),
                openThreads = csObj.get("open_threads")?.takeIf { it.isJsonArray }?.asJsonArray
                    ?.mapNotNull { it.takeIf { p -> p.isJsonPrimitive }?.asString }.orEmpty()
            )
        } else {
            ContinuityState()
        }
        return Stage4BatchResult(units, state)
    }

    /**
     * Merges Stage 4 repair output strictly for `rejectedKeys` and only accepts repairs that
     * reduce or clear BurmeseGrammarAuditor violations.
     */
    fun mergeRepairedUnits(
        batch: List<SegmentEntity>,
        initialUnits: Map<String, String>,
        accepted: MutableMap<String, String>,
        rejectedReasons: Map<String, String>,
        repairedUnits: Map<String, String>,
        initialPrevLine: String?
    ) {
        val orderedIds = batch.map { it.beatId }
        for ((idx, id) in orderedIds.withIndex()) {
            if (id !in rejectedReasons) continue
            val candidate = repairedUnits[id]?.trim().orEmpty()
            if (candidate.isBlank()) continue
            val prevLine = if (idx == 0) initialPrevLine else accepted[orderedIds[idx - 1]] ?: initialUnits[orderedIds[idx - 1]]
            val oldText = initialUnits[id].orEmpty()
            val oldIssueCount = BurmeseGrammarAuditor.auditRecapLine(oldText, prevLine).size
            val newIssueCount = BurmeseGrammarAuditor.auditRecapLine(candidate, prevLine).size
            if (newIssueCount == 0 || newIssueCount < oldIssueCount) {
                accepted[id] = candidate
            }
        }
    }

    /**
     * Non-destructive Stage 3 budget filter: preserves EVERY Stage 1 beat (marking pruned beats
     * `isSkipped = true`) so Smart Cache retains the full beat timeline when changing RecapBudgetMode.
     */
    fun applyStage3BudgetFilter(
        allBeats: List<SegmentEntity>,
        budgetMode: RecapBudgetMode
    ): Pair<List<SegmentEntity>, List<SegmentEntity>> {
        val minScore = budgetMode.minImportanceScore
        val seenCast = HashSet<String>()
        val skippedSummary = StringBuilder()
        val keptBeats = mutableListOf<SegmentEntity>()
        val taggedAll = mutableListOf<SegmentEntity>()

        for (beat in allBeats) {
            if (beat.importanceScore < minScore && budgetMode != RecapBudgetMode.FULL_SMART_SYNC) {
                if (skippedSummary.length < 220) {
                    if (skippedSummary.isNotEmpty()) skippedSummary.append("; ")
                    skippedSummary.append(beat.dialogueMeaning.ifBlank { beat.visualAction })
                }
                taggedAll += beat.copy(
                    isSkipped = true,
                    burmeseText = "",
                    afterSkippedEvidence = "",
                    introduceCastIdsJson = "[]"
                )
                continue
            }
            val newIntro = mutableListOf<String>()
            if (beat.speakerId.isNotBlank() && seenCast.add(beat.speakerId)) {
                newIntro += beat.speakerId
            }
            val active = beat.copy(
                isSkipped = false,
                afterSkippedEvidence = skippedSummary.toString(),
                introduceCastIdsJson = gson.toJson(newIntro)
            )
            keptBeats += active
            taggedAll += active
            skippedSummary.clear()
        }

        // Safety: if every beat was below threshold, keep all beats unskipped
        if (keptBeats.isEmpty() && allBeats.isNotEmpty()) {
            val fallback = allBeats.map { it.copy(isSkipped = false, afterSkippedEvidence = "", introduceCastIdsJson = "[]") }
            return fallback to fallback
        }
        return taggedAll to keptBeats
    }

    /** Extracts downscaled JPEG keyframes (480p long edge) across a 55s clip window for Gemini Stage 1. */
    suspend fun extractClipKeyframes(
        videoPath: String,
        clipStartMs: Long,
        clipEndMs: Long,
        maxFrames: Int = 10
    ): List<InlineMediaPart> = withContext(Dispatchers.IO) {
        val retriever = MediaMetadataRetriever()
        val frames = mutableListOf<InlineMediaPart>()
        try {
            retriever.setDataSource(videoPath)
            val span = (clipEndMs - clipStartMs).coerceAtLeast(1000L)
            val count = maxFrames.coerceIn(4, 14)
            for (i in 0 until count) {
                TaskPauseController.awaitIfPaused()
                val tMs = clipStartMs + ((span * i) / max(1, count - 1))
                val bmp = retriever.getFrameAtTime(tMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: continue
                val scaled = scaleLongEdge(bmp, 480)
                if (scaled !== bmp) bmp.recycle()
                val baos = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, 72, baos)
                scaled.recycle()
                frames += InlineMediaPart("image/jpeg", Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP))
            }
        } catch (t: Throwable) {
            DiagnosticsLogger.log("OriginalRecap", "Keyframe extract warning: ${t.message}")
        } finally {
            runCatching { retriever.release() }
        }
        frames
    }

    /** Extracts a compact 16kHz mono WAV (<=2MB for 55s) so Gemini Stage 1 actually hears clip dialogue. */
    private suspend fun extractClipAudioPart(
        videoPath: String,
        clipStartMs: Long,
        clipEndMs: Long,
        tempDir: File?,
        clipIdx: Int
    ): InlineMediaPart? = withContext(Dispatchers.IO) {
        runCatching {
            val baseDir = tempDir ?: File(videoPath).parentFile ?: return@runCatching null
            baseDir.mkdirs()
            val wav = File(baseDir, "stage1_clip_$clipIdx.wav")
            try {
                AudioExtractor.decodeAudioToMonoWav(
                    inputFile = File(videoPath),
                    outputWav = wav,
                    targetSampleRate = 16_000,
                    startMs = clipStartMs,
                    endMs = clipEndMs
                )
                if (wav.exists() && wav.length() in 100L..4_500_000L) {
                    InlineMediaPart("audio/wav", HttpClientProvider.encodeBase64(wav.readBytes()))
                } else null
            } finally {
                runCatching { wav.delete() }
            }
        }.getOrNull()
    }

    internal fun saveStage1ClipCheckpoint(ckptDir: File, clipIdx: Int, result: Stage1ClipResult) {
        runCatching {
            ckptDir.mkdirs()
            HttpClientProvider.writeBytesAtomically(
                File(ckptDir, "stage1_clip_$clipIdx.json"),
                gson.toJson(result).toByteArray(Charsets.UTF_8)
            )
        }
    }

    internal fun loadStage1ClipCheckpoint(ckptDir: File, clipIdx: Int): Stage1ClipResult? {
        val f = File(ckptDir, "stage1_clip_$clipIdx.json")
        if (!f.exists() || f.length() < 4L) return null
        return runCatching { gson.fromJson(f.readText(Charsets.UTF_8), Stage1ClipResult::class.java) }.getOrNull()
    }

    internal fun saveStage23Checkpoint(ckptDir: File, ckpt: Stage23Checkpoint) {
        runCatching {
            ckptDir.mkdirs()
            HttpClientProvider.writeBytesAtomically(
                File(ckptDir, "stage23_ckpt.json"),
                gson.toJson(ckpt).toByteArray(Charsets.UTF_8)
            )
        }
    }

    internal fun loadStage23Checkpoint(ckptDir: File): Stage23Checkpoint? {
        val f = File(ckptDir, "stage23_ckpt.json")
        if (!f.exists() || f.length() < 4L) return null
        return runCatching { gson.fromJson(f.readText(Charsets.UTF_8), Stage23Checkpoint::class.java) }.getOrNull()
    }

    internal fun saveStage4BatchCheckpoint(ckptDir: File, batchIdx: Int, ckpt: Stage4BatchCheckpoint) {
        runCatching {
            ckptDir.mkdirs()
            HttpClientProvider.writeBytesAtomically(
                File(ckptDir, "stage4_batch_$batchIdx.json"),
                gson.toJson(ckpt).toByteArray(Charsets.UTF_8)
            )
        }
    }

    internal fun loadStage4BatchCheckpoint(ckptDir: File, batchIdx: Int): Stage4BatchCheckpoint? {
        val f = File(ckptDir, "stage4_batch_$batchIdx.json")
        if (!f.exists() || f.length() < 4L) return null
        return runCatching { gson.fromJson(f.readText(Charsets.UTF_8), Stage4BatchCheckpoint::class.java) }.getOrNull()
    }

    suspend fun runFull4StagePipeline(
        projectId: String,
        videoPath: String,
        durationMs: Long,
        config: ScriptWritingConfig,
        settings: AppSettings,
        cachedStage1Beats: List<SegmentEntity>,
        cachedCast: List<CastCharacter>,
        priorCast: List<CastCharacter> = emptyList(),
        priorLedger: List<ContinuityState> = emptyList(),
        priorTailText: String = "",
        rangeStartMs: Long = 0L,
        rangeEndMs: Long = durationMs,
        referenceSrtCues: List<SegmentEntity> = emptyList(),
        workDir: File? = null,
        onProgress: (String, Int) -> Unit
    ): Triple<List<SegmentEntity>, List<CastCharacter>, List<ContinuityState>> {
        val scopeHash = "${projectId}_${rangeStartMs}_${rangeEndMs}_${config.budgetMode.id}_${config.tellingStyle.id}_${config.pov.id}"
            .hashCode().toUInt().toString(16)
        val ckptDir = workDir?.let { File(it, "ckpt_$scopeHash").apply { mkdirs() } }

        val allBeats: MutableList<SegmentEntity>
        val cast: List<CastCharacter>

        val diskStage23 = ckptDir?.let(::loadStage23Checkpoint)?.takeIf { it.allBeats.isNotEmpty() }
        if (cachedStage1Beats.isNotEmpty()) {
            DiagnosticsLogger.log("OriginalRecap", "Smart Cache hit: reusing ${cachedStage1Beats.size} Stage 1 beats (skipping Gemini video watch)")
            allBeats = cachedStage1Beats.toMutableList()
            cast = cachedCast.ifEmpty { priorCast }
        } else if (diskStage23 != null) {
            DiagnosticsLogger.log("OriginalRecap", "Resumed Stage 1-3 disk checkpoint (${diskStage23.allBeats.size} beats, ${diskStage23.cast.size} cast)")
            allBeats = diskStage23.allBeats.toMutableList()
            cast = diskStage23.cast.ifEmpty { priorCast }
        } else {
            val effectiveStart = rangeStartMs.coerceIn(0L, durationMs.coerceAtLeast(0L))
            val effectiveEnd = rangeEndMs.coerceIn((effectiveStart + 1_000L).coerceAtMost(durationMs.coerceAtLeast(1_000L)), durationMs.coerceAtLeast(1_000L))
            val sliceDurationMs = (effectiveEnd - effectiveStart).coerceAtLeast(1_000L)
            val totalClips = ceil(sliceDurationMs.toDouble() / CLIP_WINDOW_MS.toDouble()).toInt().coerceAtLeast(1)
            val rawBeatsWithClip = mutableListOf<Pair<Int, SegmentEntity>>()
            val clipChars = LinkedHashMap<Int, List<Stage1ClipCharacter>>()
            val rollingMemory = StringBuilder()

            // Seed Stage 1 rolling memory from previous 10-min part / linked episode so characters stay consistent
            if (priorCast.isNotEmpty()) {
                rollingMemory.append("KNOWN CAST FROM PREVIOUS PART: ")
                rollingMemory.append(
                    priorCast.take(10).joinToString("; ") { c ->
                        "${c.castId}=${c.name.ifBlank { c.nameMy }} (${c.role.ifBlank { c.look }})"
                    }
                )
            }
            if (priorLedger.isNotEmpty()) {
                val prev = priorLedger.last()
                if (rollingMemory.isNotEmpty()) rollingMemory.append(" | ")
                rollingMemory.append("PREVIOUS PART END STATE: ${prev.recap.take(220)} ${prev.endState.take(140)}")
            }

            for (clipIdx in 0 until totalClips) {
                currentCoroutineContext().ensureActive()
                TaskPauseController.awaitIfPaused()
                val startMs = (effectiveStart + clipIdx * CLIP_WINDOW_MS - if (clipIdx > 0) CLIP_OVERLAP_MS else 0L).coerceAtLeast(effectiveStart)
                val endMs = (effectiveStart + (clipIdx + 1) * CLIP_WINDOW_MS).coerceAtMost(effectiveEnd)

                val cachedClip = ckptDir?.let { loadStage1ClipCheckpoint(it, clipIdx) }
                val parsed = if (cachedClip != null && cachedClip.beats.isNotEmpty()) {
                    onProgress("Stage 1: Resumed clip ${clipIdx + 1}/$totalClips (cached)...", (clipIdx * 35) / totalClips)
                    cachedClip
                } else {
                    onProgress("Stage 1: Analyzing clip ${clipIdx + 1}/$totalClips (55s audio + frames)...", (clipIdx * 35) / totalClips)
                    val mediaParts = mutableListOf<InlineMediaPart>()
                    try {
                        extractClipAudioPart(videoPath, startMs, endMs, workDir, clipIdx)?.let { mediaParts += it }
                        mediaParts += extractClipKeyframes(videoPath, startMs, endMs, maxFrames = 10)

                        val recent = rawBeatsWithClip.takeLast(5).map { it.second }
                        val refSlice = sliceReferenceCuesForClip(referenceSrtCues, startMs, endMs)
                        val prompt = buildStage1ClipPrompt(startMs, endMs - startMs, recent, rollingMemory.toString(), refSlice)
                        var clipResult = Stage1ClipResult(emptyList(), emptyList())
                        repeat(2) { attempt ->
                            val raw = LlmTranslationEngine.generateText(prompt, settings, mediaParts = mediaParts, requireGemini = true)
                            clipResult = parseStage1ClipJson(raw, startMs, projectId)
                            if (clipResult.beats.isNotEmpty()) return@repeat
                            if (attempt == 0) {
                                DiagnosticsLogger.warn("OriginalRecap", "Stage 1 clip ${clipIdx + 1} returned empty JSON, retrying...")
                            }
                        }
                        if (ckptDir != null && clipResult.beats.isNotEmpty()) {
                            saveStage1ClipCheckpoint(ckptDir, clipIdx, clipResult)
                        }
                        clipResult
                    } finally {
                        // Drop Base64 audio + JPEG references immediately after each clip call
                        mediaParts.clear()
                    }
                }

                clipChars[clipIdx] = parsed.characters

                // De-duplicate overlapped beats by startMs proximity while preserving clipIdx for Stage 2 remapping
                parsed.beats.forEach { candidate ->
                    val dup = rawBeatsWithClip.any { (_, prev) ->
                        kotlin.math.abs(prev.startMs - candidate.startMs) < 1200L && prev.beatKind == candidate.beatKind
                    }
                    if (!dup) rawBeatsWithClip += (clipIdx to candidate)
                }

                // Append concise rolling story memory for subsequent clips
                val clipSummary = parsed.beats.take(3)
                    .mapNotNull { it.dialogueMeaning.ifBlank { it.visualAction }.takeIf(String::isNotBlank) }
                    .joinToString("; ")
                if (clipSummary.isNotBlank()) {
                    if (rollingMemory.length > 900) {
                        rollingMemory.delete(0, rollingMemory.length - 550)
                    }
                    if (rollingMemory.isNotEmpty()) rollingMemory.append(" | ")
                    rollingMemory.append("Clip ${clipIdx + 1}: ").append(clipSummary.take(180))
                }
            }

            onProgress("Stage 2: Cross-Clip Casting Editor...", 45)
            val castPrompt = buildStage2CastingPrompt(priorCast, clipChars)
            var castRes = Stage2CastingResult(emptyList(), emptyMap())
            repeat(2) { attempt ->
                val castRaw = LlmTranslationEngine.generateText(castPrompt, settings)
                castRes = parseStage2CastingJson(castRaw)
                if (castRes.cast.isNotEmpty() || castRes.mapping.isNotEmpty() || clipChars.values.all { it.isEmpty() }) {
                    return@repeat
                }
                if (attempt == 0) {
                    DiagnosticsLogger.warn("OriginalRecap", "Stage 2 casting returned empty JSON, retrying...")
                }
            }
            // Merge priorCast + newly discovered cast so locked Burmese names from previous part are preserved
            val mergedCast = LinkedHashMap<String, CastCharacter>()
            priorCast.forEach { mergedCast[it.castId] = it }
            castRes.cast.forEach { incoming ->
                val prev = mergedCast[incoming.castId]
                mergedCast[incoming.castId] = if (prev != null && prev.nameMy.isNotBlank() && incoming.nameMy.isBlank()) {
                    incoming.copy(nameMy = prev.nameMy)
                } else incoming
            }
            cast = mergedCast.values.toList()

            // Apply Stage 2 mapping (clipIdx, CHAR_###) -> P### to speakerId, actorsJson, targetsJson, speakerGender
            allBeats = applyStage2CastingToBeats(rawBeatsWithClip, castRes.mapping, cast).toMutableList()

            onProgress("Stage 3: Beat Importance Scoring (1-5)...", 58)
            val scorePrompt = buildStage3ScoringPrompt(allBeats, cast)
            var scores = emptyMap<String, Int>()
            repeat(2) { attempt ->
                val scoreRaw = LlmTranslationEngine.generateText(scorePrompt, settings)
                scores = parseStage3ScoresJson(scoreRaw)
                if (scores.isNotEmpty() || allBeats.isEmpty()) return@repeat
                if (attempt == 0) {
                    DiagnosticsLogger.warn("OriginalRecap", "Stage 3 scoring returned empty JSON, retrying...")
                }
            }
            allBeats.replaceAll { b -> b.copy(importanceScore = scores[b.beatId] ?: 3) }

            if (ckptDir != null && allBeats.isNotEmpty()) {
                saveStage23Checkpoint(ckptDir, Stage23Checkpoint(allBeats = allBeats.toList(), cast = cast))
            }
        }

        // Apply non-destructive Stage 3 budget filter (keeps all Stage 1 beats, marking pruned ones isSkipped=true)
        val (allTaggedBeats, activeBeats) = applyStage3BudgetFilter(allBeats, config.budgetMode)

        // Stage 4: Batched Narration + WRITTEN CONTINUITY LEDGER + Source-Grounded Self-Repair
        val ledger = mutableListOf<ContinuityState>().apply { addAll(priorLedger.takeLast(4)) }
        val writtenByBeatId = LinkedHashMap<String, Pair<String, String>>()
        var tailText = priorTailText.trim()
        val batchSize = 14
        val chunks = activeBeats.chunked(batchSize)
        for ((bIdx, batch) in chunks.withIndex()) {
            currentCoroutineContext().ensureActive()
            TaskPauseController.awaitIfPaused()

            val cachedBatch = ckptDir?.let { loadStage4BatchCheckpoint(it, bIdx) }
            if (cachedBatch != null && batch.all { !cachedBatch.units[it.beatId].isNullOrBlank() }) {
                onProgress("Stage 4: Resumed batch ${bIdx + 1}/${chunks.size} (cached)...", 65 + (bIdx * 30) / chunks.size.coerceAtLeast(1))
                batch.forEach { beat ->
                    val txt = cachedBatch.units[beat.beatId].orEmpty()
                    val st = cachedBatch.statuses[beat.beatId] ?: SegmentStatus.TRANSLATED.name
                    writtenByBeatId[beat.beatId] = txt to st
                }
                if (cachedBatch.nextContinuityState.recap.isNotBlank()) {
                    ledger += cachedBatch.nextContinuityState
                }
                if (cachedBatch.tailText.isNotBlank()) {
                    tailText = cachedBatch.tailText
                }
                continue
            }

            onProgress("Stage 4: Writing Burmese narration ${bIdx + 1}/${chunks.size}...", 65 + (bIdx * 30) / chunks.size.coerceAtLeast(1))
            val nextContext = chunks.getOrNull(bIdx + 1)?.take(3).orEmpty()
            val prompt = buildStage4NarratorPrompt(batch, cast, ledger, tailText, config, nextContext)
            var parsed = Stage4BatchResult(emptyMap(), ContinuityState())
            repeat(2) { attempt ->
                val raw = LlmTranslationEngine.generateText(prompt, settings)
                parsed = parseStage4BatchJson(raw)
                if (parsed.units.isNotEmpty()) return@repeat
                if (attempt == 0) {
                    DiagnosticsLogger.warn("OriginalRecap", "Stage 4 batch ${bIdx + 1} returned empty JSON, retrying...")
                }
            }
            val accepted = LinkedHashMap<String, String>()
            val rejected = LinkedHashMap<String, String>()
            val batchInitialPrev: String? = tailText.ifBlank { null }
            var prevLine: String? = batchInitialPrev
            for (beat in batch) {
                val text = parsed.units[beat.beatId].orEmpty()
                val issues = BurmeseGrammarAuditor.auditRecapLine(text, prevLine)
                if (issues.isEmpty()) {
                    accepted[beat.beatId] = text
                    prevLine = text
                } else {
                    rejected[beat.beatId] = issues.joinToString("; ")
                }
            }
            if (rejected.isNotEmpty()) {
                runCatching {
                    val rejectedBeatObjs = batch.filter { it.beatId in rejected }
                    val repairPrompt = buildStage4RepairPrompt(
                        rejectedReasons = rejected,
                        acceptedFragments = accepted,
                        rejectedBeats = rejectedBeatObjs,
                        cast = cast,
                        config = config
                    )
                    val repairRaw = LlmTranslationEngine.generateText(repairPrompt, settings)
                    val repaired = parseStage4BatchJson(repairRaw).units
                    mergeRepairedUnits(batch, parsed.units, accepted, rejected, repaired, batchInitialPrev)
                }
            }
            val batchFinalTexts = mutableListOf<String>()
            val batchUnitsOut = LinkedHashMap<String, String>()
            val batchStatusesOut = LinkedHashMap<String, String>()
            batch.forEach { beat ->
                val text = accepted[beat.beatId].orEmpty().ifBlank { parsed.units[beat.beatId].orEmpty() }
                val status = if (text.isNotBlank()) SegmentStatus.TRANSLATED.name else SegmentStatus.ERROR.name
                writtenByBeatId[beat.beatId] = text to status
                batchUnitsOut[beat.beatId] = text
                batchStatusesOut[beat.beatId] = status
                if (text.isNotBlank()) batchFinalTexts += text
            }
            if (parsed.nextContinuityState.recap.isNotBlank()) {
                ledger += parsed.nextContinuityState
            }
            tailText = batchFinalTexts.takeLast(2).joinToString(" ").trim()
            if (ckptDir != null && batchFinalTexts.isNotEmpty()) {
                saveStage4BatchCheckpoint(
                    ckptDir,
                    bIdx,
                    Stage4BatchCheckpoint(
                        units = batchUnitsOut,
                        statuses = batchStatusesOut,
                        nextContinuityState = parsed.nextContinuityState,
                        tailText = tailText
                    )
                )
            }
        }

        val finalAllBeats = allTaggedBeats.mapIndexed { idx, beat ->
            if (beat.isSkipped) {
                beat.copy(orderIndex = idx, isSkipped = true, burmeseText = "")
            } else {
                val (txt, st) = writtenByBeatId[beat.beatId] ?: ("" to SegmentStatus.ERROR.name)
                beat.copy(orderIndex = idx, isSkipped = false, burmeseText = txt, status = st)
            }
        }

        onProgress("Original Recap Script Ready", 100)
        return Triple(finalAllBeats, cast, ledger)
    }

    private fun scaleLongEdge(src: Bitmap, maxEdge: Int): Bitmap {
        val w = src.width
        val h = src.height
        val longest = max(w, h)
        if (longest <= maxEdge) return src
        val ratio = maxEdge.toFloat() / longest.toFloat()
        return Bitmap.createScaledBitmap(
            src,
            (w * ratio).roundToInt().coerceAtLeast(2),
            (h * ratio).roundToInt().coerceAtLeast(2),
            true
        )
    }
}
