package io.github.meow.android.log

object SystemLogcat {
    private val command = arrayOf(
        "logcat",
        "-d",
        "-s",
        "MeowCore",
        "DEBUG",
        "AndroidRuntime",
        "MeowForAndroid",
        "RustStdoutStderr",
    )

    fun dumpCrash(): String {
        var process: Process? = null
        return try {
            process = ProcessBuilder(command.toList())
                .redirectErrorStream(true)
                .start()

            val result = process.inputStream.use { stream ->
                stream.reader().readLines()
                    .filterNot { it.startsWith("------") }
                    .joinToString("\n")
            }

            process.waitFor()

            result.trim()
        } catch (e: Exception) {
            ""
        } finally {
            process?.destroy()
        }
    }
}
