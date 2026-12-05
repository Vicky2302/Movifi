package com.movifi.core.diagnostics

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import com.movifi.core.model.DeviceHealthSnapshot
import com.movifi.core.model.ThermalLevel
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Queries real device battery, Android 10+ (API 29) PowerManager thermal status,
 * and active local Wi-Fi / Hotspot IPv4 interface addresses.
 */
class AndroidDeviceHealthMonitor(
    context: Context
) {
    private val appContext = context.applicationContext

    fun captureHealthSnapshot(throughputBps: Long = 0L): DeviceHealthSnapshot {
        val batteryIntent = runCatching {
            appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()

        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val batteryPercent = if (level >= 0 && scale > 0) ((level * 100f) / scale).toInt() else -1

        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL

        val tempTenths = batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        val tempC = tempTenths / 10f

        val thermalLevel = readThermalLevel()
        val ifaceInfo = detectBestLocalInterface()

        return DeviceHealthSnapshot(
            batteryPercent = batteryPercent,
            isCharging = isCharging,
            batteryTempCelsius = tempC,
            thermalLevel = thermalLevel,
            hotspotInterfaceName = ifaceInfo?.first,
            activeIpAddress = ifaceInfo?.second,
            throughputBps = throughputBps
        )
    }

    private fun readThermalLevel(): ThermalLevel {
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return ThermalLevel.UNKNOWN
        return when (runCatching { pm.currentThermalStatus }.getOrDefault(-1)) {
            PowerManager.THERMAL_STATUS_NONE -> ThermalLevel.NONE
            PowerManager.THERMAL_STATUS_LIGHT -> ThermalLevel.LIGHT
            PowerManager.THERMAL_STATUS_MODERATE -> ThermalLevel.MODERATE
            PowerManager.THERMAL_STATUS_SEVERE -> ThermalLevel.SEVERE
            PowerManager.THERMAL_STATUS_CRITICAL,
            PowerManager.THERMAL_STATUS_EMERGENCY,
            PowerManager.THERMAL_STATUS_SHUTDOWN -> ThermalLevel.CRITICAL
            else -> ThermalLevel.UNKNOWN
        }
    }

    companion object {
        fun detectBestLocalInterface(): Pair<String, String>? {
            val interfaces = runCatching {
                NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            }.getOrDefault(emptyList())

            val candidates = ArrayList<Pair<String, String>>()
            for (iface in interfaces) {
                val up = runCatching { iface.isUp && !iface.isLoopback }.getOrDefault(false)
                if (!up) continue
                for (addr in iface.inetAddresses.toList()) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        val ip = addr.hostAddress ?: continue
                        candidates += iface.name to ip
                    }
                }
            }
            if (candidates.isEmpty()) return null
            // Prefer common Android hotspot AP interfaces first, then Wi-Fi, then Ethernet
            return candidates.sortedWith(
                compareBy<Pair<String, String>>(
                    { (name, _) ->
                        when {
                            name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("wlan1") -> 0
                            name.startsWith("wlan") -> 1
                            name.startsWith("eth") -> 2
                            else -> 3
                        }
                    },
                    { it.first }
                )
            ).first()
        }
    }
}
