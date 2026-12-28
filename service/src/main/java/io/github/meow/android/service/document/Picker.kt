package io.github.meow.android.service.document

import android.content.Context
import android.provider.DocumentsContract
import io.github.meow.android.service.ProfileProcessor
import io.github.meow.android.service.R
import io.github.meow.android.service.data.ImportedDao
import io.github.meow.android.service.data.Pending
import io.github.meow.android.service.data.PendingDao
import io.github.meow.android.service.model.Profile
import io.github.meow.android.service.util.importedDir
import io.github.meow.android.service.util.pendingDir
import java.io.File
import java.io.FileNotFoundException
import java.util.*

class Picker(private val context: Context) {
    suspend fun list(path: Path): List<Document> {
        if (path.uuid == null) {
            return ImportedDao().queryAllUUIDs().map {
                pick(path.copy(uuid = it), false)
            }
        }

        if (path.scope == null) {
            return listOf(Path.Scope.Configuration, Path.Scope.Providers).map {
                pick(path.copy(scope = it), false)
            }
        }

        val parent = pick(path, false)

        if (parent !is FileDocument)
            return emptyList()

        return (parent.file.list() ?: emptyArray()).map {
            pick(path.copy(relative = (path.relative ?: emptyList()) + it), false)
        }
    }

    suspend fun pick(path: Path, writable: Boolean): Document {
        if (path.uuid == null) {
            return VirtualDocument(
                "",
                context.getString(R.string.clash_for_android),
                DocumentsContract.Document.MIME_TYPE_DIR,
                0,
                0,
                setOf(Flag.Virtual),
            )
        }

        if (path.scope == null) {
            if (writable)
                throw IllegalArgumentException("invalid open mode")

            val imported = ImportedDao().queryByUUID(path.uuid)
            val pending = PendingDao().queryByUUID(path.uuid)

            return VirtualDocument(
                id = path.uuid.toString(),
                name = pending?.name ?: imported?.name
                ?: throw FileNotFoundException("profile not found"),
                mimeType = DocumentsContract.Document.MIME_TYPE_DIR,
                size = 0,
                updatedAt = 0,
                flags = setOf(Flag.Virtual),
            )
        }

        if (path.relative == null) {
            if (path.scope == Path.Scope.Configuration) {
                val existingImported = ImportedDao().queryByUUID(path.uuid)
                val existingPending = PendingDao().queryByUUID(path.uuid)
                val type = existingPending?.type ?: existingImported?.type
                ?: throw FileNotFoundException("profile not found")

                if (writable && type != Profile.Type.File)
                    throw IllegalArgumentException("invalid open mode")

                if (writable) {
                    cloneToPending(path.uuid)
                }

                val imported = ImportedDao().queryByUUID(path.uuid)
                val pending = PendingDao().queryByUUID(path.uuid)

                val flags: Set<Flag> = if (type == Profile.Type.File)
                    setOf(Flag.Writable)
                else
                    emptySet()

                return FileDocument(
                    file = when {
                        pending != null -> context.pendingDir.resolve(pending.uuid.toString())
                        imported != null -> context.importedDir.resolve(imported.uuid.toString())
                        else -> throw FileNotFoundException("profile not found")
                    }.resolve("config.yaml"),
                    flags = flags,
                    idOverride = Paths.CONFIGURATION_ID,
                    nameOverride = context.getString(R.string.configuration_yaml)
                )
            } else {
                if (writable) {
                    cloneToPending(path.uuid)
                }

                val imported = ImportedDao().queryByUUID(path.uuid)
                val pending = PendingDao().queryByUUID(path.uuid)

                return FileDocument(
                    file = when {
                        pending != null -> context.pendingDir.resolve(pending.uuid.toString())
                        imported != null -> context.importedDir.resolve(imported.uuid.toString())
                        else -> throw FileNotFoundException("profile not found")
                    }.resolve("providers"),
                    idOverride = Paths.PROVIDERS_ID,
                    nameOverride = context.getString(R.string.provider_files),
                    flags = setOf(Flag.Virtual)
                )
            }
        }

        if (path.scope != Path.Scope.Providers)
            throw FileNotFoundException("invalid path")

        if (writable) {
            cloneToPending(path.uuid)
        }

        val imported = ImportedDao().queryByUUID(path.uuid)
        val pending = PendingDao().queryByUUID(path.uuid)
        val providersDir = when {
            pending != null -> context.pendingDir.resolve(pending.uuid.toString())
            imported != null -> context.importedDir.resolve(imported.uuid.toString())
            else -> throw FileNotFoundException("profile not found")
        }.resolve("providers")

        val target = providersDir.resolve(path.relative.joinToString(separator = "/"))
        val providersCanonical = providersDir.canonicalFile
        val targetCanonical = target.canonicalFile
        val rootPrefix = providersCanonical.path.let {
            if (it.endsWith(File.separator)) it else "$it${File.separator}"
        }
        if (targetCanonical != providersCanonical && !targetCanonical.path.startsWith(rootPrefix)) {
            throw SecurityException("path escapes providers directory")
        }

        return FileDocument(
            file = target,
            flags = setOf(Flag.Writable, Flag.Deletable)
        )
    }

    private suspend fun cloneToPending(uuid: UUID) {
        ProfileProcessor.withProfileLock {
            if (PendingDao().queryByUUID(uuid) != null)
                return@withProfileLock

            val imported =
                ImportedDao().queryByUUID(uuid) ?: throw FileNotFoundException("profile not found")

            val source = context.importedDir.resolve(uuid.toString())
            val target = context.pendingDir.resolve(uuid.toString())

            target.deleteRecursively()
            source.copyRecursively(target)

            PendingDao().insert(
                Pending(
                    imported.uuid,
                    imported.name,
                    imported.type,
                    imported.source,
                    imported.interval
                )
            )
        }
    }
}