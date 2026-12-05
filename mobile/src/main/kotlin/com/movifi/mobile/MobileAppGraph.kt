package com.movifi.mobile

import android.content.Context
import com.movifi.core.database.MobileStreamingPreferencesStore
import com.movifi.core.database.mobile.MobileDatabase
import com.movifi.core.diagnostics.AndroidDeviceHealthMonitor
import com.movifi.core.diagnostics.MobileHotspotHelper
import com.movifi.core.server.SafMediaSourceFactory
import com.movifi.core.server.ServerHealthProvider
import com.movifi.mobile.library.SafMediaIndexer
import com.movifi.mobile.server.MobileServerController
import com.movifi.mobile.server.RoomMediaCatalogProvider
import com.movifi.mobile.server.RoomPairingDeviceRegistrar
import com.movifi.mobile.server.RoomServerDiagnosticsSink
import com.movifi.mobile.server.RoomSessionTokenValidator

class MobileAppGraph private constructor(context: Context) {
    private val appContext = context.applicationContext

    val database: MobileDatabase = MobileDatabase.create(appContext)
    val streamingPreferencesStore: MobileStreamingPreferencesStore = MobileStreamingPreferencesStore(appContext)
    val healthMonitor: AndroidDeviceHealthMonitor = AndroidDeviceHealthMonitor(appContext)
    val hotspotHelper: MobileHotspotHelper = MobileHotspotHelper(appContext)
    val mediaIndexer: SafMediaIndexer = SafMediaIndexer(
        contentResolver = appContext.contentResolver,
        libraryDao = database.libraryDao(),
        diagnosticsDao = database.diagnosticsDao()
    )
    val sourceFactory: SafMediaSourceFactory = SafMediaSourceFactory(appContext.contentResolver)
    val catalogProvider: RoomMediaCatalogProvider = RoomMediaCatalogProvider(database.libraryDao())
    val tokenValidator: RoomSessionTokenValidator = RoomSessionTokenValidator(database.pairingDao())
    val pairingRegistrar: RoomPairingDeviceRegistrar = RoomPairingDeviceRegistrar(database.pairingDao())
    val diagnosticsSink: RoomServerDiagnosticsSink = RoomServerDiagnosticsSink(database.diagnosticsDao())

    val serverController: MobileServerController = MobileServerController(
        context = appContext,
        catalogProvider = catalogProvider,
        tokenValidator = tokenValidator,
        diagnosticsSink = diagnosticsSink,
        sourceFactory = sourceFactory,
        pairingRegistrar = pairingRegistrar,
        streamingPreferencesStore = streamingPreferencesStore,
        healthProvider = ServerHealthProvider {
            healthMonitor.captureHealthSnapshot()
        }
    )

    companion object {
        @Volatile
        private var instance: MobileAppGraph? = null

        fun get(context: Context): MobileAppGraph {
            return instance ?: synchronized(this) {
                instance ?: MobileAppGraph(context).also { instance = it }
            }
        }
    }
}
