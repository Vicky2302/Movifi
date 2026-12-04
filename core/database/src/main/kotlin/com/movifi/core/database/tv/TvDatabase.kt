package com.movifi.core.database.tv

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        PairedServerEntity::class,
        CacheSessionEntity::class,
        CacheChunkEntity::class,
        ResumeStateEntity::class
    ],
    version = 1,
    exportSchema = true
)
abstract class TvDatabase : RoomDatabase() {
    abstract fun pairingDao(): TvPairingDao
    abstract fun cacheDao(): TvCacheDao
    abstract fun resumeDao(): TvResumeDao

    companion object {
        fun create(context: Context): TvDatabase {
            return Room.databaseBuilder(
                context.applicationContext,
                TvDatabase::class.java,
                "movifi_tv.db"
            ).build()
        }
    }
}
