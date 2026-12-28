package io.github.meow.android.log

import android.content.Context
import io.github.meow.android.core.model.LogMessage
import io.github.meow.android.design.model.LogFile
import io.github.meow.android.util.logsDir
import java.io.BufferedReader
import java.io.FileReader
import java.util.*

class LogcatReader(context: Context, file: LogFile) : AutoCloseable {
    private val reader = BufferedReader(FileReader(context.logsDir.resolve(file.fileName)))

    override fun close() {
        reader.close()
    }

    fun readAll(): List<LogMessage> {
        val result = mutableListOf<LogMessage>()
        reader.lineSequence().forEach { rawLine ->
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                return@forEach
            }
            val parts = trimmed.split(":", limit = 3)
            val timestamp = parts.getOrNull(0)?.toLongOrNull()
            val level = parts.getOrNull(1)?.let { runCatching { LogMessage.Level.valueOf(it) }.getOrNull() }
            if (timestamp != null && level != null && parts.size == 3) {
                result.add(
                    LogMessage(
                        time = Date(timestamp),
                        level = level,
                        message = unescape(parts[2])
                    )
                )
            } else if (result.isNotEmpty()) {
                // Gracefully fold legacy unescaped multi-line continuations into the previous entry.
                val prev = result.removeLast()
                result.add(prev.copy(message = "${prev.message}\n$rawLine"))
            }
        }
        return result
    }

    private fun unescape(s: String): String {
        if (!s.contains('\\')) return s
        val out = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (s[i + 1]) {
                    'n' -> {
                        out.append('\n')
                        i += 2
                        continue
                    }
                    'r' -> {
                        out.append('\r')
                        i += 2
                        continue
                    }
                    '\\' -> {
                        out.append('\\')
                        i += 2
                        continue
                    }
                }
            }
            out.append(c)
            i++
        }
        return out.toString()
    }
}