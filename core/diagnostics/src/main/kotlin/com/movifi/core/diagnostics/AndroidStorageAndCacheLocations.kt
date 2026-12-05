package com.movifi.core.diagnostics

import android.app.ActivityManager
import android.content.Context
import android.os.Environment
import android.os.StatFs
import com.movifi.core.buffer.MemoryMonitor
import com.movifi.core.buffer.MemoryStats
import com.movifi.core.buffer.StorageMonitor
import com.movifi.core.buffer.StorageStats
import com.movifi.core.model.CacheLocationInfo
import com.movifi.core.model.DiskCacheAllocation
import java.io.File

/**
 * Android [StatFs]-backed storage monitor compatible with Android 10 (API 29) and newer.
 */
class AndroidStorageMonitor : StorageMonitor {
    override fun queryStorage(directoryPath: String): StorageStats {
        val dir = File(directoryPath)
        dir.mkdirs()
        val statPath = existingAnchor(dir)?.absolutePath ?: return StorageStats(0L, 0L, isWritable = false)
        return runCatching {
            val stat = StatFs(statPath)
            val statTotal = stat.totalBytes
            val total = if (statTotal > 0L) statTotal else dir.totalSpace.coerceAtLeast(0L)
            val avail = if (statTotal > 0L) stat.availableBytes.coerceAtLeast(0L) else dir.usableSpace.coerceAtLeast(0L)
            StorageStats(
                totalBytes = total,
                availableBytes = avail,
                isWritable = dir.exists() && dir.canWrite()
            )
        }.getOrDefault(StorageStats(0L, 0L, isWritable = false))
    }

    private fun existingAnchor(file: File): File? {
        var cur: File? = file
        while (cur != null && !cur.exists()) {
            cur = cur.parentFile
        }
        return cur
    }
}

/**
 * Android [ActivityManager.MemoryInfo] + JVM heap monitor used for safe RAM budget adaptation.
 */
class AndroidMemoryMonitor(
    context: Context
) : MemoryMonitor {
    private val appContext = context.applicationContext

    override fun queryMemory(): MemoryStats {
        val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val info = ActivityManager.MemoryInfo()
        val avail = if (am != null) {
            am.getMemoryInfo(info)
            info.availMem.coerceAtLeast(32L * 1024L * 1024L)
        } else {
            256L * 1024L * 1024L
        }
        val maxHeap = Runtime.getRuntime().maxMemory().coerceAtLeast(64L * 1024L * 1024L)
        return MemoryStats(
            availableSystemBytes = avail,
            maxJvmHeapBytes = maxHeap
        )
    }
}

/**
 * Discovers and manages app-specific cache roots across internal storage and mounted
 * external/adopted volumes without requiring broad runtime storage permissions on API 29+.
 */
class AndroidCacheLocationManager(
    context: Context,
    private val storageMonitor: StorageMonitor = AndroidStorageMonitor()
) {
    private val appContext = context.applicationContext

    fun listAvailableLocations(): List<CacheLocationInfo> {
        val out = ArrayList<CacheLocationInfo>()

        val internalRoot = File(appContext.cacheDir, CACHE_SUBDIR).apply { mkdirs() }
        val internalStats = storageMonitor.queryStorage(internalRoot.absolutePath)
        out += CacheLocationInfo(
            locationId = DiskCacheAllocation.DEFAULT_CACHE_LOCATION_ID,
            label = "Internal App Cache",
            absolutePath = internalRoot.absolutePath,
            isRemovable = false,
            totalBytes = internalStats.totalBytes,
            availableBytes = internalStats.availableBytes,
            isWritable = internalStats.isWritable
        )

        val externalRoots = runCatching { appContext.externalCacheDirs?.filterNotNull().orEmpty() }
            .getOrDefault(emptyList())

        externalRoots.forEachIndexed { idx, baseDir ->
            val state = runCatching { Environment.getExternalStorageState(baseDir) }.getOrNull()
            if (state == Environment.MEDIA_MOUNTED || baseDir.exists()) {
                val targetDir = File(baseDir, CACHE_SUBDIR).apply { mkdirs() }
                val stats = storageMonitor.queryStorage(targetDir.absolutePath)
                val removable = runCatching { Environment.isExternalStorageRemovable(baseDir) }.getOrDefault(idx > 0)
                val id = if (idx == 0) "external_primary" else "external_vol_$idx"
                val label = if (removable) "External USB / Removable Cache ($idx)" else "Shared App Cache"
                out += CacheLocationInfo(
                    locationId = id,
                    label = label,
                    absolutePath = targetDir.absolutePath,
                    isRemovable = removable,
                    totalBytes = stats.totalBytes,
                    availableBytes = stats.availableBytes,
                    isWritable = stats.isWritable
                )
            }
        }

        return out
    }

    fun resolveDirectory(locationId: String): File {
        val candidates = listAvailableLocations()
        val chosen = candidates.firstOrNull { it.locationId == locationId && it.isWritable }
            ?: candidates.firstOrNull { it.isWritable }
            ?: candidates.first()
        return File(chosen.absolutePath).apply { mkdirs() }
    }

    companion object {
        const val CACHE_SUBDIR = "movifi_buffer"
    }
}
