package io.github.meow.android

import android.app.Application
import android.content.Context
import io.github.meow.android.common.Global
import io.github.meow.android.common.compat.currentProcessName
import io.github.meow.android.common.log.Log
import io.github.meow.android.remote.Remote
import io.github.meow.android.service.util.sendServiceRecreated

@Suppress("unused")
class MainApplication : Application() {
    override fun attachBaseContext(base: Context?) {
        super.attachBaseContext(base)

        Global.init(this)
    }

    override fun onCreate() {
        super.onCreate()

        val processName = currentProcessName

        Log.d("Process $processName started")

        if (processName == packageName) {
            Remote.launch()
        } else {
            sendServiceRecreated()
        }
    }

    fun finalize() {
        Global.destroy()
    }
}