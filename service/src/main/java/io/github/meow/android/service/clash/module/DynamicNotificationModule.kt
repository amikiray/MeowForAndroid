package io.github.meow.android.service.clash.module

import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.getSystemService
import io.github.meow.android.common.compat.getColorCompat
import io.github.meow.android.common.compat.pendingIntentFlags
import io.github.meow.android.common.compat.startForegroundCompat
import io.github.meow.android.common.constants.Components
import io.github.meow.android.common.constants.Intents
import io.github.meow.android.common.util.ticker
import io.github.meow.android.core.Clash
import io.github.meow.android.core.util.trafficDownload
import io.github.meow.android.core.util.trafficUpload
import io.github.meow.android.service.R
import io.github.meow.android.service.StatusProvider
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import java.util.concurrent.TimeUnit

class DynamicNotificationModule(service: Service) : Module<Unit>(service) {
    private val builder = NotificationCompat.Builder(service, StaticNotificationModule.CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_logo_service)
        .setOngoing(true)
        .setColor(service.getColorCompat(R.color.color_clash))
        .setOnlyAlertOnce(true)
        .setShowWhen(false)
        .setContentTitle("Not Selected")
        .setContentText(
            service.getString(R.string.clash_notification_content, "0.0 KB/s", "0.0 KB/s")
        )
        .setSubText(
            service.getString(R.string.clash_notification_content, "0.0 KB", "0.0 KB")
        )
        .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        .setContentIntent(
            PendingIntent.getActivity(
                service,
                R.id.nf_clash_status,
                Intent().setComponent(Components.MAIN_ACTIVITY)
                    .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                pendingIntentFlags(PendingIntent.FLAG_UPDATE_CURRENT)
            )
        )

    private fun update(asForeground: Boolean = false) {
        val now = Clash.queryTrafficNow()
        val total = Clash.queryTrafficTotal()

        val uploading = now.trafficUpload()
        val downloading = now.trafficDownload()
        val uploaded = total.trafficUpload()
        val downloaded = total.trafficDownload()

        val notification = builder
            .setContentText(
                service.getString(
                    R.string.clash_notification_content,
                    "$uploading/s", "$downloading/s"
                )
            )
            .setSubText(
                service.getString(
                    R.string.clash_notification_content,
                    uploaded, downloaded
                )
            )
            .build()

        if (asForeground) {
            service.startForegroundCompat(R.id.nf_clash_status, notification)
        } else {
            runCatching {
                NotificationManagerCompat.from(service).notify(R.id.nf_clash_status, notification)
            }
        }
    }

    override suspend fun run() = coroutineScope {
        val screenToggle = receiveBroadcast(false, Channel.CONFLATED) {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }

        val profileLoaded = receiveBroadcast(capacity = Channel.CONFLATED) {
            addAction(Intents.ACTION_PROFILE_LOADED)
        }

        var shouldUpdate = service.getSystemService<PowerManager>()?.isInteractive ?: true

        // Seed title in case ConfigurationModule finished loading before this receiver attached.
        StatusProvider.currentProfile?.let {
            builder.setContentTitle(it)
            update(asForeground = true)
        }

        val ticker = ticker(TimeUnit.SECONDS.toMillis(1))

        while (true) {
            select<Unit> {
                screenToggle.onReceive {
                    when (it.action) {
                        Intent.ACTION_SCREEN_ON ->
                            shouldUpdate = true
                        Intent.ACTION_SCREEN_OFF ->
                            shouldUpdate = false
                    }
                }
                profileLoaded.onReceive {
                    builder.setContentTitle(StatusProvider.currentProfile ?: "Not selected")
                    update(asForeground = true)
                }
                if (shouldUpdate) {
                    ticker.onReceive {
                        update()
                    }
                }
            }
        }
    }
}