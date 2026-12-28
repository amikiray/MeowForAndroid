package io.github.meow.android.log

import androidx.collection.CircularArray
import io.github.meow.android.core.model.LogMessage
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class LogcatCache {
    data class Snapshot(val messages: List<LogMessage>, val removed: Int, val appended: Int)

    private val array = CircularArray<LogMessage>(CAPACITY)
    private val lock = Mutex()

    private var removed: Int = 0
    private var appended: Int = 0

    suspend fun append(msg: LogMessage) {
        lock.withLock {
            if (array.size() >= CAPACITY) {
                array.removeFromStart(1)

                removed++
            }

            array.addLast(msg)

            appended++
        }
    }

    suspend fun snapshot(full: Boolean): Snapshot? {
        return lock.withLock {
            if (!full && removed == 0 && appended == 0) {
                return@withLock null
            }

            val size = array.size()
            val snap = if (full) {
                Snapshot(
                    List(size) { array[it] },
                    0,
                    size
                )
            } else {
                Snapshot(
                    List(size) { array[it] },
                    removed,
                    appended
                )
            }

            removed = 0
            appended = 0
            snap
        }
    }

    companion object {
        const val CAPACITY = 128
    }
}
