package com.movifi.core.buffer

import kotlin.math.roundToLong

/**
 * Exponentially Weighted Moving Average (EWMA) throughput estimator updated from 64 KB
 * network reads. Adapts quickly after stalls/reconnects via higher recovery alpha.
 */
class EwmaBandwidthEstimator(
    private val steadyAlpha: Double = 0.25,
    private val recoveryAlpha: Double = 0.50
) {
    private val lock = Any()
    private var ewmaBps: Double = 0.0
    private var totalBytesDownloaded: Long = 0L
    private var inRecoveryWindow: Boolean = false

    fun recordBytes(byteCount: Long, elapsedNanos: Long) {
        if (byteCount <= 0L) return
        val safeNanos = elapsedNanos.coerceAtLeast(1_000L) // minimum 1 us to prevent division blowup
        val instantBps = (byteCount.toDouble() * 8.0 * 1_000_000_000.0) / safeNanos.toDouble()
        synchronized(lock) {
            totalBytesDownloaded += byteCount
            val alpha = if (inRecoveryWindow) {
                inRecoveryWindow = false
                recoveryAlpha
            } else {
                steadyAlpha
            }
            ewmaBps = if (ewmaBps <= 0.0) {
                instantBps
            } else {
                alpha * instantBps + (1.0 - alpha) * ewmaBps
            }
        }
    }

    fun markStallOrReconnect() {
        synchronized(lock) {
            inRecoveryWindow = true
        }
    }

    fun currentEstimatedBps(): Long = synchronized(lock) {
        ewmaBps.roundToLong().coerceAtLeast(0L)
    }

    fun totalBytes(): Long = synchronized(lock) {
        totalBytesDownloaded
    }

    fun reset(initialBps: Long = 0L) {
        synchronized(lock) {
            ewmaBps = initialBps.coerceAtLeast(0L).toDouble()
            inRecoveryWindow = false
        }
    }
}
