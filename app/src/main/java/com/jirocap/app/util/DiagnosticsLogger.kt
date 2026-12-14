package com.jirocap.app.util

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object DiagnosticsLogger {
    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs.asStateFlow()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    fun log(tag: String, message: String) {
        val line = "[${timeFmt.format(Date())}] [$tag] $message"
        val current = _logs.value
        _logs.value = (current + line).takeLast(300)
    }

    fun clear() {
        _logs.value = emptyList()
    }
}

object TaskPauseController {
    @Volatile
    var isPaused: Boolean = false
        private set

    fun pause() {
        isPaused = true
    }

    fun resume() {
        isPaused = false
    }

    suspend fun awaitIfPaused() {
        while (isPaused) {
            kotlinx.coroutines.delay(150L)
        }
    }
}
