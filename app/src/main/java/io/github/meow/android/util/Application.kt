package io.github.meow.android.util

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Bundle
import java.io.File
import java.util.zip.ZipFile

object ApplicationObserver {
    private val activities: MutableSet<Activity> = mutableSetOf()

    private var visibleChanged: (Boolean) -> Unit = {}

    private var appVisible = false
        private set(value) {
            if (field != value) {
                field = value

                visibleChanged(value)
            }
        }

    val createdActivities: Set<Activity>
        get() = synchronized(activityObserver) { activities.toSet() }

    private val activityObserver = object : Application.ActivityLifecycleCallbacks {
        @Synchronized
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
            activities.add(activity)

            appVisible = true
        }

        @Synchronized
        override fun onActivityDestroyed(activity: Activity) {
            activities.remove(activity)

            appVisible = activities.isNotEmpty()
        }

        override fun onActivityStarted(activity: Activity) {}
        override fun onActivityStopped(activity: Activity) {}
        override fun onActivityPaused(activity: Activity) {}
        override fun onActivityResumed(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
    }

    fun onVisibleChanged(visibleChanged: (Boolean) -> Unit) {
        this.visibleChanged = visibleChanged
    }

    fun attach(application: Application) {
        application.registerActivityLifecycleCallbacks(activityObserver)
    }
}

fun Context.verifyApk(): Boolean {
    return try {
        val info = applicationInfo
        val sources = listOfNotNull(info.sourceDir) + info.splitSourceDirs.orEmpty()
        if (sources.isEmpty()) return false

        val regexNativeLibrary = Regex("lib/(\\S+)/libbridge.so")
        val availableAbi = Build.SUPPORTED_ABIS.toSet()
        val apkAbi = mutableSetOf<String>()
        for (source in sources) {
            val file = File(source)
            if (!file.exists()) continue
            ZipFile(file).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val match = regexNativeLibrary.matchEntire(entries.nextElement().name)
                    match?.groups?.get(1)?.value?.let(apkAbi::add)
                }
            }
        }

        availableAbi.intersect(apkAbi).isNotEmpty()
    } catch (e: Exception) {
        false
    }
}