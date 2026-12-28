package io.github.meow.android.log

import android.content.Context
import io.github.meow.android.core.model.LogMessage
import io.github.meow.android.design.model.LogFile
import io.github.meow.android.util.logsDir
import java.io.BufferedWriter
import java.io.FileWriter

class LogcatWriter(context: Context) : AutoCloseable {
    private val file = LogFile.generate()
    private val writer: BufferedWriter
    private var bytesWritten: Long = 0L

    init {
        pruneOldLogs(context)
        writer = BufferedWriter(FileWriter(context.logsDir.resolve(file.fileName)))
    }

    override fun close() {
        writer.close()
    }

    fun appendMessage(message: LogMessage) {
        if (bytesWritten >= MAX_LOG_FILE_BYTES) {
            return
        }
        val escaped = message.message
            .replace("\\", "\\\\")
            .replace("\r", "\\r")
            .replace("\n", "\\n")
        val line = FORMAT.format(message.time.time, message.level.name, escaped)
        writer.appendLine(line)
        writer.flush()
        bytesWritten += line.length + 1
    }

    companion object {
        private const val FORMAT = "%d:%s:%s"
        private const val MAX_LOG_FILE_BYTES = 16L * 1024 * 1024
        private const val MAX_LOG_FILES = 20

        private fun pruneOldLogs(context: Context) {
            val files = context.logsDir.listFiles()
                ?.filter { it.isFile }
                ?.sortedByDescending { it.lastModified() }
                ?: return
            files.drop(MAX_LOG_FILES - 1).forEach { it.delete() }
        }
    }
}