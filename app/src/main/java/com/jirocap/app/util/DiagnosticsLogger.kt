package com.jirocap.app.util

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object DiagnosticsLogger {
    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs.asStateFlow()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    fun log(tag: String, message: String, error: Throwable? = null) {
        val suffix = if (error != null) {
            var root: Throwable = error
            while (root.cause != null && root.cause !== root) root = root.cause!!
            val rootPart = if (root !== error) " <- ${root.javaClass.simpleName}: ${root.message}" else ""
            " | ${error.javaClass.simpleName}: ${error.message ?: ""}$rootPart"
        } else ""
        val line = synchronized(timeFmt) { "[${timeFmt.format(Date())}] [$tag] $message$suffix" }
        _logs.update { (it + line).takeLast(300) }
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
