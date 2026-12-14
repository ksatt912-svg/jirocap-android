package com.jirocap.app.engine.ai

import com.jirocap.app.data.local.CastCharacter
import com.jirocap.app.data.local.ScriptWritingConfig
import com.jirocap.app.data.local.SegmentEntity

object LlmPromptBuilder {

    fun buildContextMemoryPrompt(existingMemoryJson: String, sourceChunkLines: List<String>): String = buildString {
        appendLine("You are building CONTEXT MEMORY for a later translation task.")
        appendLine("Do not translate the transcript now. Do not write narration. Do not summarize away named facts.")
        appendLine("Read this next chronological source chunk and UPDATE the existing compact context memory.")
        appendLine("RULES:")
        appendLine("- Preserve exact character/place/object names as they appear in the source when known.")
        appendLine("- For every person and place also give ONE fixed Burmese-script spelling (\"mm\") so every later batch uses the same spelling.")
        appendLine("- Keep important relationships, aliases, roles, reveals, and terminology.")
        appendLine("- Keep plot_state chronological but compact. Do not invent anything.")
        appendLine("- Return JSON only with these keys: characters, relationships, places, terms, plot_state, name_consistency, unresolved")
        appendLine("EXISTING MEMORY:")
        appendLine(existingMemoryJson.ifBlank { "{}" })
        appendLine("SOURCE CHUNK:")
        sourceChunkLines.forEach { appendLine(it) }
    }

    fun buildRecapTranslatePrompt(
        targetRows: List<SegmentEntity>,
        contextBefore: List<SegmentEntity>,
        contextAfter: List<SegmentEntity>,
        contextMemoryJson: String,
        config: ScriptWritingConfig
    ): String = buildString {
        appendLine("You are a natural Burmese movie-recap storyteller translating timed lines into spoken Burmese.")
        appendLine("TELLING STYLE (it never changes facts, order, or ID mapping; no greeting, intro, or outro):")
        appendLine("- ${config.tellingStyle.promptGuidance}")
        if (config.customStyleNote.isNotBlank()) {
            appendLine("- Custom style note: ${config.customStyleNote}")
        }
        if (config.referenceSample.isNotBlank()) {
            appendLine("A sample of narration the user likes. Copy only its way of telling (words, sentence length, rhythm, how sentences join), never its people, events or facts:")
            appendLine(config.referenceSample)
        }
        appendLine("RULES:")
        appendLine("- Each target ID is one time window on screen. A sentence often runs over two or more IDs: write that sentence as ONE natural Burmese sentence, then split it over those same IDs in order at natural phrase breaks. Never move meaning into another sentence's IDs and never leave an ID empty.")
        appendLine("- context_before and context_after are READ-ONLY for understanding who speaks and what is meant; never translate them.")
        appendLine("- names gives the fixed Burmese spelling (\"mm\") of names in this video. Write exactly its mm in Myanmar letters only: never copy source characters.")
        appendLine("- Spoken Burmese only: avoid literary forms (သည်, ၏, ၌, ၍, ထို, ၎င်း, ထိုသို့, သို့သော်, ထို့နောက်, ဖြစ်ကြောင်း). NEVER end with audience particles (ခင်ဗျာ, ခင်ဗျ, ရှင်, ရှင့်, နော်). Vary endings (လိုက်တယ်, သွားတယ်, ခဲ့တယ်, နေတယ်, တော့တယ်, ပါတော့တယ်) — never use ပါတယ် on two sentences in a row.")
        appendLine("- Use valid Myanmar Unicode only; never mix in Gujarati, Khmer, Thai, or other scripts.")
        if (contextMemoryJson.isNotBlank() && contextMemoryJson != "{}") {
            appendLine("STORY CONTEXT MEMORY:")
            appendLine(contextMemoryJson)
        }
        if (contextBefore.isNotEmpty()) {
            appendLine("CONTEXT_BEFORE (READ-ONLY):")
            contextBefore.forEach { appendLine("[${it.orderIndex}] ${it.originalText} => ${it.burmeseText}") }
        }
        appendLine("CURRENT TARGET ROWS:")
        targetRows.forEach { appendLine("[${it.orderIndex}] (${it.startMs}..${it.endMs}ms): ${it.originalText}") }
        if (contextAfter.isNotEmpty()) {
            appendLine("CONTEXT_AFTER (READ-ONLY):")
            contextAfter.forEach { appendLine("[${it.orderIndex}] ${it.originalText}") }
        }
        appendLine("""Return JSON ONLY with every CURRENT ID once in exact sequence: {"items":[{"id":0,"text":"..."}]}""")
    }

    fun buildTranslationAuditorPrompt(
        sourceRows: List<SegmentEntity>,
        draftBurmese: Map<Int, String>
    ): String = buildString {
        appendLine("You are a STRICT SENTENCE-LOCKED TRANSLATION AUDITOR.")
        appendLine("Audit the Burmese/Myanmar output. Every action/fact/object/dialogue/detail must remain inside the same ID as its SOURCE.")
        appendLine("CRITICAL ID PROTOCOL:")
        appendLine("- CURRENT IDs are SOURCE IDs, not positions. NEVER renumber, shorten, substitute, or invent IDs.")
        appendLine("- Any repair must keep natural spoken storyteller style: no ခင်ဗျာ/ခင်ဗျ/ရှင်/နော် endings and no monotonous ပါတယ် on every sentence.")
        appendLine("SOURCE & DRAFT:")
        sourceRows.forEach { row ->
            appendLine("[${row.orderIndex}] SRC: ${row.originalText} | DRAFT: ${draftBurmese[row.orderIndex].orEmpty()}")
        }
        appendLine("""Return JSON ONLY with every ID once: {"items":[{"id":0,"text":"..."}]}""")
    }

    fun buildDubbingTranslationPrompt(
        rows: List<SegmentEntity>,
        cast: List<CastCharacter>,
        outputLanguage: String = "Burmese"
    ): String = buildString {
        appendLine("You are dubbing a video into $outputLanguage.")
        appendLine("13. This is DUBBING: each line is spoken by the character on screen, so keep it as natural spoken dialogue (not narration) and about as long as the source line.")
        appendLine("STRICT GENDER & RELATIONSHIP PRONOUN RULES:")
        appendLine("- Male speaker: ကျွန်တော် / ငါ for 'I', ခင်ဗျား / မင်း for 'you'. NEVER use ကျွန်မ, ရှင်, or ရှင်တို့.")
        appendLine("- Female speaker: ကျွန်မ / ငါ for 'I', ရှင် / နင် for 'you'. NEVER use ကျွန်တော်, ခင်ဗျား, or ဗျ.")
        appendLine("- Never mix male and female pronouns in one line.")
        appendLine("- Match tone: anger, contempt, threats, equals, younger -> ငါ/မင်း (man), ငါ/နင် (woman); respect, polite, strangers, superiors -> ကျွန်တော်/ခင်ဗျား (man), ကျွန်မ/ရှင် (woman). Family terms (သား, အမေ, အဖေ, အစ်ကို) allowed naturally.")
        appendLine("- Spoken Burmese only (no literary သည်/၏/၌/၍).")
        if (cast.isNotEmpty()) {
            appendLine("CAST:")
            cast.forEach { appendLine("- ${it.castId}: ${it.nameMy.ifBlank { it.name }} (${it.gender}) ${it.role}") }
        }
        appendLine("LINES:")
        rows.forEach { row ->
            val durSec = String.format("%.2f", ((row.endMs - row.startMs).coerceAtLeast(300L)) / 1000.0)
            appendLine("[${row.orderIndex}] speaker=${row.speakerId} (${row.speakerGender}) dur=${durSec}s: ${row.originalText}")
        }
        appendLine("""Return JSON ONLY with every ID once: {"items":[{"id":0,"text":"..."}]}""")
    }
}
