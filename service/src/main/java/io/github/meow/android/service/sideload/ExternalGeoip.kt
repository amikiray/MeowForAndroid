package io.github.meow.android.service.sideload

import android.content.Context
import android.content.pm.PackageManager
import io.github.meow.android.common.constants.Metadata
import io.github.meow.android.common.log.Log
import java.io.ByteArrayOutputStream
import java.io.IOException

private const val MAX_SIDELOAD_GEOIP_BYTES = 64 * 1024 * 1024

fun Context.readGeoipDatabaseFrom(packageName: String): ByteArray? {
    return try {
        val appInfo = packageManager.getApplicationInfo(packageName, PackageManager.GET_META_DATA)
        val path = appInfo.metaData?.getString(Metadata.GEOIP_FILE_NAME) ?: return null

        createPackageContext(packageName, 0)
            .resources.assets.open(path).use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > MAX_SIDELOAD_GEOIP_BYTES) {
                        throw IOException("GeoIP database exceeds ${MAX_SIDELOAD_GEOIP_BYTES / (1024 * 1024)} MiB limit")
                    }
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
    } catch (e: PackageManager.NameNotFoundException) {
        Log.w("Sideload geoip: $packageName not found", e)

        null
    }
}