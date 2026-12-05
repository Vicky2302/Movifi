package com.movifi.core.player

import com.movifi.core.buffer.BufferCoordinator
import com.movifi.core.protocol.ByteRangeParseResult
import com.movifi.core.protocol.HttpByteRangeParser
import java.io.BufferedReader
import java.io.Closeable
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking

/**
 * Lightweight 127.0.0.1 HTTP/1.1 Byte-Range proxy backed directly by [BufferCoordinator].
 * Enables fallback engines (such as LibVLC) to share the exact same disk/RAM cache without
 * creating any duplicate cache files on disk or exposing any non-loopback network socket.
 */
class LoopbackBufferHttpProxy(
    private val coordinator: BufferCoordinator,
    @Volatile var totalFileBytes: Long,
    @Volatile var mimeType: String = "video/x-matroska",
    @Volatile var mediaId: String = "media"
) : Closeable {

    private val secretToken: String = UUID.randomUUID().toString().replace("-", "")
    private val closed = AtomicBoolean(false)
    private val acceptExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "MovifiLoopbackProxyAccept").apply { isDaemon = true }
    }
    private val workerPool = Executors.newCachedThreadPool { r ->
        Thread(r, "MovifiLoopbackProxyWorker").apply { isDaemon = true }
    }

    private val serverSocket: ServerSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))

    val port: Int get() = serverSocket.localPort

    fun streamUrl(): String = "http://127.0.0.1:$port/proxy/$secretToken/$mediaId"

    init {
        acceptExecutor.execute {
            while (!closed.get() && !serverSocket.isClosed) {
                try {
                    val client = serverSocket.accept()
                    workerPool.execute { handleClient(client) }
                } catch (_: SocketException) {
                    break
                } catch (_: Throwable) {
                    if (closed.get()) break
                }
            }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            sock.soTimeout = 30_000
            val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.US_ASCII))
            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val path = parts[1]

            var rangeHeader: String? = null
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val key = line.substring(0, colon).trim()
                    if (key.equals("Range", ignoreCase = true)) {
                        rangeHeader = line.substring(colon + 1).trim()
                    }
                }
            }

            val out = sock.getOutputStream()
            val expectedPrefix = "/proxy/$secretToken/"
            if (!path.startsWith(expectedPrefix)) {
                writeSimpleStatus(out, 403, "Forbidden", 0L)
                return
            }
            if (method != "GET" && method != "HEAD") {
                writeSimpleStatus(out, 405, "Method Not Allowed", 0L)
                return
            }

            val total = totalFileBytes
            if (total <= 0L) {
                writeSimpleStatus(out, 404, "Not Found", 0L)
                return
            }

            val isHead = method == "HEAD"
            if (rangeHeader == null) {
                val headers = buildString {
                    append("HTTP/1.1 200 OK\r\n")
                    append("Content-Type: ").append(mimeType).append("\r\n")
                    append("Content-Length: ").append(total).append("\r\n")
                    append("Accept-Ranges: bytes\r\n")
                    append("Connection: close\r\n\r\n")
                }
                out.write(headers.toByteArray(Charsets.US_ASCII))
                if (!isHead) {
                    streamSlice(out, 0L, total - 1L)
                }
                out.flush()
                return
            }

            when (val parsed = HttpByteRangeParser.parse(rangeHeader, total)) {
                is ByteRangeParseResult.Valid -> {
                    val headers = buildString {
                        append("HTTP/1.1 206 Partial Content\r\n")
                        append("Content-Type: ").append(mimeType).append("\r\n")
                        append("Content-Range: ").append(parsed.toContentRangeHeader()).append("\r\n")
                        append("Content-Length: ").append(parsed.contentLength).append("\r\n")
                        append("Accept-Ranges: bytes\r\n")
                        append("Connection: close\r\n\r\n")
                    }
                    out.write(headers.toByteArray(Charsets.US_ASCII))
                    if (!isHead) {
                        streamSlice(out, parsed.start, parsed.endInclusive)
                    }
                    out.flush()
                }
                is ByteRangeParseResult.Unsatisfiable -> {
                    val headers = buildString {
                        append("HTTP/1.1 416 Range Not Satisfiable\r\n")
                        append("Content-Range: ").append(parsed.toContentRangeHeader()).append("\r\n")
                        append("Content-Length: 0\r\n")
                        append("Connection: close\r\n\r\n")
                    }
                    out.write(headers.toByteArray(Charsets.US_ASCII))
                    out.flush()
                }
                is ByteRangeParseResult.Malformed -> {
                    writeSimpleStatus(out, 400, "Bad Request", 0L)
                }
            }
        }
    }

    private fun streamSlice(out: OutputStream, start: Long, endInclusive: Long) {
        var pos = start
        var remaining = (endInclusive - start) + 1L
        val buf = ByteArray(128 * 1024)
        while (remaining > 0L && !closed.get()) {
            val toRead = minOf(buf.size.toLong(), remaining).toInt()
            val n = runBlocking { coordinator.readAt(pos, buf, 0, toRead) }
            if (n <= 0) break
            out.write(buf, 0, n)
            pos += n.toLong()
            remaining -= n.toLong()
        }
    }

    private fun writeSimpleStatus(out: OutputStream, code: Int, reason: String, length: Long) {
        val headers = "HTTP/1.1 $code $reason\r\nContent-Length: $length\r\nConnection: close\r\n\r\n"
        out.write(headers.toByteArray(Charsets.US_ASCII))
        out.flush()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { serverSocket.close() }
        acceptExecutor.shutdownNow()
        workerPool.shutdownNow()
    }
}
