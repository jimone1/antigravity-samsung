package com.antigravity.samsung.runtime

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale

object DiagnosticLog {
    private const val MAX_LINES = 300
    private val lock = Any()
    private val buffer = ArrayDeque<String>(MAX_LINES + 1)
    private val _lines = MutableStateFlow<List<String>>(emptyList())
    val lines: StateFlow<List<String>> = _lines.asStateFlow()

    private val timeFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)

    fun log(tag: String, message: String) {
        val entry = "[${LocalTime.now().format(timeFmt)}] [$tag] $message"
        synchronized(lock) {
            if (buffer.size >= MAX_LINES) {
                buffer.removeFirst()
            }
            buffer.addLast(entry)
            _lines.value = buffer.toList()
        }
    }

    fun clear() {
        synchronized(lock) {
            buffer.clear()
            _lines.value = emptyList()
        }
    }

    fun tailText(count: Int = 20): String = synchronized(lock) {
        buffer.takeLast(count).joinToString("\n")
    }
}
