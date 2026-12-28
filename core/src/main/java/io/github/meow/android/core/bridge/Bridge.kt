package io.github.meow.android.core.bridge

import android.os.Build
import androidx.annotation.Keep
import io.github.meow.android.common.Global
import io.github.meow.android.common.log.Log
import kotlinx.coroutines.CompletableDeferred
import java.io.File

@Keep
object Bridge {
    external fun nativeReset()
    external fun nativeForceGc()
    external fun nativeSuspend(suspend: Boolean)
    external fun nativeQueryTunnelState(): String
    external fun nativeQueryTrafficNow(): Long
    external fun nativeQueryTrafficTotal(): Long
    external fun nativeNotifyDnsChanged(dnsList: String)
    external fun nativeNotifyTimeZoneChanged(name: String, offset: Int)
    external fun nativeNotifyInstalledAppChanged(uidList: String)
    external fun nativeStartTun(fd: Int, gateway: String, portal: String, dns: String, cb: TunInterface)
    external fun nativeStopTun()
    external fun nativeStartHttp(listenAt: String): String?
    external fun nativeStopHttp()
    external fun nativeQueryGroupNames(excludeNotSelectable: Boolean): String
    external fun nativeQueryGroup(name: String, sort: String): String?
    external fun nativeHealthCheck(completable: CompletableDeferred<Unit>, name: String)
    external fun nativeHealthCheckAll()
    external fun nativePatchSelector(selector: String, name: String): Boolean
    external fun nativeFetchAndValid(
        completable: FetchCallback,
        path: String,
        url: String,
        force: Boolean
    )

    external fun nativeLoad(completable: CompletableDeferred<Unit>, path: String)
    external fun nativeQueryProviders(): String
    external fun nativeUpdateProvider(
        completable: CompletableDeferred<Unit>,
        type: String,
        name: String
    )

    external fun nativeReadOverride(slot: Int): String
    external fun nativeWriteOverride(slot: Int, content: String)
    external fun nativeClearOverride(slot: Int)
    external fun nativeInstallSideloadGeoip(data: ByteArray?)
    external fun nativeQueryConfiguration(): String
    external fun nativeSubscribeLogcat(callback: LogcatInterface): Long
    external fun nativeUnsubscribeLogcat(subscriptionId: Long)

    private external fun nativeInit(home: String, versionName: String, sdkVersion: Int)

    init {
        System.loadLibrary("bridge")

        val ctx = Global.application

        val homeDir = ctx.filesDir.resolve("meow").apply { mkdirs() }
        val home = homeDir.absolutePath
        val versionName = ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName
        val sdkVersion = Build.VERSION.SDK_INT

        seedGeoipDatabase(ctx, homeDir)

        Log.d("Home = $home")

        nativeInit(home, versionName, sdkVersion)
    }

    private fun seedGeoipDatabase(ctx: android.content.Context, homeDir: File) {
        val defaultMmdb = homeDir.resolve("Country.mmdb.default")
        val activeMmdb = homeDir.resolve("Country.mmdb")
        val sideloadMarker = homeDir.resolve("Country.mmdb.sideload")
        val apkModified = File(ctx.packageCodePath).lastModified()

        runCatching {
            var updatedDefault = false
            if (!defaultMmdb.exists() || defaultMmdb.lastModified() < apkModified) {
                ctx.assets.open("Country.mmdb").use { input ->
                    val tmp = homeDir.resolve("Country.mmdb.default.tmp")
                    try {
                        tmp.outputStream().use { output -> input.copyTo(output) }
                        if (!tmp.renameTo(defaultMmdb)) {
                            tmp.copyTo(defaultMmdb, overwrite = true)
                            tmp.delete()
                        }
                        updatedDefault = true
                    } catch (e: Exception) {
                        tmp.delete()
                        throw e
                    }
                }
            }
            if (defaultMmdb.exists() && (!activeMmdb.exists() || (updatedDefault && !sideloadMarker.exists()))) {
                val tmp = homeDir.resolve("Country.mmdb.tmp")
                try {
                    defaultMmdb.copyTo(tmp, overwrite = true)
                    if (!tmp.renameTo(activeMmdb)) {
                        tmp.copyTo(activeMmdb, overwrite = true)
                        tmp.delete()
                    }
                } catch (e: Exception) {
                    tmp.delete()
                    throw e
                }
            }
        }.onFailure {
            Log.w("Seed GeoIP database skipped: ${it.message}")
        }
    }
}