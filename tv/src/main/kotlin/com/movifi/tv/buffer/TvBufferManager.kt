package com.movifi.tv.buffer

import android.content.Context
import com.movifi.core.buffer.BufferCoordinator
import com.movifi.core.buffer.ChunkFetcher
import com.movifi.core.client.KtorHttpChunkFetcher
import com.movifi.core.client.ServerEndpointConfig
import com.movifi.core.database.TvBufferPreferencesStore
import com.movifi.core.database.tv.TvDatabase
import com.movifi.core.diagnostics.AndroidCacheLocationManager
import com.movifi.core.diagnostics.AndroidMemoryMonitor
import com.movifi.core.diagnostics.AndroidStorageMonitor
import com.movifi.core.model.BufferSnapshot
import com.movifi.core.model.BufferStrategy
import com.movifi.core.model.CacheLocationInfo
import com.movifi.core.model.DiskCacheAllocation
import com.movifi.core.model.EffectiveBufferProfile
import com.movifi.core.model.ThermalLevel
import com.movifi.core.model.TvBufferPreferences
import java.io.Closeable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Coordinates persistent TV buffer preferences, cache root selection, Room chunk indexing,
 * and [BufferCoordinator] lifecycle across app restarts.
 */
class TvBufferManager(
    context: Context,
    database: TvDatabase,
    val preferencesStore: TvBufferPreferencesStore = TvBufferPreferencesStore(context),
    val locationManager: AndroidCacheLocationManager = AndroidCacheLocationManager(context),
    val storageMonitor: AndroidStorageMonitor = AndroidStorageMonitor(),
    val memoryMonitor: AndroidMemoryMonitor = AndroidMemoryMonitor(context),
    customChunkFetcher: ChunkFetcher? = null
) : Closeable {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val indexStore = RoomCacheIndexStore(database.cacheDao())

    private val _endpointConfig = MutableStateFlow(ServerEndpointConfig(host = "127.0.0.1", port = 8765))
    val endpointConfig: StateFlow<ServerEndpointConfig> = _endpointConfig.asStateFlow()

    private val ownedFetcher: KtorHttpChunkFetcher? = if (customChunkFetcher == null) {
        KtorHttpChunkFetcher(endpointProvider = { _endpointConfig.value })
    } else {
        null
    }

    val chunkFetcher: ChunkFetcher = customChunkFetcher ?: ownedFetcher!!

    val coordinator: BufferCoordinator = BufferCoordinator(
        rootDirectory = locationManager.resolveDirectory(DiskCacheAllocation.DEFAULT_CACHE_LOCATION_ID),
        chunkFetcher = chunkFetcher,
        indexStore = indexStore,
        storageMonitor = storageMonitor,
        memoryMonitor = memoryMonitor,
        initialPreferences = TvBufferPreferences()
    )

    private val _preferences = MutableStateFlow(TvBufferPreferences())
    val preferences: StateFlow<TvBufferPreferences> = _preferences.asStateFlow()

    val bufferSnapshot: StateFlow<BufferSnapshot> = coordinator.snapshotFlow

    private val initialized = CompletableDeferred<Unit>()

    init {
        scope.launch {
            runCatching { initializeFromStore() }
            initialized.complete(Unit)
        }
    }

    suspend fun initializeFromStore() {
        val persisted = preferencesStore.current()
        _preferences.value = persisted
        val resolvedDir = locationManager.resolveDirectory(persisted.diskCache.cacheLocationId)
        if (persisted.diskCache.cacheLocationId != DiskCacheAllocation.DEFAULT_CACHE_LOCATION_ID) {
            coordinator.switchCacheRootDirectory(resolvedDir, persisted.diskCache.cacheLocationId)
        }
        coordinator.updatePreferences(persisted)
    }

    fun availableCacheLocations(): List<CacheLocationInfo> = locationManager.listAvailableLocations()

    suspend fun applyStrategy(strategy: BufferStrategy): EffectiveBufferProfile {
        return updatePreferences { current ->
            current.applyingPreset(strategy)
        }
    }

    suspend fun updatePreferences(transform: (TvBufferPreferences) -> TvBufferPreferences): EffectiveBufferProfile {
        initialized.await()
        val updated = preferencesStore.update(transform)
        _preferences.value = updated
        return coordinator.updatePreferences(updated)
    }

    suspend fun setCacheLocation(locationId: String): EffectiveBufferProfile {
        initialized.await()
        val resolvedDir = locationManager.resolveDirectory(locationId)
        val updated = preferencesStore.update { current ->
            current.copy(diskCache = current.diskCache.copy(cacheLocationId = locationId))
        }
        _preferences.value = updated
        coordinator.switchCacheRootDirectory(resolvedDir, locationId)
        return coordinator.updatePreferences(updated)
    }

    suspend fun clearCache(): Long {
        initialized.await()
        return coordinator.clearAllCache()
    }

    suspend fun updateThermalLevel(level: ThermalLevel) {
        coordinator.updateThermalLevel(level)
    }

    fun updateServerEndpoint(host: String, port: Int, sessionToken: String?) {
        _endpointConfig.value = ServerEndpointConfig(host = host, port = port, sessionToken = sessionToken)
    }

    suspend fun openMediaSession(
        serverId: String,
        host: String,
        port: Int,
        sessionToken: String?,
        mediaId: String,
        etag: String,
        totalFileBytes: Long,
        bitrateBps: Long = 0L
    ): BufferSnapshot {
        initialized.await()
        updateServerEndpoint(host, port, sessionToken)
        return coordinator.openSession(
            mediaId = mediaId,
            serverId = serverId,
            etag = etag,
            totalFileBytes = totalFileBytes,
            bitrateBps = bitrateBps
        )
    }

    override fun close() {
        scope.cancel()
        coordinator.close()
        ownedFetcher?.close()
    }
}
