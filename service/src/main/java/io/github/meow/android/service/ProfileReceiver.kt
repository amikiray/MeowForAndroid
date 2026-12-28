package io.github.meow.android.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.getSystemService
import io.github.meow.android.common.Global
import io.github.meow.android.common.compat.pendingIntentFlags
import io.github.meow.android.common.compat.startForegroundServiceCompat
import io.github.meow.android.common.constants.Intents
import io.github.meow.android.common.log.Log
import io.github.meow.android.common.util.componentName
import io.github.meow.android.common.util.setUUID
import io.github.meow.android.common.util.uuid
import io.github.meow.android.service.data.Imported
import io.github.meow.android.service.data.ImportedDao
import io.github.meow.android.service.model.Profile
import io.github.meow.android.service.util.importedDir
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.TimeUnit

class ProfileReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIMEZONE_CHANGED, Intent.ACTION_TIME_CHANGED -> {
                val pendingResult = goAsync()
                Global.launch(Dispatchers.IO) {
                    try {
                        reset()

                        val service = Intent(Intents.ACTION_PROFILE_SCHEDULE_UPDATES)
                            .setComponent(ProfileWorker::class.componentName)

                        runCatching {
                            context.startForegroundServiceCompat(service)
                        }.onFailure {
                            Log.w("Schedule profile updates FGS blocked; rescheduling inline: $it")
                            runCatching { rescheduleAll(context) }
                        }
                    } finally {
                        pendingResult.finish()
                    }
                }
            }
            Intents.ACTION_PROFILE_REQUEST_UPDATE -> {
                val redirect = intent.setComponent(ProfileWorker::class.componentName)

                runCatching {
                    context.startForegroundServiceCompat(redirect)
                }.onFailure { err ->
                    Log.w("Profile update service skipped in background: $err")
                    val uuid = intent.uuid ?: return
                    val pendingResult = goAsync()
                    Global.launch(Dispatchers.IO) {
                        try {
                            ImportedDao().queryByUUID(uuid)?.let {
                                scheduleRetry(context, it)
                            }
                        } finally {
                            pendingResult.finish()
                        }
                    }
                }
            }
        }
    }

    companion object {
        private val lock = Mutex()
        private var initialized: Boolean = false

        suspend fun rescheduleAll(context: Context) = lock.withLock {
            if (initialized)
                return

            initialized = true

            Log.i("Reschedule all profiles update")

            ImportedDao().queryAllUUIDs()
                .mapNotNull { ImportedDao().queryByUUID(it) }
                .filter { it.type != Profile.Type.File }
                .forEach { scheduleNext(context, it) }
        }

        fun cancelNext(context: Context, imported: Imported) {
            val intent = pendingIntentOf(context, imported)

            context.getSystemService<AlarmManager>()?.cancel(intent)
        }

        fun schedule(context: Context, imported: Imported) {
            val intent = pendingIntentOf(context, imported)

            context.getSystemService<AlarmManager>()?.cancel(intent)

            intent.send(context, 0, null)
        }

        fun scheduleNext(context: Context, imported: Imported) {
            val intent = pendingIntentOf(context, imported)

            context.getSystemService<AlarmManager>()?.cancel(intent)

            if (imported.interval < TimeUnit.MINUTES.toMillis(15))
                return

            val current = System.currentTimeMillis()
            val configFile = context.importedDir
                .resolve(imported.uuid.toString())
                .resolve("config.yaml")
            val last = configFile.lastModified()

            // File does not exist (`File.lastModified()` returns 0L).
            if (!configFile.exists() || last <= 0L)
                return

            val interval = (imported.interval - (current - last)).coerceAtLeast(0)

            context.getSystemService<AlarmManager>()
                ?.set(AlarmManager.RTC, current + interval, intent)
        }

        fun scheduleRetry(context: Context, imported: Imported) {
            val intent = pendingIntentOf(context, imported)

            context.getSystemService<AlarmManager>()?.cancel(intent)

            if (imported.interval < TimeUnit.MINUTES.toMillis(15))
                return

            val backoff = imported.interval.coerceAtMost(TimeUnit.MINUTES.toMillis(15))
            context.getSystemService<AlarmManager>()
                ?.set(AlarmManager.RTC, System.currentTimeMillis() + backoff, intent)
        }

        private suspend fun reset() = lock.withLock {
            initialized = false
        }

        private fun pendingIntentOf(context: Context, imported: Imported): PendingIntent {
            val intent = Intent(Intents.ACTION_PROFILE_REQUEST_UPDATE)
                .setComponent(ProfileReceiver::class.componentName)
                .setUUID(imported.uuid)

            return PendingIntent.getBroadcast(
                context,
                0,
                intent,
                pendingIntentFlags(PendingIntent.FLAG_UPDATE_CURRENT)
            )
        }
    }
}