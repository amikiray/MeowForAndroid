package io.github.meow.android.service.clash.module

import android.app.Service
import android.content.Intent
import io.github.meow.android.core.Clash
import java.util.*

class TimeZoneModule(service: Service) : Module<Unit>(service) {
    override suspend fun run() {
        val timeZones = receiveBroadcast(false) {
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }

        while (true) {
            val timeZone = TimeZone.getDefault()
            val offsetSecs = timeZone.getOffset(System.currentTimeMillis()) / 1000

            Clash.notifyTimeZoneChanged(timeZone.id, offsetSecs)

            timeZones.receive()
        }
    }
}