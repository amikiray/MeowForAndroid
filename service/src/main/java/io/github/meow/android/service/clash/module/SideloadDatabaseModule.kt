package io.github.meow.android.service.clash.module

import android.app.Service
import android.content.Intent
import io.github.meow.android.common.constants.Intents
import io.github.meow.android.common.log.Log
import io.github.meow.android.core.Clash
import io.github.meow.android.service.sideload.readGeoipDatabaseFrom
import io.github.meow.android.service.store.ServiceStore
import io.github.meow.android.service.util.packageName
import io.github.meow.android.service.util.sendOverrideChanged
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.select
import java.io.FileNotFoundException
import java.io.IOException

class SideloadDatabaseModule(service: Service) :
    Module<SideloadDatabaseModule.LoadException>(service) {
    data class LoadException(val message: String)

    private val store = ServiceStore(service)
    private val initialReady = CompletableDeferred<Unit>()
    private var current: String? = null

    suspend fun awaitInitial() {
        initialReady.await()
    }

    override suspend fun run() {
        val packagesChanged = receiveBroadcast(false) {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addAction(Intent.ACTION_PACKAGE_FULLY_REMOVED)
            addDataScheme("package")
        }
        val configChanged = receiveBroadcast(capacity = Channel.CONFLATED) {
            addAction(Intents.ACTION_PROFILE_CHANGED)
            addAction(Intents.ACTION_OVERRIDE_CHANGED)
        }
        val initial = Channel<Unit>(1).apply { send(Unit) }

        try {
            while (true) {
                val (reload, force, fromInitial) = select<Triple<Boolean, Boolean, Boolean>> {
                    packagesChanged.onReceive {
                        val matched = when (it.action) {
                            Intent.ACTION_PACKAGE_ADDED -> it.packageName == store.sideloadGeoip
                            Intent.ACTION_PACKAGE_REPLACED,
                            Intent.ACTION_PACKAGE_FULLY_REMOVED -> it.packageName == current
                            else -> false
                        }
                        Triple(matched, true, false)
                    }
                    configChanged.onReceive {
                        Triple(true, false, false)
                    }
                    initial.onReceive {
                        Triple(true, true, true)
                    }
                }

                if (!reload) continue

                val pkg = store.sideloadGeoip

                try {
                    val changed = pkg != current
                    if (!force && !changed)
                        continue

                    current = pkg

                    if (pkg.isNotBlank()) {
                        val data = service.readGeoipDatabaseFrom(pkg)

                        Clash.installSideloadGeoip(data)

                        if (data != null) {
                            Log.d("Sideload geoip loaded, pkg = $pkg")
                        } else {
                            Log.d("Sideload geoip not found, restored built-in")
                        }
                    } else {
                        Clash.installSideloadGeoip(null)
                        Log.d("Sideload geoip cleared, restored built-in")
                    }

                    if (fromInitial) {
                        initialReady.complete(Unit)
                    } else if (changed || force) {
                        // Reload active engine so in-memory MMDB reflects updated Country.mmdb.
                        service.sendOverrideChanged()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: FileNotFoundException) {
                    return enqueueEvent(LoadException("file $pkg/assets/${e.message} not found"))
                } catch (e: IOException) {
                    return enqueueEvent(LoadException("read data from $pkg: ${e.message}"))
                } catch (e: Exception) {
                    return enqueueEvent(LoadException(e.toString()))
                }
            }
        } finally {
            initialReady.complete(Unit)
        }
    }
}