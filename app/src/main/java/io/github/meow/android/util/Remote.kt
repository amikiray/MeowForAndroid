package io.github.meow.android.util

import android.os.DeadObjectException
import io.github.meow.android.common.log.Log
import io.github.meow.android.remote.Remote
import io.github.meow.android.service.remote.IClashManager
import io.github.meow.android.service.remote.IProfileManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

suspend fun <T> withClash(
    context: CoroutineContext = Dispatchers.IO,
    block: suspend IClashManager.() -> T
): T {
    while (true) {
        val remote = Remote.service.remote.get()

        try {
            return withContext(context) {
                val client = remote.clash()
                client.block()
            }
        } catch (e: DeadObjectException) {
            Log.w("Remote services panic")

            Remote.service.remote.reset(remote)
        }
    }
}

suspend fun <T> withProfile(
    context: CoroutineContext = Dispatchers.IO,
    block: suspend IProfileManager.() -> T
): T {
    while (true) {
        val remote = Remote.service.remote.get()

        try {
            return withContext(context) {
                val client = remote.profile()
                client.block()
            }
        } catch (e: DeadObjectException) {
            Log.w("Remote services panic")

            Remote.service.remote.reset(remote)
        }
    }
}
