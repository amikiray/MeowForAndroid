package io.github.meow.android.service.clash.module

import android.app.Service
import android.content.Intent
import android.content.pm.PackageInfo
import io.github.meow.android.common.log.Log
import io.github.meow.android.core.Clash
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.util.concurrent.TimeUnit

class AppListCacheModule(service: Service) : Module<Unit>(service) {
    private fun PackageInfo.uniqueUidName(): String =
        if (sharedUserId != null && sharedUserId.isNotBlank()) sharedUserId else packageName

    private suspend fun reload() {
        val packages = service.packageManager.getInstalledPackages(0)
            .groupBy { it.uniqueUidName() }
            .map { (_, v) ->
                val info = v[0]

                if (v.size == 1) {
                    // Force use package name if only one app in a single sharedUid group
                    // Example: firefox

                    info.applicationInfo.uid to info.packageName
                } else {
                    info.applicationInfo.uid to info.uniqueUidName()
                }
            }

        if (!currentCoroutineContext().isActive)
            return

        Clash.notifyInstalledAppsChanged(packages)

        Log.d("Installed ${packages.size} packages cached")
    }

    override suspend fun run() {
        val packageChanged = receiveBroadcast(false, Channel.CONFLATED) {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addDataScheme("package")
        }

        while (true) {
            reload()

            packageChanged.receive()

            delay(TimeUnit.SECONDS.toMillis(10))
        }
    }
}