package io.github.meow.android.core.util

import io.github.meow.android.core.model.Traffic
import java.util.Locale

fun Traffic.trafficUpload(): String {
    return trafficString(scaleTraffic(this ushr 32))
}

fun Traffic.trafficDownload(): String {
    return trafficString(scaleTraffic(this and 0xFFFFFFFF))
}

fun Traffic.trafficTotal(): String {
    val upload = scaleTraffic(this ushr 32)
    val download = scaleTraffic(this and 0xFFFFFFFF)

    return trafficString(upload + download)
}

private fun trafficString(scaled: Long): String {
    return when {
        scaled >= 1024L * 1024 * 1024 * 100 ->
            String.format(Locale.US, "%.1f GB", scaled.toDouble() / (1024.0 * 1024.0 * 1024.0 * 100.0))
        scaled >= 1024L * 1024 * 100 ->
            String.format(Locale.US, "%.1f MB", scaled.toDouble() / (1024.0 * 1024.0 * 100.0))
        else ->
            String.format(Locale.US, "%.1f KB", scaled.toDouble() / (1024.0 * 100.0))
    }
}

private fun scaleTraffic(value: Long): Long {
    val type = (value ushr 30) and 0x3
    val data = value and 0x3FFFFFFF

    // Normalize all tiers to bytes * 100 so upload + download sums accurately across tiers.
    return when (type) {
        0L -> data * 100
        1L -> data * 1024
        2L -> data * 1024 * 1024
        3L -> data * 1024 * 1024 * 1024
        else -> throw IllegalArgumentException("invalid value type")
    }
}