package com.movifi.core.database.mobile

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        MediaItemEntity::class,
        MediaTrackEntity::class,
        ExternalSubtitleEntity::class,
        PlaybackHistoryEntity::class,
        PairedDeviceEntity::class,
        DiagnosticEventEntity::class
    ],
    version = 1,
    exportSchema = true
)
abstract class MobileDatabase : RoomDatabase() {
    abstract fun libraryDao(): MobileLibraryDao
    abstract fun pairingDao(): MobilePairingDao
    abstract fun diagnosticsDao(): MobileDiagnosticsDao

    companion object {
        fun create(context: Context): MobileDatabase {
            return Room.databaseBuilder(
                context.applicationContext,
                MobileDatabase::class.java,
                "movifi_mobile.db"
            ).build()
        }
    }
}
