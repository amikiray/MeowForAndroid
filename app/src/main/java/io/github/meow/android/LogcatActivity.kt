package io.github.meow.android

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.net.Uri
import android.os.IBinder
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import io.github.meow.android.common.compat.startForegroundServiceCompat
import io.github.meow.android.common.util.fileName
import io.github.meow.android.common.util.intent
import io.github.meow.android.common.util.ticker
import io.github.meow.android.core.model.LogMessage
import io.github.meow.android.design.LogcatDesign
import io.github.meow.android.design.dialog.withModelProgressBar
import io.github.meow.android.design.model.LogFile
import io.github.meow.android.design.ui.ToastDuration
import io.github.meow.android.design.util.showExceptionToast
import io.github.meow.android.log.LogcatFilter
import io.github.meow.android.log.LogcatReader
import io.github.meow.android.util.logsDir
import io.github.meow.android.util.unbindServiceSilent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.OutputStreamWriter
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class LogcatActivity : BaseActivity<LogcatDesign>() {
    private var conn: ServiceConnection? = null

    override suspend fun main() {
        val fileName = intent?.fileName

        if (fileName != null) {
            val file = LogFile.parseFromFileName(fileName) ?: return showInvalid()

            return mainLocalFile(file)
        }

        return mainStreaming()
    }

    private suspend fun mainLocalFile(file: LogFile) {
        val messages = try {
            withContext(Dispatchers.IO) {
                LogcatReader(this@LogcatActivity, file).use { it.readAll() }
            }
        } catch (e: Exception) {
            return showInvalid()
        }

        val design = LogcatDesign(this, false)

        setContentDesign(design)

        design.patchMessages(messages, 0, messages.size)

        while (isActive) {
            when (design.requests.receive()) {
                LogcatDesign.Request.Delete -> {
                    withContext(Dispatchers.IO) {
                        logsDir.resolve(file.fileName).delete()
                    }

                    finish()
                }
                LogcatDesign.Request.Export -> {
                    val output = try {
                        startActivityForResult(
                            ActivityResultContracts.CreateDocument("text/plain"),
                            file.fileName
                        )
                    } catch (e: Exception) {
                        design.showExceptionToast(e)
                        null
                    }

                    if (output != null) {
                        try {
                            withContext(Dispatchers.IO) {
                                writeLogTo(messages, file, output)
                            }

                            design.showToast(R.string.file_exported, ToastDuration.Long)
                        } catch (e: Exception) {
                            design.showExceptionToast(e)
                        }
                    }
                }
                else -> Unit
            }
        }
    }

    private suspend fun mainStreaming() {
        val design = LogcatDesign(this, true)

        setContentDesign(design)

        startForegroundServiceCompat(LogcatService::class.intent)

        val logcat = try {
            bindLogcatService()
        } catch (e: Exception) {
            design.showExceptionToast(e)
            return finish()
        }
        val ticker = ticker(500)

        var initial = true

        while (isActive) {
            select<Unit> {
                events.onReceive {

                }
                design.requests.onReceive {
                    when (it) {
                        LogcatDesign.Request.Close -> {
                            stopService(LogcatService::class.intent)

                            finish()
                        }
                        else -> Unit
                    }
                }
                if (activityStarted) {
                    ticker.onReceive {
                        val snapshot = logcat.snapshot(initial) ?: return@onReceive

                        design.patchMessages(snapshot.messages, snapshot.removed, snapshot.appended)

                        initial = false
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        conn?.let {
            conn = null
            unbindServiceSilent(it)
        }

        super.onDestroy()
    }

    private suspend fun bindLogcatService(): LogcatService {
        return suspendCancellableCoroutine { ctx ->
            val serviceConn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                    val srv = service?.queryLocalInterface("") as? LogcatService ?: return
                    if (ctx.isActive) {
                        ctx.resume(srv)
                    }
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    conn = null
                }
            }
            conn = serviceConn
            ctx.invokeOnCancellation {
                if (conn === serviceConn) {
                    conn = null
                    unbindServiceSilent(serviceConn)
                }
            }
            if (!bindService(LogcatService::class.intent, serviceConn, Context.BIND_AUTO_CREATE)) {
                if (conn === serviceConn) {
                    conn = null
                }
                unbindServiceSilent(serviceConn)
                if (ctx.isActive) {
                    ctx.resumeWithException(IOException("Unable to bind LogcatService"))
                }
            }
        }
    }

    @Suppress("BlockingMethodInNonBlockingContext")
    private suspend fun writeLogTo(messages: List<LogMessage>, file: LogFile, uri: Uri) {
        val stream = contentResolver.openOutputStream(uri)
            ?: throw IOException("Unable to open output stream for $uri")
        LogcatFilter(OutputStreamWriter(stream), this).use {
            withContext(Dispatchers.Main) {
                withModelProgressBar {
                    configure {
                        isIndeterminate = true
                        max = messages.size
                    }

                    withContext(Dispatchers.IO) {
                        it.writeHeader(file.date)

                        val step = (messages.size / 50).coerceAtLeast(1)
                        messages.forEachIndexed { idx, msg ->
                            if (idx % step == 0 || idx == messages.lastIndex) {
                                configure {
                                    isIndeterminate = false
                                    progress = idx + 1
                                }
                            }

                            it.writeMessage(msg)
                        }
                    }
                }
            }
        }
    }

    private fun showInvalid() {
        Toast.makeText(this, R.string.invalid_log_file, Toast.LENGTH_LONG).show()
    }
}