package com.movifi.tv

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import com.movifi.core.compatibility.AndroidDeviceCapabilityInspector
import com.movifi.core.database.TvBufferPreferencesStore
import com.movifi.core.database.tv.TvDatabase
import com.movifi.core.diagnostics.AndroidCacheLocationManager
import com.movifi.core.diagnostics.AndroidDeviceHealthMonitor
import com.movifi.core.diagnostics.AndroidMemoryMonitor
import com.movifi.core.diagnostics.AndroidStorageMonitor
import com.movifi.core.player.MovifiPlayerController
import com.movifi.tv.buffer.TvBufferManager
import com.movifi.tv.connectivity.TvSessionCoordinator

@OptIn(UnstableApi::class)
class TvAppGraph private constructor(context: Context) {
    private val appContext = context.applicationContext

    val database: TvDatabase = TvDatabase.create(appContext)
    val preferencesStore: TvBufferPreferencesStore = TvBufferPreferencesStore(appContext)
    val locationManager: AndroidCacheLocationManager = AndroidCacheLocationManager(appContext)
    val storageMonitor: AndroidStorageMonitor = AndroidStorageMonitor()
    val memoryMonitor: AndroidMemoryMonitor = AndroidMemoryMonitor(appContext)
    val healthMonitor: AndroidDeviceHealthMonitor = AndroidDeviceHealthMonitor(appContext)
    val capabilityInspector: AndroidDeviceCapabilityInspector = AndroidDeviceCapabilityInspector(appContext)

    val bufferManager: TvBufferManager = TvBufferManager(
        context = appContext,
        database = database,
        preferencesStore = preferencesStore,
        locationManager = locationManager,
        storageMonitor = storageMonitor,
        memoryMonitor = memoryMonitor
    )

    val playerController: MovifiPlayerController = MovifiPlayerController(
        context = appContext,
        bufferCoordinator = bufferManager.coordinator,
        resumeDao = database.resumeDao(),
        capabilityInspector = capabilityInspector
    )

    val sessionCoordinator: TvSessionCoordinator = TvSessionCoordinator(
        context = appContext,
        pairingDao = database.pairingDao(),
        bufferManager = bufferManager,
        playerController = playerController,
        capabilityInspector = capabilityInspector
    )

    companion object {
        @Volatile
        private var instance: TvAppGraph? = null

        fun get(context: Context): TvAppGraph {
            return instance ?: synchronized(this) {
                instance ?: TvAppGraph(context).also { instance = it }
            }
        }
    }
}
