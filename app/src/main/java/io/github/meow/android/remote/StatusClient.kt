package io.github.meow.android.remote

import android.content.Context
import android.net.Uri
import io.github.meow.android.common.constants.Authorities
import io.github.meow.android.common.log.Log
import io.github.meow.android.service.StatusProvider

class StatusClient(private val context: Context) {
    data class Status(val running: Boolean, val profile: String?)

    private val uri: Uri
        get() {
            return Uri.Builder()
                .scheme("content")
                .authority(Authorities.STATUS_PROVIDER)
                .build()
        }

    fun status(): Status {
        return try {
            val result = context.contentResolver.call(
                uri,
                StatusProvider.METHOD_CURRENT_PROFILE,
                null,
                null
            )

            // The provider returns null while the service is stopped and a Bundle
            // (possibly with a null profile name) while it is running.
            if (result != null)
                Status(running = true, profile = result.getString("name"))
            else
                Status(running = false, profile = null)
        } catch (e: Exception) {
            Log.w("Query service status: $e", e)

            Status(running = false, profile = null)
        }
    }
}
