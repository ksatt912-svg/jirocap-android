package com.jirocap.app.engine.ai

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Unlimited-key round-robin rotator with per-(key, model) rate-limit cooldowns,
 * short 503 overload cooldowns, and global invalid-key quarantine.
 */
object ApiKeyRotator {
    private val cursor = AtomicInteger(0)
    private val globalCooldownUntilMs = ConcurrentHashMap<String, Long>()
    private val modelCooldownUntilMs = ConcurrentHashMap<String, Long>()

    private fun pairKey(key: String, model: String): String = "${key.trim()}|${model.trim().lowercase()}"

    fun effectiveCooldownUntil(key: String, model: String = ""): Long {
        val cleanKey = key.trim()
        val globalUntil = globalCooldownUntilMs[cleanKey] ?: 0L
        val modelUntil = if (model.isNotBlank()) modelCooldownUntilMs[pairKey(cleanKey, model)] ?: 0L else 0L
        return maxOf(globalUntil, modelUntil)
    }

    fun pickNextKey(
        keys: List<String>,
        model: String = "",
        excludeKeys: Set<String> = emptySet(),
        nowMs: Long = System.currentTimeMillis()
    ): String? {
        val clean = keys.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        if (clean.isEmpty()) return null
        val eligible = clean.filterNot { it in excludeKeys }.ifEmpty { clean }
        val start = Math.floorMod(cursor.getAndIncrement(), eligible.size)
        for (offset in eligible.indices) {
            val candidate = eligible[(start + offset) % eligible.size]
            if (nowMs >= effectiveCooldownUntil(candidate, model)) {
                return candidate
            }
        }
        return eligible.minByOrNull { effectiveCooldownUntil(it, model) }
    }

    fun markRateLimited(
        key: String,
        model: String = "",
        cooldownMs: Long = 60_000L,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val cleanKey = key.trim()
        val until = nowMs + cooldownMs
        if (model.isBlank()) {
            globalCooldownUntilMs[cleanKey] = until
        } else {
            modelCooldownUntilMs[pairKey(cleanKey, model)] = until
        }
    }

    fun markOverloaded(
        key: String,
        model: String = "",
        cooldownMs: Long = 15_000L,
        nowMs: Long = System.currentTimeMillis()
    ) {
        markRateLimited(key = key, model = model, cooldownMs = cooldownMs, nowMs = nowMs)
    }

    fun markInvalid(key: String, nowMs: Long = System.currentTimeMillis()) {
        globalCooldownUntilMs[key.trim()] = nowMs + 3_600_000L
    }

    fun isQuotaZeroError(message: String): Boolean =
        message.contains("limit: 0", ignoreCase = true) ||
            message.contains("limit:0", ignoreCase = true) ||
            message.contains("\"quota_limit_value\": \"0\"", ignoreCase = true) ||
            message.contains("\"quota_limit_value\":\"0\"", ignoreCase = true)

    fun clearCooldowns() {
        globalCooldownUntilMs.clear()
        modelCooldownUntilMs.clear()
    }
}
