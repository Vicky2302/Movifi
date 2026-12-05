package com.movifi.core.buffer

/**
 * Bounded in-memory LRU read-ahead cache holding at most [maxBytes] of chunk byte arrays.
 * Random metadata tail reads outside the sequential playback window bypass promotion
 * so sequential streaming reads maintain high RAM hit rate without thrashing.
 */
class RamReadAheadCache(
    initialMaxBytes: Int
) {
    private val lock = Any()
    private var maxBytes: Int = initialMaxBytes.coerceAtLeast(0)
    private var usedBytes: Int = 0
    private val entries = LinkedHashMap<String, ByteArray>(16, 0.75f, true)

    fun putIfFits(cacheKey: String, chunkIndex: Int, data: ByteArray) {
        synchronized(lock) {
            if (maxBytes <= 0 || data.size > maxBytes) return
            val key = keyOf(cacheKey, chunkIndex)
            val old = entries.remove(key)
            if (old != null) {
                usedBytes -= old.size
            }
            while (usedBytes + data.size > maxBytes && entries.isNotEmpty()) {
                val eldest = entries.entries.iterator().next()
                usedBytes -= eldest.value.size
                entries.remove(eldest.key)
            }
            if (usedBytes + data.size <= maxBytes) {
                entries[key] = data
                usedBytes += data.size
            }
        }
    }

    fun readSlice(
        cacheKey: String,
        chunkIndex: Int,
        inChunkOffset: Int,
        dst: ByteArray,
        dstOffset: Int,
        length: Int
    ): Int {
        synchronized(lock) {
            val arr = entries[keyOf(cacheKey, chunkIndex)] ?: return -1
            if (inChunkOffset >= arr.size) return -1
            val toCopy = minOf(length, arr.size - inChunkOffset)
            System.arraycopy(arr, inChunkOffset, dst, dstOffset, toCopy)
            return toCopy
        }
    }

    fun getFullChunk(cacheKey: String, chunkIndex: Int): ByteArray? = synchronized(lock) {
        entries[keyOf(cacheKey, chunkIndex)]
    }

    fun removeChunk(cacheKey: String, chunkIndex: Int) {
        synchronized(lock) {
            val removed = entries.remove(keyOf(cacheKey, chunkIndex))
            if (removed != null) {
                usedBytes = (usedBytes - removed.size).coerceAtLeast(0)
            }
        }
    }

    fun removeSession(cacheKey: String) {
        synchronized(lock) {
            val prefix = "$cacheKey:"
            val it = entries.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                if (entry.key.startsWith(prefix)) {
                    usedBytes = (usedBytes - entry.value.size).coerceAtLeast(0)
                    it.remove()
                }
            }
        }
    }

    fun clear() {
        synchronized(lock) {
            entries.clear()
            usedBytes = 0
        }
    }

    fun updateMaxBytes(newMaxBytes: Int) {
        synchronized(lock) {
            maxBytes = newMaxBytes.coerceAtLeast(0)
            while (usedBytes > maxBytes && entries.isNotEmpty()) {
                val eldest = entries.entries.iterator().next()
                usedBytes -= eldest.value.size
                entries.remove(eldest.key)
            }
        }
    }

    fun currentUsedBytes(): Int = synchronized(lock) { usedBytes }

    fun currentMaxBytes(): Int = synchronized(lock) { maxBytes }

    private fun keyOf(cacheKey: String, chunkIndex: Int): String = "$cacheKey:$chunkIndex"
}
