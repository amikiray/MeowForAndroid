@file:Suppress("BlockingMethodInNonBlockingContext")

package io.github.meow.android.service.data.migrations

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.core.text.isDigitsOnly
import io.github.meow.android.common.log.Log
import io.github.meow.android.service.data.Pending
import io.github.meow.android.service.data.PendingDao
import io.github.meow.android.service.model.Profile
import io.github.meow.android.service.util.generateProfileUUID
import io.github.meow.android.service.util.pendingDir
import io.github.meow.android.service.util.sendProfileChanged
import java.io.File

internal suspend fun migrationFromLegacy(context: Context) {
    val file = context.getDatabasePath("clash-config")

    if (!file.exists()) {
        return
    }

    Log.i("Migration from legacy database")

    try {
        SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
            .use { db ->
                val v = db.version

                Log.i("Legacy database version = $v")

                when (v) {
                    1 -> migrationFromLegacy1(context, db)
                    2, 3, 4 -> migrationFromLegacy234(context, db, v)
                }
            }

        context.deleteDatabase("clash-config")

        Log.i("Legacy database migrated")
    } catch (e: Exception) {
        Log.w("Migration legacy database failed (keeping legacy DB): $e", e)
    }
}

private suspend fun migrationFromLegacy234(
    context: Context,
    legacy: SQLiteDatabase,
    version: Int,
) {
    legacy.query(
        "profiles",
        arrayOf("id", "name", "type", "uri", if (version == 2) "update_interval" else "interval"),
        null,
        null,
        null,
        null,
        "id"
    ).use { cursor ->
        val id = cursor.getColumnIndex("id")
        val name = cursor.getColumnIndex("name")
        val type = cursor.getColumnIndex("type")
        val uri = cursor.getColumnIndex("uri")
        val interval = cursor.getColumnIndex(if (version == 2) "update_interval" else "interval")

        if (!cursor.moveToFirst())
            return

        do {
            val newType = when (cursor.getInt(type)) {
                1 -> { // TYPE_FILE
                    Profile.Type.File
                }
                2 -> { // TYPE_URL
                    Profile.Type.Url
                }
                3 -> { // TYPE_EXTERNAL
                    Profile.Type.External
                }
                else -> { // unknown
                    continue
                }
            }

            val idValue = cursor.getInt(id)
            val intervalValue = cursor.getLong(interval)

            val pending = Pending(
                uuid = generateProfileUUID(),
                name = cursor.getString(name).orEmpty().ifBlank { "Profile $idValue" },
                type = newType,
                source = if (newType != Profile.Type.File) cursor.getString(uri).orEmpty() else "",
                interval = if (version == 2) intervalValue * 1000 else intervalValue,
            )

            val base = context.pendingDir.resolve(pending.uuid.toString())

            base.apply {
                mkdirs()

                resolve("config.yaml").createNewFile()
                resolve("providers").mkdir()
            }

            if (newType == Profile.Type.File) {
                val legacyFile = context.filesDir.resolve("profiles/$idValue.yaml")

                if (legacyFile.isFile) {
                    legacyFile.copyTo(base.resolve("config.yaml"), overwrite = true)
                }
            }

            PendingDao().insert(pending)

            context.sendProfileChanged(pending.uuid)

            Log.i("${pending.name} migrated")
        } while (cursor.moveToNext())
    }

    context.filesDir.resolve("profiles").deleteRecursively()
    context.filesDir.resolve("clash").listFiles()?.forEach {
        if (it.name.isDigitsOnly()) {
            it.deleteRecursively()
        }
    }
}

private suspend fun migrationFromLegacy1(context: Context, legacy: SQLiteDatabase) {
    legacy.query(
        "profiles",
        arrayOf("name", "token", "id", "file"),
        null,
        null,
        null,
        null,
        "id",
    ).use { cursor ->
        val name = cursor.getColumnIndex("name")
        val token = cursor.getColumnIndex("token")
        val file = cursor.getColumnIndex("file")

        if (!cursor.moveToFirst())
            return

        do {
            val legacyToken = cursor.getString(token) ?: continue

            val newType = when {
                legacyToken.startsWith("file|") -> Profile.Type.File
                legacyToken.startsWith("url|") -> Profile.Type.Url
                else -> continue
            }

            val source = if (newType == Profile.Type.Url) {
                legacyToken.removePrefix("url|")
            } else {
                ""
            }

            val pending = Pending(
                uuid = generateProfileUUID(),
                name = cursor.getString(name).orEmpty().ifBlank { "Profile" },
                type = newType,
                source = source,
                interval = 0,
            )

            val base = context.pendingDir.resolve(pending.uuid.toString())

            base.apply {
                mkdirs()

                resolve("config.yaml").createNewFile()
                resolve("providers").mkdir()
            }

            val legacyFilePath = cursor.getString(file)
            val legacyFile = legacyFilePath?.let(::File)

            if (newType == Profile.Type.File && legacyFile != null) {
                if (legacyFile.isFile) {
                    legacyFile.copyTo(base.resolve("config.yaml"), overwrite = true)
                }
            }

            legacyFile?.delete()

            PendingDao().insert(pending)

            context.sendProfileChanged(pending.uuid)

            Log.i("${pending.name} migrated")
        } while (cursor.moveToNext())
    }
}
