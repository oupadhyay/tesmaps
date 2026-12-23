package com.tesmaps.net

import android.util.Log
import java.io.BufferedOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Serves the static web client from the phone.
 *
 * Chromium asks for a local-network permission when a public page (GitHub Pages) opens WebTransport to
 * a local address. A page that itself comes from a local address does not need it.
 */
class LocalWebServer(private val loadAsset: (path: String) -> ByteArray?) {

    @Volatile
    private var serverSocket: ServerSocket? = null
    private var workers: ThreadPoolExecutor? = null

    val port: Int get() = serverSocket?.localPort ?: -1

    fun start(identity: TlsIdentity, bindIp: String, port: Int) {
        val socket = identity.sslContext().serverSocketFactory.createServerSocket()
        try {
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(InetAddress.getByName(bindIp), port))
        } catch (t: Throwable) {
            socket.close()
            throw t
        }
        serve(socket)
    }

    internal fun serve(socket: ServerSocket) {
        check(serverSocket == null) { "already running" }
        val pool = ThreadPoolExecutor(WORKERS, WORKERS, 30L, TimeUnit.SECONDS, ArrayBlockingQueue(WORKERS * 4))
        pool.allowCoreThreadTimeOut(true)
        workers = pool
        serverSocket = socket
        Thread({ acceptLoop(socket, pool) }, "tesmaps-web").apply { isDaemon = true }.start()
    }

    fun stop() {
        val socket = serverSocket
        serverSocket = null
        runCatching { socket?.close() }
        workers?.shutdownNow()
        workers = null
    }

    private fun acceptLoop(socket: ServerSocket, pool: ThreadPoolExecutor) {
        while (!socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (t: Throwable) {
                if (!socket.isClosed) Log.w(TAG, "accept failed: ${t.message}")
                continue
            }
            try {
                pool.execute { client.use(::handle) }
            } catch (_: RejectedExecutionException) {
                runCatching { client.close() }
            }
        }
    }

    private fun handle(client: Socket) {
        try {
            client.soTimeout = READ_TIMEOUT_MS
            // The TLS handshake runs here, on the first read, so a slow client cannot block accept().
            val requestLine = readRequestHead(client.getInputStream()) ?: return
            val out = BufferedOutputStream(client.getOutputStream())
            val parts = requestLine.split(' ')
            val method = parts[0]
            val path = parts.getOrNull(1)?.let(::assetPath)
            val body = path?.let(loadAsset)
            when {
                method != "GET" && method != "HEAD" -> out.write(head("405 Method Not Allowed", TEXT, 0))
                path == null || body == null -> out.write(head("404 Not Found", TEXT, 0))
                else -> {
                    out.write(head("200 OK", contentType(path), body.size))
                    if (method == "GET") out.write(body)
                }
            }
            out.flush()
        } catch (t: Throwable) {
            Log.d(TAG, "request ended: ${t.message}")
        }
    }

    companion object {
        private const val TAG = "LocalWebServer"
        private const val WORKERS = 8
        private const val READ_TIMEOUT_MS = 5_000
        private const val MAX_HEAD_BYTES = 16 * 1024
        private const val TEXT = "text/plain; charset=utf-8"
        private val SAFE_PATH = Regex("[A-Za-z0-9._/-]+")

        /** Returns the request line once the full header block has arrived, or null if there is no valid one. */
        internal fun readRequestHead(input: InputStream): String? {
            val head = StringBuilder()
            val source = input.buffered()
            while (head.length < MAX_HEAD_BYTES) {
                val b = source.read()
                if (b < 0) return null
                head.append(b.toChar())
                if (b == '\n'.code && head.endsWith("\r\n\r\n")) return head.substring(0, head.indexOf("\r\n"))
            }
            return null
        }

        /** Maps a request target to an asset path, or null if it could leave the web folder. */
        internal fun assetPath(target: String): String? {
            val path = target.substringBefore('?').substringBefore('#')
            if (!path.startsWith("/")) return null
            val relative = path.drop(1).ifEmpty { "index.html" }
            if (!SAFE_PATH.matches(relative)) return null
            if (relative.split('/').any { it.isEmpty() || it == "." || it == ".." }) return null
            return relative
        }

        internal fun contentType(path: String): String = when (path.substringAfterLast('.')) {
            "html" -> "text/html; charset=utf-8"
            "js" -> "text/javascript; charset=utf-8"
            "css" -> "text/css; charset=utf-8"
            "svg" -> "image/svg+xml"
            "png" -> "image/png"
            "webmanifest" -> "application/manifest+json"
            else -> "application/octet-stream"
        }

        private fun head(status: String, type: String, length: Int): ByteArray =
            (
                "HTTP/1.1 $status\r\nContent-Type: $type\r\nContent-Length: $length\r\n" +
                    "Cache-Control: no-cache\r\nX-Content-Type-Options: nosniff\r\nConnection: close\r\n\r\n"
                ).toByteArray(Charsets.US_ASCII)
    }
}
