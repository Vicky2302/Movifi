package com.movifi.core.diagnostics

import android.content.Context
import android.content.Intent
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import com.movifi.core.protocol.MovifiProtocolConstants
import java.io.Closeable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class NsdDiscoveredEndpoint(
    val serverId: String,
    val serverName: String,
    val hostIp: String,
    val port: Int
)

/**
 * Registers `_movifi._tcp.` via Android [NsdManager] on Mobile and resolves servers on TV.
 * Works cleanly alongside [UdpDiscoveryResponder]/[UdpDiscoveryScanner] for OEM hotspots
 * where mDNS multicast may be filtered.
 */
class AndroidNsdHelper(
    context: Context
) : Closeable {
    private val appContext = context.applicationContext
    private val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val wifiManager = appContext.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    private val _discovered = MutableStateFlow<Map<String, NsdDiscoveredEndpoint>>(emptyMap())
    val discovered: StateFlow<Map<String, NsdDiscoveredEndpoint>> = _discovered.asStateFlow()

    fun registerMobileServer(
        serverId: String,
        serverName: String,
        httpPort: Int
    ) {
        unregisterMobileServer()
        val mgr = nsdManager ?: return
        val info = NsdServiceInfo().apply {
            serviceName = "Movifi-${serverName.take(24)}-${serverId.take(6)}"
            serviceType = MovifiProtocolConstants.NSD_SERVICE_TYPE
            port = httpPort
            runCatching {
                setAttribute("ver", MovifiProtocolConstants.PROTOCOL_VERSION.toString())
                setAttribute("serverId", serverId)
                setAttribute("name", serverName.take(40))
            }
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) = Unit
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
        }
        registrationListener = listener
        runCatching { mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }
    }

    fun unregisterMobileServer() {
        val listener = registrationListener ?: return
        registrationListener = null
        runCatching { nsdManager?.unregisterService(listener) }
    }

    @Suppress("DEPRECATION")
    fun startTvDiscovery() {
        stopTvDiscovery()
        val mgr = nsdManager ?: return
        multicastLock = runCatching {
            wifiManager?.createMulticastLock("movifi-nsd-lock")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }.getOrNull()

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) = Unit
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!serviceInfo.serviceType.contains("movifi", ignoreCase = true)) return
                runCatching {
                    mgr.resolveService(
                        serviceInfo,
                        object : NsdManager.ResolveListener {
                            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) = Unit
                            override fun onServiceResolved(resolved: NsdServiceInfo) {
                                val host = resolved.host?.hostAddress ?: return
                                val port = resolved.port.takeIf { it > 0 } ?: return
                                val attrs = resolved.attributes
                                val serverId = attrs["serverId"]?.toString(Charsets.UTF_8)
                                    ?: resolved.serviceName
                                val name = attrs["name"]?.toString(Charsets.UTF_8)
                                    ?: resolved.serviceName
                                val ep = NsdDiscoveredEndpoint(
                                    serverId = serverId,
                                    serverName = name,
                                    hostIp = host,
                                    port = port
                                )
                                _discovered.value = _discovered.value + (serverId to ep)
                            }
                        }
                    )
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                _discovered.value = _discovered.value.filterValues { !serviceInfo.serviceName.contains(it.serverId) }
            }

            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }
        discoveryListener = listener
        runCatching { mgr.discoverServices(MovifiProtocolConstants.NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener) }
    }

    fun stopTvDiscovery() {
        val listener = discoveryListener
        discoveryListener = null
        if (listener != null) {
            runCatching { nsdManager?.stopServiceDiscovery(listener) }
        }
        runCatching {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        }
        multicastLock = null
    }

    override fun close() {
        unregisterMobileServer()
        stopTvDiscovery()
    }
}

data class HotspotStatusInfo(
    val activeInterfaceName: String? = null,
    val activeIpAddress: String? = null,
    val isHotspotLikelyActive: Boolean = false,
    val localOnlySsid: String? = null,
    val localOnlyPassphrase: String? = null,
    val localOnlyError: String? = null
)

/**
 * Guided System Hotspot + optional Android [WifiManager.startLocalOnlyHotspot] helper.
 * Honestly handles Android 8+ restrictions against silent tethered hotspot toggling.
 */
class MobileHotspotHelper(
    context: Context
) {
    private val appContext = context.applicationContext
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private var localOnlyReservation: WifiManager.LocalOnlyHotspotReservation? = null

    private val _status = MutableStateFlow(detectNetworkStatus())
    val status: StateFlow<HotspotStatusInfo> = _status.asStateFlow()

    fun refreshStatus(): HotspotStatusInfo {
        val current = _status.value
        val iface = AndroidDeviceHealthMonitor.detectBestLocalInterface()
        val isHotspotIface = iface?.first?.let { name ->
            name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("wlan1") ||
                iface.second.startsWith("192.168.43.") || iface.second.startsWith("192.168.49.")
        } ?: false
        val updated = current.copy(
            activeInterfaceName = iface?.first,
            activeIpAddress = iface?.second,
            isHotspotLikelyActive = isHotspotIface
        )
        _status.value = updated
        return updated
    }

    private fun detectNetworkStatus(): HotspotStatusInfo {
        val iface = AndroidDeviceHealthMonitor.detectBestLocalInterface()
        return HotspotStatusInfo(
            activeInterfaceName = iface?.first,
            activeIpAddress = iface?.second
        )
    }

    fun buildHotspotSettingsIntent(): Intent {
        val action = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Settings.ACTION_WIRELESS_SETTINGS
        } else {
            Settings.ACTION_WIFI_SETTINGS
        }
        return Intent(action).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    @Suppress("MissingPermission")
    fun startLocalOnlyHotspot() {
        val wm = wifiManager ?: run {
            _status.value = _status.value.copy(localOnlyError = "WifiManager unavailable")
            return
        }
        runCatching {
            wm.startLocalOnlyHotspot(
                object : WifiManager.LocalOnlyHotspotCallback() {
                    override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation) {
                        localOnlyReservation = reservation
                        @Suppress("DEPRECATION")
                        val creds: Pair<String?, String?> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            val config = reservation.softApConfiguration
                            (config?.ssid ?: reservation.wifiConfiguration?.SSID) to
                                (config?.passphrase ?: reservation.wifiConfiguration?.preSharedKey)
                        } else {
                            reservation.wifiConfiguration?.SSID to reservation.wifiConfiguration?.preSharedKey
                        }
                        val (ssid, pass) = creds
                        val iface = AndroidDeviceHealthMonitor.detectBestLocalInterface()
                        _status.value = HotspotStatusInfo(
                            activeInterfaceName = iface?.first,
                            activeIpAddress = iface?.second,
                            isHotspotLikelyActive = true,
                            localOnlySsid = ssid,
                            localOnlyPassphrase = pass,
                            localOnlyError = null
                        )
                    }

                    override fun onStopped() {
                        localOnlyReservation = null
                        refreshStatus()
                    }

                    override fun onFailed(reason: Int) {
                        _status.value = _status.value.copy(
                            localOnlyError = "Local-only hotspot failed (code=$reason). Use System Hotspot Settings instead."
                        )
                    }
                },
                null
            )
        }.onFailure { err ->
            _status.value = _status.value.copy(
                localOnlyError = err.message ?: "Location/Nearby Wi-Fi permission required for Local-Only Hotspot"
            )
        }
    }

    fun stopLocalOnlyHotspot() {
        runCatching { localOnlyReservation?.close() }
        localOnlyReservation = null
        _status.value = _status.value.copy(localOnlySsid = null, localOnlyPassphrase = null)
        refreshStatus()
    }
}
