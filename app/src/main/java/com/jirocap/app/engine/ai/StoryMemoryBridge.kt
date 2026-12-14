package com.jirocap.app.engine.ai

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken
import com.jirocap.app.data.local.CastCharacter
import com.jirocap.app.data.local.ContinuityState
import com.jirocap.app.data.local.ProjectEntity
import com.jirocap.app.data.local.SegmentEntity

data class StoryMemorySnapshot(
    val sourceTitle: String = "",
    val partLabel: String = "",
    val cast: List<CastCharacter> = emptyList(),
    val ledger: List<ContinuityState> = emptyList(),
    val tailText: String = "",
    val storyContext: String = ""
) {
    val isEmpty: Boolean
        get() = cast.isEmpty() && ledger.isEmpty() && tailText.isBlank() && storyContext.isBlank()
}

/**
 * Carries Cast Registry, Written Continuity Ledger, and final Burmese narration tail
 * across 10-minute parts or separate episode projects so story continuity never breaks.
 */
object StoryMemoryBridge {
    const val PART_DURATION_MS: Long = 600_000L // 10 minutes per part
    private val gson = Gson()
    private val castListType = object : TypeToken<List<CastCharacter>>() {}.type
    private val ledgerListType = object : TypeToken<List<ContinuityState>>() {}.type

    fun computePartCount(durationMs: Long): Int {
        if (durationMs <= PART_DURATION_MS) return 1
        return ((durationMs + PART_DURATION_MS - 1L) / PART_DURATION_MS).toInt().coerceAtLeast(1)
    }

    fun computePartRangeMs(durationMs: Long, partIndex: Int?): Pair<Long, Long> {
        val safeDur = durationMs.coerceAtLeast(1_000L)
        if (partIndex == null || safeDur <= PART_DURATION_MS) return 0L to safeDur
        val idx = partIndex.coerceIn(0, computePartCount(safeDur) - 1)
        val start = (idx * PART_DURATION_MS).coerceAtMost((safeDur - 1_000L).coerceAtLeast(0L))
        val end = ((idx + 1) * PART_DURATION_MS).coerceAtMost(safeDur)
        return start to end.coerceAtLeast(start + 1_000L)
    }

    fun formatPartLabel(durationMs: Long, partIndex: Int?): String {
        if (partIndex == null) return "Full"
        val (s, e) = computePartRangeMs(durationMs, partIndex)
        return "Part ${partIndex + 1} (${s / 60_000}-${(e + 59_999) / 60_000}m)"
    }

    fun parseCast(json: String?): List<CastCharacter> {
        if (json.isNullOrBlank() || json == "[]") return emptyList()
        return runCatching { gson.fromJson<List<CastCharacter>>(json, castListType) ?: emptyList() }.getOrDefault(emptyList())
    }

    fun parseLedger(json: String?): List<ContinuityState> {
        if (json.isNullOrBlank() || json == "[]") return emptyList()
        return runCatching { gson.fromJson<List<ContinuityState>>(json, ledgerListType) ?: emptyList() }.getOrDefault(emptyList())
    }

    fun extractFromProject(
        project: ProjectEntity,
        segments: List<SegmentEntity>,
        partLabel: String = ""
    ): StoryMemorySnapshot {
        val tail = segments
            .filter { !it.isSkipped && it.burmeseText.isNotBlank() }
            .takeLast(2)
            .joinToString(" ") { it.burmeseText.trim() }
            .trim()
            .ifBlank { readPriorTailText(project.contextMemoryJson) }
        return StoryMemorySnapshot(
            sourceTitle = project.title,
            partLabel = partLabel,
            cast = parseCast(project.castRegistryJson),
            ledger = parseLedger(project.continuityLedgerJson),
            tailText = tail,
            storyContext = readPlainStoryContext(project.contextMemoryJson)
        )
    }

    fun applyToProject(target: ProjectEntity, snapshot: StoryMemorySnapshot): ProjectEntity {
        val ctxObj = JsonObject().apply {
            addProperty("linked_from_title", snapshot.sourceTitle)
            addProperty("linked_part_label", snapshot.partLabel)
            addProperty("prior_tail_text", snapshot.tailText)
            addProperty("story_context", snapshot.storyContext)
        }
        return target.copy(
            castRegistryJson = gson.toJson(snapshot.cast),
            continuityLedgerJson = gson.toJson(snapshot.ledger.takeLast(8)),
            contextMemoryJson = gson.toJson(ctxObj),
            stage1CacheHash = "" // Force fresh analysis for the new part using imported memory
        )
    }

    fun withTailSaved(contextMemoryJson: String, tailText: String, sourceTitle: String, partLabel: String): String {
        val existingObj = runCatching { JsonParser.parseString(contextMemoryJson).asJsonObject }.getOrNull()
        val out = existingObj ?: JsonObject()
        if (tailText.isNotBlank()) out.addProperty("prior_tail_text", tailText)
        if (sourceTitle.isNotBlank()) out.addProperty("linked_from_title", sourceTitle)
        if (partLabel.isNotBlank()) out.addProperty("linked_part_label", partLabel)
        return gson.toJson(out)
    }

    fun readCompletedParts(contextMemoryJson: String?): Set<Int> {
        if (contextMemoryJson.isNullOrBlank()) return emptySet()
        return runCatching {
            val obj = JsonParser.parseString(contextMemoryJson).asJsonObject
            val arr = obj.getAsJsonArray("completed_parts") ?: return emptySet()
            arr.mapNotNull { el -> runCatching { el.asInt }.getOrNull() }.toSet()
        }.getOrDefault(emptySet())
    }

    fun markPartCompleted(contextMemoryJson: String, partIndex: Int): String {
        val existingObj = runCatching { JsonParser.parseString(contextMemoryJson).asJsonObject }.getOrNull()
        val out = existingObj ?: JsonObject()
        val nextSet = (readCompletedParts(contextMemoryJson) + partIndex).sorted()
        val arr = JsonArray()
        nextSet.forEach { arr.add(it) }
        out.add("completed_parts", arr)
        return gson.toJson(out)
    }

    fun clearCompletedParts(contextMemoryJson: String): String {
        val existingObj = runCatching { JsonParser.parseString(contextMemoryJson).asJsonObject }.getOrNull()
        val out = existingObj ?: JsonObject()
        out.remove("completed_parts")
        return gson.toJson(out)
    }

    fun withStoryContextPreservingMeta(existingContextJson: String, newStoryContext: String): String {
        val existingObj = runCatching { JsonParser.parseString(existingContextJson).asJsonObject }.getOrNull()
        val out = existingObj ?: JsonObject()
        out.addProperty("story_context", newStoryContext)
        return gson.toJson(out)
    }

    fun nextPendingPartIndex(durationMs: Long, completedParts: Set<Int>): Int? {
        val count = computePartCount(durationMs)
        for (i in 0 until count) {
            if (i !in completedParts) return i
        }
        return null
    }

    fun readPriorTailText(contextMemoryJson: String?): String {
        if (contextMemoryJson.isNullOrBlank()) return ""
        return runCatching {
            JsonParser.parseString(contextMemoryJson).asJsonObject
                .get("prior_tail_text")?.asString.orEmpty()
        }.getOrDefault("")
    }

    fun readLinkedSourceLabel(contextMemoryJson: String?): String? {
        if (contextMemoryJson.isNullOrBlank()) return null
        return runCatching {
            val obj = JsonParser.parseString(contextMemoryJson).asJsonObject
            val title = obj.get("linked_from_title")?.asString?.trim().orEmpty()
            val part = obj.get("linked_part_label")?.asString?.trim().orEmpty()
            when {
                title.isNotBlank() && part.isNotBlank() -> "$title ($part)"
                title.isNotBlank() -> title
                else -> null
            }
        }.getOrNull()
    }

    fun readPlainStoryContext(contextMemoryJson: String?): String {
        if (contextMemoryJson.isNullOrBlank() || contextMemoryJson == "{}") return ""
        return runCatching {
            val obj = JsonParser.parseString(contextMemoryJson).asJsonObject
            obj.get("story_context")?.asString ?: contextMemoryJson
        }.getOrDefault(contextMemoryJson)
    }

    fun encodeSnapshotJson(snapshot: StoryMemorySnapshot): String = gson.toJson(snapshot)

    fun decodeSnapshotJson(raw: String): StoryMemorySnapshot? =
        runCatching { gson.fromJson(raw, StoryMemorySnapshot::class.java) }.getOrNull()
            ?.takeIf { !it.isEmpty }
}
