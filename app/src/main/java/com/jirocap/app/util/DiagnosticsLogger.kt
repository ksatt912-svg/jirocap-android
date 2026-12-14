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

    fun log(tag: String, message: String, error: Throwable? = null) {
        val suffix = if (error != null) " | ${error.message ?: error.javaClass.simpleName}" else ""
        val line = "[${timeFmt.format(Date())}] [$tag] $message$suffix"
        _logs.value = (_logs.value + line).takeLast(300)
    }

    fun info(tag: String, message: String) = log(tag, message)
    fun success(tag: String, message: String) = log(tag, "OK: $message")
    fun warn(tag: String, message: String, error: Throwable? = null) = log(tag, "WARN: $message", error)
    fun error(tag: String, message: String, error: Throwable? = null) = log(tag, "ERR: $message", error)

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
