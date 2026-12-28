package io.github.meow.android.service.clash

import io.github.meow.android.common.log.Log
import io.github.meow.android.core.Clash
import io.github.meow.android.service.clash.module.Module
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val globalLock = Mutex()

interface ClashRuntimeScope {
    fun <E, T : Module<E>> install(module: T): T
}

interface ClashRuntime {
    fun launch()
    fun requestGc()
}

fun CoroutineScope.clashRuntime(
    onTerminated: () -> Unit = {},
    block: suspend ClashRuntimeScope.() -> Unit,
): ClashRuntime {
    return object : ClashRuntime {
        override fun launch() {
            launch(Dispatchers.IO) {
                globalLock.withLock {
                    Log.d("ClashRuntime: initialize")

                    try {
                        Clash.reset()
                        Clash.clearOverride(Clash.OverrideSlot.Session)

                        val moduleJob = SupervisorJob(coroutineContext[Job])
                        val moduleExceptionHandler = CoroutineExceptionHandler { _, throwable ->
                            Log.e("ClashRuntime module error: ${throwable.message}", throwable)
                        }
                        val moduleScope = CoroutineScope(
                            coroutineContext + moduleJob + moduleExceptionHandler
                        )

                        try {
                            val scope = object : ClashRuntimeScope {
                                override fun <E, T : Module<E>> install(module: T): T {
                                    moduleScope.launch {
                                        module.execute()
                                    }

                                    return module
                                }
                            }

                            scope.block()
                        } finally {
                            withContext(NonCancellable) {
                                moduleJob.cancelAndJoin()
                            }
                        }
                    } finally {
                        withContext(NonCancellable) {
                            Clash.reset()
                            Clash.clearOverride(Clash.OverrideSlot.Session)

                            Log.d("ClashRuntime: destroyed")
                        }
                    }
                }

                // Tear down all modules and reset the native core on Dispatchers.IO before
                // asking Android to destroy the service, so Service.onDestroy() returns
                // immediately without blocking the `:background` main thread.
                onTerminated()
            }
        }

        override fun requestGc() {
            Clash.forceGc()
        }
    }
}