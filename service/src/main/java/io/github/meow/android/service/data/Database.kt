package io.github.meow.android.service.data

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import io.github.meow.android.common.Global
import io.github.meow.android.service.data.migrations.LEGACY_MIGRATION
import io.github.meow.android.service.data.migrations.MIGRATIONS
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import androidx.room.Database as DB

@DB(
    version = 1,
    entities = [Imported::class, Pending::class, Selection::class],
    exportSchema = false,
)
abstract class Database : RoomDatabase() {
    abstract fun openImportedDao(): ImportedDao
    abstract fun openPendingDao(): PendingDao
    abstract fun openSelectionProxyDao(): SelectionDao

    companion object {
        @Volatile
        private var instance: Database? = null

        val database: Database
            get() {
                return instance ?: synchronized(this) {
                    instance ?: open(Global.application).also {
                        instance = it
                    }
                }
            }

        private fun open(context: Context): Database {
            return Room.databaseBuilder(
                context.applicationContext,
                Database::class.java,
                "profiles"
            ).addMigrations(*MIGRATIONS).build()
        }

        init {
            Global.launch(Dispatchers.IO) {
                LEGACY_MIGRATION(Global.application)
            }
        }
    }
}