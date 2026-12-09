package io.github.meow.android.core.bridge

import androidx.annotation.Keep

@Keep
interface TunInterface {
    fun markSocket(fd: Int): Boolean
    fun querySocketUid(protocol: Int, source: String, target: String): Int
    fun onTunStopped(reason: String?)
}