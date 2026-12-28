package io.github.meow.android.service

import android.content.Context
import android.net.Uri
import io.github.meow.android.common.log.Log
import io.github.meow.android.core.Clash
import io.github.meow.android.service.data.Imported
import io.github.meow.android.service.data.ImportedDao
import io.github.meow.android.service.data.Pending
import io.github.meow.android.service.data.PendingDao
import io.github.meow.android.service.model.Profile
import io.github.meow.android.service.remote.IFetchObserver
import io.github.meow.android.service.store.ServiceStore
import io.github.meow.android.service.util.importedDir
import io.github.meow.android.service.util.pendingDir
import io.github.meow.android.service.util.processingDir
import io.github.meow.android.service.util.sendProfileChanged
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.*
import java.util.concurrent.TimeUnit

object ProfileProcessor {
    private val profileLock = Mutex()
    private val processLock = Mutex()

    suspend fun <T> withProfileLock(block: suspend () -> T): T {
        return profileLock.withLock { block() }
    }

    /**
     * Atomically replaces [target] with a copy of [source] via sibling staging
     * and backup directories so a crash or ENOSPC mid-copy never destroys a
     * previously valid imported profile.
     */
    private fun replaceDirectoryAtomically(source: File, target: File) {
        val parent = target.parentFile ?: throw IOException("missing parent for ${target.path}")
        parent.mkdirs()

        val staged = File(parent, "${target.name}.new")
        val backup = File(parent, "${target.name}.old")

        staged.deleteRecursively()
        backup.deleteRecursively()

        try {
            if (!source.copyRecursively(staged, overwrite = true)) {
                throw IOException("failed to stage profile directory ${target.name}")
            }

            val hadTarget = target.exists()
            if (hadTarget && !target.renameTo(backup)) {
                throw IOException("failed to back up existing profile directory ${target.name}")
            }

            if (!staged.renameTo(target)) {
                if (hadTarget) {
                    backup.renameTo(target)
                }
                throw IOException("failed to commit profile directory ${target.name}")
            }

            backup.deleteRecursively()
        } catch (e: Exception) {
            staged.deleteRecursively()
            throw e
        }
    }

    suspend fun apply(context: Context, uuid: UUID, callback: IFetchObserver? = null) {
        withContext(NonCancellable) {
            processLock.withLock {
                try {
                    val snapshot = profileLock.withLock {
                        val pending = PendingDao().queryByUUID(uuid)
                            ?: throw IllegalArgumentException("profile $uuid not found")

                        pending.enforceFieldValid()

                        context.processingDir.deleteRecursively()
                        context.processingDir.mkdirs()

                        context.pendingDir.resolve(pending.uuid.toString())
                            .copyRecursively(context.processingDir, overwrite = true)

                        pending
                    }

                    val force = snapshot.type != Profile.Type.File
                    var cb = callback

                    Clash.fetchAndValid(context.processingDir, snapshot.source, force) {
                        try {
                            cb?.updateStatus(it)
                        } catch (e: Exception) {
                            cb = null

                            Log.w("Report fetch status: $e", e)
                        }
                    }.await()

                    profileLock.withLock {
                        if (PendingDao().queryByUUID(snapshot.uuid) == snapshot) {
                            replaceDirectoryAtomically(
                                context.processingDir,
                                context.importedDir.resolve(snapshot.uuid.toString())
                            )

                            val old = ImportedDao().queryByUUID(snapshot.uuid)

                            val new = Imported(
                                snapshot.uuid,
                                snapshot.name,
                                snapshot.type,
                                snapshot.source,
                                snapshot.interval,
                                old?.createdAt ?: System.currentTimeMillis()
                            )

                            if (old != null) {
                                ImportedDao().update(new)
                            } else {
                                ImportedDao().insert(new)
                            }

                            PendingDao().remove(snapshot.uuid)

                            context.pendingDir.resolve(snapshot.uuid.toString())
                                .deleteRecursively()

                            context.sendProfileChanged(snapshot.uuid)
                        }
                    }
                } finally {
                    context.processingDir.deleteRecursively()
                }
            }
        }
    }

    suspend fun update(context: Context, uuid: UUID, callback: IFetchObserver?) {
        withContext(NonCancellable) {
            processLock.withLock {
                try {
                    val snapshot = profileLock.withLock {
                        val imported = ImportedDao().queryByUUID(uuid)
                            ?: throw IllegalArgumentException("profile $uuid not found")

                        context.processingDir.deleteRecursively()
                        context.processingDir.mkdirs()

                        context.importedDir.resolve(imported.uuid.toString())
                            .copyRecursively(context.processingDir, overwrite = true)

                        imported
                    }

                    var cb = callback

                    Clash.fetchAndValid(context.processingDir, snapshot.source, true) {
                        try {
                            cb?.updateStatus(it)
                        } catch (e: Exception) {
                            cb = null

                            Log.w("Report fetch status: $e", e)
                        }
                    }.await()

                    profileLock.withLock {
                        if (ImportedDao().exists(snapshot.uuid)) {
                            replaceDirectoryAtomically(
                                context.processingDir,
                                context.importedDir.resolve(snapshot.uuid.toString())
                            )

                            context.sendProfileChanged(snapshot.uuid)
                        }
                    }
                } finally {
                    context.processingDir.deleteRecursively()
                }
            }
        }
    }

    suspend fun delete(context: Context, uuid: UUID) {
        withContext(NonCancellable) {
            profileLock.withLock {
                ImportedDao().remove(uuid)
                PendingDao().remove(uuid)

                val store = ServiceStore(context)
                if (store.activeProfile == uuid) {
                    store.activeProfile = null
                }

                val pending = context.pendingDir.resolve(uuid.toString())
                val imported = context.importedDir.resolve(uuid.toString())

                pending.deleteRecursively()
                imported.deleteRecursively()

                context.sendProfileChanged(uuid)
            }
        }
    }

    suspend fun release(context: Context, uuid: UUID): Boolean {
        return withContext(NonCancellable) {
            profileLock.withLock {
                PendingDao().remove(uuid)

                context.pendingDir.resolve(uuid.toString()).deleteRecursively()
            }
        }
    }

    suspend fun active(context: Context, uuid: UUID) {
        withContext(NonCancellable) {
            profileLock.withLock {
                if (ImportedDao().exists(uuid)) {
                    val store = ServiceStore(context)

                    store.activeProfile = uuid

                    context.sendProfileChanged(uuid)
                }
            }
        }
    }

    private fun Pending.enforceFieldValid() {
        val scheme = Uri.parse(source)?.scheme?.lowercase(Locale.getDefault())

        when {
            name.isBlank() ->
                throw IllegalArgumentException("Empty name")
            source.isEmpty() && type != Profile.Type.File ->
                throw IllegalArgumentException("Invalid url")
            source.isNotEmpty() && when (type) {
                Profile.Type.External -> scheme != "content" && scheme != "https" && scheme != "http"
                else -> scheme != "https" && scheme != "http"
            } ->
                throw IllegalArgumentException("Unsupported url $source")
            interval != 0L && TimeUnit.MILLISECONDS.toMinutes(interval) < 15 ->
                throw IllegalArgumentException("Invalid interval")
        }
    }
}