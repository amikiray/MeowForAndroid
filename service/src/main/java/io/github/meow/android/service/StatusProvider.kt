package io.github.meow.android.service

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import io.github.meow.android.common.Global
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicLong

class StatusProvider : ContentProvider() {
    interface ServiceStateObserver {
        fun onServiceStarted() {}
        fun onServiceStopping() {}
        fun onServiceStopped(reason: String?) {}
        fun onProfileLoaded(profile: String?) {}
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        return when (method) {
            METHOD_CURRENT_PROFILE -> {
                return if (serviceRunning)
                    Bundle().apply {
                        putString("name", currentProfile)
                    }
                else
                    null
            }
            else -> super.call(method, arg, extras)
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? {
        throw IllegalArgumentException("Stub!")
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? {
        throw IllegalArgumentException("Stub!")
    }

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int {
        throw IllegalArgumentException("Stub!")
    }

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
        throw IllegalArgumentException("Stub!")
    }

    override fun getType(uri: Uri): String? {
        throw IllegalArgumentException("Stub!")
    }

    override fun onCreate(): Boolean {
        return true
    }

    companion object {
        const val METHOD_CURRENT_PROFILE = "currentProfile"

        private const val CLASH_SERVICE_RUNNING_FILE = "service_running.lock"
        private val mainHandler = Handler(Looper.getMainLooper())
        private val observers = CopyOnWriteArraySet<ServiceStateObserver>()
        private val listeningTileTokens = CopyOnWriteArraySet<Any>()
        private val tileSyncListeners = CopyOnWriteArraySet<Runnable>()
        private val tileSyncCounter = AtomicLong(0L)

        @Volatile
        var serviceRunning: Boolean = false
            set(value) {
                field = value

                shouldStartClashOnBoot = value
            }
        @Volatile
        var serviceStopping: Boolean = false
        var shouldStartClashOnBoot: Boolean
            get() = Global.application.filesDir.resolve(CLASH_SERVICE_RUNNING_FILE).exists()
            set(value) {
                Global.application.filesDir.resolve(CLASH_SERVICE_RUNNING_FILE).apply {
                    if (value)
                        createNewFile()
                    else
                        delete()
                }
            }
        @Volatile
        var currentProfile: String? = null

        val tileSyncGeneration: Long
            get() = tileSyncCounter.get()

        fun recordTileSync(): Long {
            val generation = tileSyncCounter.incrementAndGet()
            tileSyncListeners.forEach { it.run() }
            return generation
        }

        fun addTileSyncListener(listener: Runnable) {
            tileSyncListeners.add(listener)
        }

        fun removeTileSyncListener(listener: Runnable) {
            tileSyncListeners.remove(listener)
        }

        fun addObserver(observer: ServiceStateObserver) {
            observers.add(observer)
        }

        fun removeObserver(observer: ServiceStateObserver) {
            observers.remove(observer)
        }

        fun setTileListening(token: Any, listening: Boolean) {
            if (listening) {
                listeningTileTokens.add(token)
            } else {
                listeningTileTokens.remove(token)
            }
        }

        fun hasListeningObservers(): Boolean = listeningTileTokens.isNotEmpty()

        fun notifyStarted() = dispatch { it.onServiceStarted() }

        fun notifyStopping() = dispatch { it.onServiceStopping() }

        fun notifyStopped(reason: String?) = dispatch { it.onServiceStopped(reason) }

        fun notifyProfileLoaded(profile: String?) = dispatch { it.onProfileLoaded(profile) }

        private fun dispatch(action: (ServiceStateObserver) -> Unit) {
            if (observers.isEmpty())
                return

            val deliver = {
                observers.forEach(action)
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                deliver()
            } else {
                mainHandler.post(deliver)
            }
        }
    }
}