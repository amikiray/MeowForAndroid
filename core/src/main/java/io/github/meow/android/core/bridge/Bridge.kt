package io.github.meow.android.core.bridge

import android.os.Build
import android.os.ParcelFileDescriptor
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
    external fun nativeSubscribeLogcat(callback: LogcatInterface)

    private external fun nativeInit(home: String, versionName: String, sdkVersion: Int)

    init {
        System.loadLibrary("bridge")

        val ctx = Global.application

        ParcelFileDescriptor.open(File(ctx.packageCodePath), ParcelFileDescriptor.MODE_READ_ONLY)
            .detachFd()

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
        val apkModified = File(ctx.packageCodePath).lastModified()

        runCatching {
            if (!defaultMmdb.exists() || defaultMmdb.lastModified() < apkModified) {
                ctx.assets.open("Country.mmdb").use { input ->
                    val tmp = homeDir.resolve("Country.mmdb.default.tmp")
                    tmp.outputStream().use { output -> input.copyTo(output) }
                    tmp.renameTo(defaultMmdb)
                }
            }
            if (!activeMmdb.exists() && defaultMmdb.exists()) {
                defaultMmdb.copyTo(activeMmdb, overwrite = false)
            }
        }.onFailure {
            Log.w("Seed GeoIP database skipped: ${it.message}")
        }
    }
}