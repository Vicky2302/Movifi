package com.movifi.core.buffer

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.CRC32

class CorruptChunkException(message: String) : IOException(message)

/**
 * Manages disk-backed `.part` (in-progress) and `.bin` (CRC32-verified complete) chunk files.
 * Guarantees safe handle cleanup before moves/deletes so eviction and corruption healing work
 * reliably on both Android Linux and Windows JVM test runners.
 */
class DiskChunkStore(
    @Volatile var rootDirectory: File
) : Closeable {
    private val chunkLocks = ConcurrentHashMap<String, Any>()
    private val readChannelCache = object : LinkedHashMap<String, CachedReadHandle>(24, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedReadHandle>): Boolean {
            if (size > MAX_POOLED_READ_HANDLES) {
                runCatching { eldest.value.close() }
                return true
            }
            return false
        }
    }
    private val channelCacheLock = Any()

    init {
        rootDirectory.mkdirs()
    }

    fun updateRootDirectory(newRoot: File) {
        closeAllReadHandles()
        newRoot.mkdirs()
        rootDirectory = newRoot
    }

    fun sessionDirectory(cacheKey: String): File {
        val safeKey = sanitizeKey(cacheKey)
        return File(rootDirectory, safeKey)
    }

    fun completeFile(cacheKey: String, chunkIndex: Int): File {
        return File(sessionDirectory(cacheKey), String.format(Locale.US, "chunk_%06d.bin", chunkIndex))
    }

    fun partFile(cacheKey: String, chunkIndex: Int): File {
        return File(sessionDirectory(cacheKey), String.format(Locale.US, "chunk_%06d.part", chunkIndex))
    }

    fun preparePartForResume(cacheKey: String, chunkIndex: Int, recordedBytes: Int): Int {
        synchronized(lockFor(cacheKey, chunkIndex)) {
            val part = partFile(cacheKey, chunkIndex)
            if (!part.exists()) return 0
            val actualLen = part.length()
            if (actualLen <= 0L) {
                part.delete()
                return 0
            }
            val safeLen = minOf(actualLen, recordedBytes.toLong().coerceAtLeast(0L)).toInt()
            if (actualLen > safeLen.toLong()) {
                RandomAccessFile(part, "rw").use { raf ->
                    raf.setLength(safeLen.toLong())
                }
            }
            return safeLen
        }
    }

    fun appendPartBytes(
        cacheKey: String,
        chunkIndex: Int,
        offsetInChunk: Int,
        bytes: ByteArray,
        length: Int
    ): Int {
        synchronized(lockFor(cacheKey, chunkIndex)) {
            closeReadHandle(cacheKey, chunkIndex)
            val dir = sessionDirectory(cacheKey)
            if (!dir.exists()) dir.mkdirs()
            val part = partFile(cacheKey, chunkIndex)
            RandomAccessFile(part, "rw").use { raf ->
                val ch = raf.channel
                if (offsetInChunk == 0 && ch.size() > 0L) {
                    ch.truncate(0L)
                } else if (offsetInChunk > 0 && ch.size() != offsetInChunk.toLong()) {
                    ch.truncate(minOf(ch.size(), offsetInChunk.toLong()))
                }
                val targetPos = offsetInChunk.toLong()
                var written = 0
                val buf = ByteBuffer.wrap(bytes, 0, length)
                while (buf.hasRemaining()) {
                    written += ch.write(buf, targetPos + written)
                }
                return (offsetInChunk + written)
            }
        }
    }

    fun finalizePartToComplete(
        cacheKey: String,
        chunkIndex: Int,
        expectedBytes: Int
    ): Long {
        synchronized(lockFor(cacheKey, chunkIndex)) {
            closeReadHandle(cacheKey, chunkIndex)
            val part = partFile(cacheKey, chunkIndex)
            if (!part.exists() || part.length() != expectedBytes.toLong()) {
                throw CorruptChunkException(
                    "Part file size mismatch for $cacheKey:$chunkIndex (expected=$expectedBytes, actual=${part.length()})"
                )
            }
            RandomAccessFile(part, "rw").use { raf ->
                raf.channel.force(true)
            }
            val crc32 = computeCrc32(part)
            val bin = completeFile(cacheKey, chunkIndex)
            bin.parentFile?.mkdirs()
            try {
                Files.move(part.toPath(), bin.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } catch (_: IOException) {
                if (bin.exists()) bin.delete()
                if (!part.renameTo(bin)) {
                    throw IOException("Failed to rename ${part.name} to ${bin.name}")
                }
            }
            return crc32
        }
    }

    fun readCompleteSlice(
        cacheKey: String,
        chunkIndex: Int,
        inChunkOffset: Int,
        expectedBytes: Int,
        expectedCrc32: Long?,
        verifyCrc32Now: Boolean,
        dst: ByteArray,
        dstOffset: Int,
        length: Int
    ): Int {
        synchronized(lockFor(cacheKey, chunkIndex)) {
            val bin = completeFile(cacheKey, chunkIndex)
            if (!bin.exists() || bin.length() != expectedBytes.toLong()) {
                closeReadHandle(cacheKey, chunkIndex)
                throw CorruptChunkException("Missing or truncated complete chunk $cacheKey:$chunkIndex")
            }
            if (verifyCrc32Now && expectedCrc32 != null) {
                val actualCrc = computeCrc32(bin)
                if (actualCrc != expectedCrc32) {
                    closeReadHandle(cacheKey, chunkIndex)
                    bin.delete()
                    throw CorruptChunkException("CRC32 mismatch on chunk $cacheKey:$chunkIndex")
                }
            }
            val remaining = (expectedBytes - inChunkOffset).coerceAtLeast(0)
            val toRead = minOf(length, remaining)
            if (toRead <= 0) return -1

            val handle = getOrOpenReadHandle(cacheKey, chunkIndex, bin)
            val buf = ByteBuffer.wrap(dst, dstOffset, toRead)
            var totalRead = 0
            while (totalRead < toRead) {
                val n = handle.channel.read(buf, inChunkOffset.toLong() + totalRead)
                if (n <= 0) break
                totalRead += n
            }
            if (totalRead <= 0) {
                throw CorruptChunkException("Unexpected EOF reading chunk $cacheKey:$chunkIndex at $inChunkOffset")
            }
            return totalRead
        }
    }

    fun loadCompleteChunkBytes(
        cacheKey: String,
        chunkIndex: Int,
        expectedBytes: Int
    ): ByteArray? {
        synchronized(lockFor(cacheKey, chunkIndex)) {
            val bin = completeFile(cacheKey, chunkIndex)
            if (!bin.exists() || bin.length() != expectedBytes.toLong()) return null
            val out = ByteArray(expectedBytes)
            val handle = getOrOpenReadHandle(cacheKey, chunkIndex, bin)
            val buf = ByteBuffer.wrap(out)
            var pos = 0L
            while (buf.hasRemaining()) {
                val n = handle.channel.read(buf, pos)
                if (n <= 0) break
                pos += n
            }
            return if (pos == expectedBytes.toLong()) out else null
        }
    }

    fun readPartBytes(
        cacheKey: String,
        chunkIndex: Int,
        inChunkOffset: Int,
        dst: ByteArray,
        dstOffset: Int,
        length: Int
    ): Int {
        synchronized(lockFor(cacheKey, chunkIndex)) {
            val part = partFile(cacheKey, chunkIndex)
            if (!part.exists()) return -1
            RandomAccessFile(part, "r").use { raf ->
                val fileLen = raf.length()
                if (inChunkOffset.toLong() >= fileLen) return -1
                val toRead = minOf(length.toLong(), fileLen - inChunkOffset.toLong()).toInt()
                if (toRead <= 0) return -1
                val buf = ByteBuffer.wrap(dst, dstOffset, toRead)
                var totalRead = 0
                while (totalRead < toRead) {
                    val n = raf.channel.read(buf, inChunkOffset.toLong() + totalRead)
                    if (n <= 0) break
                    totalRead += n
                }
                return totalRead
            }
        }
    }

    fun deleteChunkFiles(cacheKey: String, chunkIndex: Int): Long {
        synchronized(lockFor(cacheKey, chunkIndex)) {
            closeReadHandle(cacheKey, chunkIndex)
            var freed = 0L
            val bin = completeFile(cacheKey, chunkIndex)
            if (bin.exists()) {
                freed += bin.length()
                bin.delete()
            }
            val part = partFile(cacheKey, chunkIndex)
            if (part.exists()) {
                freed += part.length()
                part.delete()
            }
            return freed
        }
    }

    fun deleteSessionDirectory(cacheKey: String): Long {
        closeSessionReadHandles(cacheKey)
        val dir = sessionDirectory(cacheKey)
        if (!dir.exists()) return 0L
        var freed = 0L
        dir.listFiles()?.forEach { f ->
            freed += f.length()
            f.delete()
        }
        dir.delete()
        return freed
    }

    fun deleteAllCachedFiles(): Long {
        closeAllReadHandles()
        var freed = 0L
        rootDirectory.listFiles()?.forEach { child ->
            if (child.isDirectory) {
                child.listFiles()?.forEach { f ->
                    freed += f.length()
                    f.delete()
                }
                child.delete()
            } else {
                freed += child.length()
                child.delete()
            }
        }
        return freed
    }

    fun computeCrc32(file: File): Long {
        val crc = CRC32()
        val buf = ByteArray(64 * 1024)
        file.inputStream().use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                crc.update(buf, 0, n)
            }
        }
        return crc.value
    }

    fun computeTotalDiskUsedBytes(): Long {
        var total = 0L
        rootDirectory.listFiles()?.forEach { child ->
            if (child.isDirectory) {
                child.listFiles()?.forEach { f ->
                    if (f.name.endsWith(".bin") || f.name.endsWith(".part")) {
                        total += f.length()
                    }
                }
            }
        }
        return total
    }

    private fun getOrOpenReadHandle(cacheKey: String, chunkIndex: Int, file: File): CachedReadHandle {
        val handleKey = "$cacheKey:$chunkIndex"
        synchronized(channelCacheLock) {
            val existing = readChannelCache[handleKey]
            if (existing != null && existing.channel.isOpen) {
                return existing
            }
            val raf = RandomAccessFile(file, "r")
            val handle = CachedReadHandle(raf, raf.channel)
            readChannelCache[handleKey] = handle
            return handle
        }
    }

    private fun closeReadHandle(cacheKey: String, chunkIndex: Int) {
        val handleKey = "$cacheKey:$chunkIndex"
        synchronized(channelCacheLock) {
            readChannelCache.remove(handleKey)?.let { handle ->
                runCatching { handle.close() }
            }
        }
    }

    private fun closeSessionReadHandles(cacheKey: String) {
        val prefix = "$cacheKey:"
        synchronized(channelCacheLock) {
            val it = readChannelCache.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                if (entry.key.startsWith(prefix)) {
                    runCatching { entry.value.close() }
                    it.remove()
                }
            }
        }
    }

    private fun closeAllReadHandles() {
        synchronized(channelCacheLock) {
            readChannelCache.values.forEach { handle ->
                runCatching { handle.close() }
            }
            readChannelCache.clear()
        }
    }

    private fun lockFor(cacheKey: String, chunkIndex: Int): Any {
        return chunkLocks.computeIfAbsent("$cacheKey:$chunkIndex") { Any() }
    }

    override fun close() {
        closeAllReadHandles()
    }

    private class CachedReadHandle(
        private val raf: RandomAccessFile,
        val channel: FileChannel
    ) : Closeable {
        override fun close() {
            runCatching { channel.close() }
            runCatching { raf.close() }
        }
    }

    companion object {
        private const val MAX_POOLED_READ_HANDLES = 16

        fun sanitizeKey(raw: String): String {
            return raw.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(96)
        }
    }
}
