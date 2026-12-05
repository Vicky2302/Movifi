package com.movifi.mobile.server

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.movifi.core.protocol.MovifiProtocolConstants
import com.movifi.core.server.MovifiHttpServer
import com.movifi.core.server.SafMediaSourceFactory
import com.movifi.core.server.ServerConfig
import com.movifi.core.server.ServerState
import com.movifi.mobile.MainActivity
import com.movifi.mobile.MobileAppGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Coordinates the lifecycle of [MovifiHttpServer] and exposes reactive state to both
 * [StreamingForegroundService] and the Mobile UI.
 */
class MobileServerController(
    private val context: Context,
    private val catalogProvider: RoomMediaCatalogProvider,
    private val tokenValidator: RoomSessionTokenValidator,
    private val diagnosticsSink: RoomServerDiagnosticsSink,
    private val sourceFactory: SafMediaSourceFactory
) {
    private val mutex = Mutex()
    private val _serverState = MutableStateFlow<ServerState>(ServerState.Stopped)
    private val _activeStreamCount = MutableStateFlow(0)

    val serverState: StateFlow<ServerState> = _serverState.asStateFlow()
    val activeStreamCount: StateFlow<Int> = _activeStreamCount.asStateFlow()

    @Volatile
    private var activeServer: MovifiHttpServer? = null

    private var observerScope: CoroutineScope? = null

    suspend fun startServer(port: Int = MovifiProtocolConstants.DEFAULT_HTTP_PORT): ServerState.Running =
        mutex.withLock {
            val current = _serverState.value
            if (current is ServerState.Running && current.port == port) {
                return current
            }
            stopInternal()

            val serverId = MovifiMobileIdentity.getOrCreateServerId(context)
            val serverName = "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifBlank { "Movifi Mobile" }
            val server = MovifiHttpServer(
                config = ServerConfig(
                    host = "0.0.0.0",
                    port = port,
                    serverId = serverId,
                    serverName = serverName
                ),
                catalogProvider = catalogProvider,
                mediaSourceFactory = sourceFactory,
                tokenValidator = tokenValidator,
                diagnosticsSink = diagnosticsSink
            )

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            observerScope = scope
            scope.launch {
                server.state.collect { _serverState.value = it }
            }
            scope.launch {
                server.activeStreamCount.collect { _activeStreamCount.value = it }
            }

            activeServer = server
            return try {
                val running = server.start()
                _serverState.value = running
                running
            } catch (t: Throwable) {
                stopInternal()
                _serverState.value = ServerState.Failed(t.message ?: "Failed to start server", t)
                throw t
            }
        }

    suspend fun stopServer(gracePeriodMillis: Long = 500L, timeoutMillis: Long = 2_000L) = mutex.withLock {
        stopInternal(gracePeriodMillis, timeoutMillis)
    }

    private suspend fun stopInternal(
        gracePeriodMillis: Long = 500L,
        timeoutMillis: Long = 2_000L
    ) {
        val server = activeServer
        activeServer = null
        if (server != null) {
            runCatching { server.stop(gracePeriodMillis, timeoutMillis) }
        }
        observerScope?.cancel()
        observerScope = null
        _activeStreamCount.value = 0
        _serverState.value = ServerState.Stopped
    }
}

object MovifiMobileIdentity {
    private const val PREFS_NAME = "movifi_mobile_identity"
    private const val KEY_SERVER_ID = "server_id"

    fun getOrCreateServerId(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_SERVER_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val generated = java.util.UUID.randomUUID().toString()
        prefs.edit { putString(KEY_SERVER_ID, generated) }
        return generated
    }
}

/**
 * Foreground service hosting Movifi's embedded HTTP Range streaming server so streaming
 * continues reliably when the screen locks or the app is backgrounded.
 */
class StreamingForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopServerAndSelf()
                return START_NOT_STICKY
            }

            else -> {
                val port = intent?.getIntExtra(EXTRA_PORT, MovifiProtocolConstants.DEFAULT_HTTP_PORT)
                    ?: MovifiProtocolConstants.DEFAULT_HTTP_PORT
                val promoted = promoteToForeground(buildNotification("Starting HTTP streaming server on port $port..."))
                if (!promoted) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                acquireLocks()

                val controller = MobileAppGraph.get(applicationContext).serverController
                serviceScope.launch {
                    runCatching { controller.startServer(port) }
                        .onSuccess { running ->
                            updateNotification("Streaming server running on port ${running.port}")
                        }
                        .onFailure { error ->
                            updateNotification("Server error: ${error.message ?: "unknown"}")
                            releaseLocks()
                            ServiceCompat.stopForeground(
                                this@StreamingForegroundService,
                                ServiceCompat.STOP_FOREGROUND_REMOVE
                            )
                            stopSelf()
                        }
                }
                return START_REDELIVER_INTENT
            }
        }
    }

    override fun onDestroy() {
        val controller = MobileAppGraph.get(applicationContext).serverController
        runBlocking(Dispatchers.IO) {
            withTimeoutOrNull(1_500L) {
                runCatching { controller.stopServer(gracePeriodMillis = 150L, timeoutMillis = 500L) }
            }
        }
        serviceScope.cancel()
        releaseLocks()
        super.onDestroy()
    }

    private fun stopServerAndSelf() {
        serviceScope.launch {
            runCatching {
                MobileAppGraph.get(applicationContext).serverController.stopServer()
            }
            releaseLocks()
            ServiceCompat.stopForeground(this@StreamingForegroundService, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun promoteToForeground(notification: Notification): Boolean {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        }.getOrDefault(false)
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Movifi Streaming Server",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps local HTTP media streaming active while backgrounded"
            }
            manager.createNotificationChannel(channel)
        }
    }

    private fun updateNotification(contentText: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(NOTIFICATION_ID, buildNotification(contentText))
    }

    private fun buildNotification(contentText: String): Notification {
        val launchIntent = Intent(this, MainActivity::class.java)
        val openPendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = Intent(this, StreamingForegroundService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle("Movifi Media Server")
            .setContentText(contentText)
            .setOngoing(true)
            .setContentIntent(openPendingIntent)
            .addAction(0, "Stop", stopPendingIntent)
            .build()
    }

    private fun acquireLocks() {
        if (wakeLock == null) {
            val pm = getSystemService(PowerManager::class.java)
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Movifi:StreamingWakeLock")?.apply {
                setReferenceCounted(false)
                acquire(4 * 60 * 60 * 1000L) // 4h safety cap re-acquired on restart
            }
        }
        if (wifiLock == null) {
            val wm = applicationContext.getSystemService(WifiManager::class.java)
            val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm?.createWifiLock(lockMode, "Movifi:StreamingWifiLock")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseLocks() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
        wifiLock = null
    }

    companion object {
        const val CHANNEL_ID = "movifi_streaming_channel"
        const val NOTIFICATION_ID = 1001
        const val ACTION_START = "com.movifi.mobile.action.START_SERVER"
        const val ACTION_STOP = "com.movifi.mobile.action.STOP_SERVER"
        const val EXTRA_PORT = "extra_port"

        fun startIntent(context: Context, port: Int): Intent {
            return Intent(context, StreamingForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_PORT, port)
            }
        }

        fun stopIntent(context: Context): Intent {
            return Intent(context, StreamingForegroundService::class.java).apply {
                action = ACTION_STOP
            }
        }
    }
}
