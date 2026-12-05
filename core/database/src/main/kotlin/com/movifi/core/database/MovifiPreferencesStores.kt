package com.movifi.core.database

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.movifi.core.model.MobileStreamingPreferences
import com.movifi.core.model.TvBufferPreferences
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json

internal object PreferencesDataStoreRegistry {
    private val instances = ConcurrentHashMap<String, DataStore<Preferences>>()

    fun getOrCreate(
        file: File,
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    ): DataStore<Preferences> {
        file.parentFile?.mkdirs()
        val key = file.canonicalPath
        return instances.computeIfAbsent(key) {
            PreferenceDataStoreFactory.create(
                scope = scope,
                produceFile = { file }
            )
        }
    }
}

sealed class JsonPreferencesStore<T>(
    private val dataStore: DataStore<Preferences>,
    private val prefKey: Preferences.Key<String>,
    private val serializer: KSerializer<T>,
    private val defaultValue: T
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    val preferencesFlow: Flow<T> = dataStore.data
        .catch { ex ->
            if (ex is IOException) emit(emptyPreferences()) else throw ex
        }
        .map { prefs ->
            val raw = prefs[prefKey] ?: return@map defaultValue
            runCatching { json.decodeFromString(serializer, raw) }.getOrDefault(defaultValue)
        }

    suspend fun current(): T = preferencesFlow.first()

    suspend fun update(transform: (T) -> T): T {
        var updatedValue = defaultValue
        dataStore.edit { prefs ->
            val currentVal = prefs[prefKey]?.let { raw ->
                runCatching { json.decodeFromString(serializer, raw) }.getOrNull()
            } ?: defaultValue
            updatedValue = transform(currentVal)
            prefs[prefKey] = json.encodeToString(serializer, updatedValue)
        }
        return updatedValue
    }

    suspend fun replace(value: T): T {
        dataStore.edit { prefs ->
            prefs[prefKey] = json.encodeToString(serializer, value)
        }
        return value
    }

    suspend fun resetToDefault(): T = replace(defaultValue)
}

class TvBufferPreferencesStore(
    dataStore: DataStore<Preferences>
) : JsonPreferencesStore<TvBufferPreferences>(
    dataStore = dataStore,
    prefKey = KEY_TV_BUFFER_PREFS,
    serializer = TvBufferPreferences.serializer(),
    defaultValue = TvBufferPreferences()
) {
    constructor(context: Context) : this(
        PreferencesDataStoreRegistry.getOrCreate(
            File(context.applicationContext.filesDir, "datastore/movifi_tv_buffer.preferences_pb")
        )
    )

    companion object {
        private val KEY_TV_BUFFER_PREFS = stringPreferencesKey("tv_buffer_preferences_v1")
    }
}

class MobileStreamingPreferencesStore(
    dataStore: DataStore<Preferences>
) : JsonPreferencesStore<MobileStreamingPreferences>(
    dataStore = dataStore,
    prefKey = KEY_MOBILE_STREAMING_PREFS,
    serializer = MobileStreamingPreferences.serializer(),
    defaultValue = MobileStreamingPreferences()
) {
    constructor(context: Context) : this(
        PreferencesDataStoreRegistry.getOrCreate(
            File(context.applicationContext.filesDir, "datastore/movifi_mobile_streaming.preferences_pb")
        )
    )

    companion object {
        private val KEY_MOBILE_STREAMING_PREFS = stringPreferencesKey("mobile_streaming_preferences_v1")
    }
}
