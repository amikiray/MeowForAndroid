package io.github.meow.android.core.bridge

import android.net.Uri
import androidx.annotation.Keep
import io.github.meow.android.common.Global
import java.io.FileNotFoundException

@Keep
object Content {
    @JvmStatic
    fun open(url: String): Int {
        val uri = Uri.parse(url)

        if (uri.scheme != "content") {
            throw UnsupportedOperationException("Unsupported scheme ${uri.scheme}")
        }

        val pkg = Global.application.packageName
        val authority = uri.authority?.lowercase()
        if (authority == null || authority == pkg.lowercase() || authority.startsWith("${pkg.lowercase()}.")) {
            throw SecurityException("Access to internal content provider '$authority' is denied")
        }

        return Global.application.contentResolver.openFileDescriptor(uri, "r")?.detachFd()
            ?: throw FileNotFoundException("$uri not found")
    }
}
