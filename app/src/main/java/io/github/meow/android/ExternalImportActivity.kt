package io.github.meow.android

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import io.github.meow.android.common.log.Log
import io.github.meow.android.common.util.intent
import io.github.meow.android.common.util.setUUID
import io.github.meow.android.service.model.Profile
import io.github.meow.android.util.withProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.*

class ExternalImportActivity : Activity(), CoroutineScope by MainScope() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (intent.action != Intent.ACTION_VIEW)
            return finish()

        val uri = intent.data ?: return finish()
        if (!uri.isHierarchical)
            return finish()

        val url = uri.getQueryParameter("url")?.trim() ?: return finish()
        val parsedUrl = runCatching { Uri.parse(url) }.getOrNull() ?: return finish()
        val scheme = parsedUrl.scheme?.lowercase(Locale.ROOT)
        if ((scheme != "http" && scheme != "https") || parsedUrl.host.isNullOrBlank()) {
            Log.w("Rejected external import URL with unsupported scheme: $scheme")
            return finish()
        }

        launch {
            try {
                val uuid = withProfile {
                    val type = when (uri.getQueryParameter("type")?.lowercase(Locale.ROOT)) {
                        "url" -> Profile.Type.Url
                        "file" -> Profile.Type.File
                        else -> Profile.Type.Url
                    }
                    val name = uri.getQueryParameter("name")?.takeIf { it.isNotBlank() }
                        ?: getString(R.string.new_profile)

                    create(type, name).also {
                        patch(it, name, url, 0)
                    }
                }

                if (isActive && !isFinishing && !isDestroyed) {
                    startActivity(PropertiesActivity::class.intent.setUUID(uuid))
                }
            } catch (e: Exception) {
                Log.w("External import failed: $e", e)
            } finally {
                if (!isFinishing && !isDestroyed) {
                    finish()
                }
            }
        }
    }

    override fun onDestroy() {
        cancel()
        super.onDestroy()
    }
}