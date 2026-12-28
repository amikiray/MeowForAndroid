package io.github.meow.android.service.clash.module

import android.app.Service
import io.github.meow.android.common.constants.Intents
import io.github.meow.android.common.log.Log
import io.github.meow.android.core.Clash
import io.github.meow.android.core.model.Provider
import io.github.meow.android.service.ProfileProcessor
import io.github.meow.android.service.StatusProvider
import io.github.meow.android.service.data.ImportedDao
import io.github.meow.android.service.data.SelectionDao
import io.github.meow.android.service.store.ServiceStore
import io.github.meow.android.service.util.importedDir
import io.github.meow.android.service.util.sendProfileLoaded
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.select
import java.util.*

class ConfigurationModule(
    service: Service,
    private val awaitDependencies: suspend () -> Unit = {},
) : Module<ConfigurationModule.LoadException>(service) {
    data class LoadException(val message: String)

    private val store = ServiceStore(service)
    private val reload = Channel<Unit>(Channel.CONFLATED)
    val initialLoaded = CompletableDeferred<Unit>()

    override suspend fun run() {
        val broadcasts = receiveBroadcast {
            addAction(Intents.ACTION_PROFILE_CHANGED)
            addAction(Intents.ACTION_OVERRIDE_CHANGED)
        }

        awaitDependencies()

        var loaded: UUID? = null

        reload.trySend(Unit)

        while (true) {
            val changed: UUID? = select {
                broadcasts.onReceive {
                    if (it.action == Intents.ACTION_PROFILE_CHANGED)
                        it.getStringExtra(Intents.EXTRA_UUID)?.let(UUID::fromString)
                    else
                        null
                }
                reload.onReceive {
                    null
                }
            }

            try {
                val current = store.activeProfile
                    ?: throw NullPointerException("No profile selected")

                if (current == loaded && changed != null && changed != loaded)
                    continue

                loaded = current

                val active = ProfileProcessor.withProfileLock {
                    val imported = ImportedDao().queryByUUID(current)
                        ?: throw NullPointerException("No profile selected")

                    Clash.load(service.importedDir.resolve(imported.uuid.toString())).await()
                    imported
                }

                val hasPendingProxyProviders = Clash.queryProviders().any {
                    it.type == Provider.Type.Proxy &&
                        it.vehicleType == Provider.VehicleType.HTTP &&
                        it.updatedAt == 0L
                }

                val remove = SelectionDao().querySelections(active.uuid)
                    .filterNot { Clash.patchSelector(it.proxy, it.selected) }
                    .map { it.proxy }

                // Avoid permanently wiping persisted selections while deferred HTTP
                // proxy-providers have not finished populating their member proxies yet.
                if (!hasPendingProxyProviders && remove.isNotEmpty()) {
                    SelectionDao().removeSelections(active.uuid, remove)
                }

                StatusProvider.currentProfile = active.name

                service.sendProfileLoaded(current)

                initialLoaded.complete(Unit)

                Log.d("Profile ${active.name} loaded")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return enqueueEvent(LoadException(e.message ?: "Unknown"))
            }
        }
    }
}