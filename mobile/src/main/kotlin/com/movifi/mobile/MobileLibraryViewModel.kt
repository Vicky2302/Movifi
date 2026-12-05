package com.movifi.mobile

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.movifi.core.database.toDomain
import com.movifi.core.model.MediaItem
import com.movifi.core.protocol.MovifiProtocolConstants
import com.movifi.core.server.ServerState
import com.movifi.mobile.library.LibraryScanState
import com.movifi.mobile.server.StreamingForegroundService
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class MobileLibraryViewModel(application: Application) : AndroidViewModel(application) {
    private val graph = MobileAppGraph.get(application)

    val mediaItems: StateFlow<List<MediaItem>> = graph.database.libraryDao()
        .observeAllMediaWithDetails()
        .map { rows -> rows.map { it.toDomain() } }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue = emptyList()
        )

    val scanState: StateFlow<LibraryScanState> = graph.mediaIndexer.scanState
    val persistedFolders: StateFlow<List<Uri>> = graph.mediaIndexer.persistedFolders
    val serverState: StateFlow<ServerState> = graph.serverController.serverState
    val activeStreamCount: StateFlow<Int> = graph.serverController.activeStreamCount

    init {
        viewModelScope.launch {
            graph.mediaIndexer.refreshPersistedFolders()
        }
    }

    fun onFolderPicked(treeUri: Uri) {
        viewModelScope.launch {
            graph.mediaIndexer.indexSelectedFolder(treeUri)
        }
    }

    fun rescanLibrary() {
        viewModelScope.launch {
            graph.mediaIndexer.rescanAllFolders()
        }
    }

    fun startServer(port: Int = MovifiProtocolConstants.DEFAULT_HTTP_PORT) {
        val validPort = port.takeIf { it in 1024..65535 } ?: MovifiProtocolConstants.DEFAULT_HTTP_PORT
        val context = getApplication<Application>()
        ContextCompat.startForegroundService(
            context,
            StreamingForegroundService.startIntent(context, validPort)
        )
    }

    fun stopServer() {
        val context = getApplication<Application>()
        context.stopService(Intent(context, StreamingForegroundService::class.java))
    }
}
