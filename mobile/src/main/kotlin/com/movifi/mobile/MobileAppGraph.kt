package com.movifi.mobile

import android.content.Context
import com.movifi.core.database.mobile.MobileDatabase
import com.movifi.core.server.SafMediaSourceFactory
import com.movifi.mobile.library.SafMediaIndexer
import com.movifi.mobile.server.MobileServerController
import com.movifi.mobile.server.RoomMediaCatalogProvider
import com.movifi.mobile.server.RoomServerDiagnosticsSink
import com.movifi.mobile.server.RoomSessionTokenValidator

class MobileAppGraph private constructor(context: Context) {
    private val appContext = context.applicationContext

    val database: MobileDatabase = MobileDatabase.create(appContext)
    val mediaIndexer: SafMediaIndexer = SafMediaIndexer(
        contentResolver = appContext.contentResolver,
        libraryDao = database.libraryDao(),
        diagnosticsDao = database.diagnosticsDao()
    )
    val sourceFactory: SafMediaSourceFactory = SafMediaSourceFactory(appContext.contentResolver)
    val catalogProvider: RoomMediaCatalogProvider = RoomMediaCatalogProvider(database.libraryDao())
    val tokenValidator: RoomSessionTokenValidator = RoomSessionTokenValidator(database.pairingDao())
    val diagnosticsSink: RoomServerDiagnosticsSink = RoomServerDiagnosticsSink(database.diagnosticsDao())

    val serverController: MobileServerController = MobileServerController(
        context = appContext,
        catalogProvider = catalogProvider,
        tokenValidator = tokenValidator,
        diagnosticsSink = diagnosticsSink,
        sourceFactory = sourceFactory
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
