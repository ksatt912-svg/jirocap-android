package com.jirocap.app.engine.ai

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

object ApiKeyRotator {
    private val cursor = AtomicInteger(0)
    private val cooldownUntilMs = ConcurrentHashMap<String, Long>()

    fun pickNextKey(keys: List<String>, nowMs: Long = System.currentTimeMillis()): String? {
        val clean = keys.map { it.trim() }.filter { it.isNotBlank() }.distinct().take(20)
        if (clean.isEmpty()) return null
        val start = Math.floorMod(cursor.getAndIncrement(), clean.size)
        for (offset in clean.indices) {
            val candidate = clean[(start + offset) % clean.size]
            val until = cooldownUntilMs[candidate] ?: 0L
            if (nowMs >= until) return candidate
        }
        return clean.minByOrNull { cooldownUntilMs[it] ?: 0L }
    }

    fun markRateLimited(key: String, cooldownMs: Long = 60_000L, nowMs: Long = System.currentTimeMillis()) {
        cooldownUntilMs[key.trim()] = nowMs + cooldownMs
    }

    fun markInvalid(key: String, nowMs: Long = System.currentTimeMillis()) {
        cooldownUntilMs[key.trim()] = nowMs + 3_600_000L
    }

    fun clearCooldowns() {
        cooldownUntilMs.clear()
    }
}
