package com.movifi.core.database.tv

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        PairedServerEntity::class,
        CacheSessionEntity::class,
        CacheChunkEntity::class,
        ResumeStateEntity::class
    ],
    version = 2,
    exportSchema = true
)
abstract class TvDatabase : RoomDatabase() {
    abstract fun pairingDao(): TvPairingDao
    abstract fun cacheDao(): TvCacheDao
    abstract fun resumeDao(): TvResumeDao

    companion object {
        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE `cache_sessions` ADD COLUMN `cache_mode` TEXT NOT NULL DEFAULT 'PERSISTENT'"
                )
                db.execSQL(
                    "ALTER TABLE `cache_sessions` ADD COLUMN `location_id` TEXT NOT NULL DEFAULT 'internal'"
                )
            }
        }

        fun create(context: Context): TvDatabase {
            return Room.databaseBuilder(
                context.applicationContext,
                TvDatabase::class.java,
                "movifi_tv.db"
            )
                .addMigrations(MIGRATION_1_2)
                .build()
        }
    }
}
