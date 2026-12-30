package com.tesmaps.net

import java.io.BufferedOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

/**
 * Serves the static web client from the phone.
 *
 * Chromium asks for a local-network permission when a public page (GitHub Pages) opens WebTransport to
 * a local address. A page that itself comes from a local address does not need it.
 *
 * With [webSockets], the same port also accepts the TCP fallback stream at [WebSocketHub.PATH].
 */
class LocalWebServer(
    private val log: (String) -> Unit = {},
    private val webSockets: WebSocketHub? = null,
    private val loadAsset: (path: String) -> ByteArray?,
) {

    @Volatile
    private var serverSocket: ServerSocket? = null
    private var workers: ThreadPoolExecutor? = null
    /** In-memory cache for immutable hashed asset files under `assets/` to avoid repeated APK asset reads. */
    private val immutableAssetCache = ConcurrentHashMap<String, ByteArray>()

    val port: Int get() = serverSocket?.localPort ?: -1

    /** Serves HTTPS with [identity]. Without it, serves plain HTTP: browsers trust that only on localhost. */
    fun start(identity: TlsIdentity?, bindIp: String, port: Int) {
        val tls = identity?.sslContext()
        val socket = ServerSocket()
        try {
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(InetAddress.getByName(bindIp), port))
        } catch (t: Throwable) {
            socket.close()
            throw t
        }
        serve(socket, tls)
    }

    internal fun serve(socket: ServerSocket, tls: SSLContext? = null) {
        check(serverSocket == null) { "already running" }
        val pool = ThreadPoolExecutor(WORKERS, WORKERS, 30L, TimeUnit.SECONDS, ArrayBlockingQueue(WORKERS * 4))
        pool.allowCoreThreadTimeOut(true)
        workers = pool
        serverSocket = socket
        Thread({ acceptLoop(socket, pool, tls) }, "tesmaps-web").apply { isDaemon = true }.start()
    }

    fun stop() {
        val socket = serverSocket
        serverSocket = null
        webSockets?.disconnect("server stopped")
        runCatching { socket?.close() }
        workers?.shutdownNow()
        workers = null
        immutableAssetCache.clear()
    }

    private fun acceptLoop(socket: ServerSocket, pool: ThreadPoolExecutor, tls: SSLContext?) {
        while (!socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (t: Throwable) {
                if (!socket.isClosed) log("accept failed: ${t.message}")
                continue
            }
            try {
                pool.execute { handle(client, tls) }
            } catch (_: RejectedExecutionException) {
                runCatching { client.close() }
            }
        }
    }

    private fun loadCachedAsset(path: String): ByteArray? {
        if (!isImmutableAsset(path)) return loadAsset(path)
        immutableAssetCache[path]?.let { return it }
        val bytes = loadAsset(path) ?: return null
        if (immutableAssetCache.size < MAX_CACHED_ASSETS) {
            immutableAssetCache.putIfAbsent(path, bytes)
        }
        return bytes
    }

    private fun handle(raw: Socket, tls: SSLContext?) {
        var handedOver = false
        try {
            raw.soTimeout = READ_TIMEOUT_MS
            raw.sendBufferSize = SEND_BUFFER_BYTES
            raw.tcpNoDelay = true
            runCatching { raw.trafficClass = WebSocketHub.DSCP_AF41 }
            // The TLS handshake runs here, on the first read, so a slow client cannot block accept().
            val client = if (tls == null) raw else wrapTls(raw, tls)
            val input = client.getInputStream().buffered()
            val head = readRequestHead(input) ?: return
            if (webSockets != null && head.target.substringBefore('?') == WebSocketHub.PATH) {
                // A stream lives as long as the drive, so it must not occupy a page worker.
                Thread({
                    try {
                        webSockets.serve(raw, client, input, head)
                    } catch (t: Throwable) {
                        log("websocket ended: ${t.message}")
                    } finally {
                        runCatching { client.close() }
                    }
                }, "tesmaps-ws-read").apply {
                    isDaemon = true
                    priority = Thread.MAX_PRIORITY // Carries incoming pings and touch input.
                }.start()
                handedOver = true
                return
            }
            val out = BufferedOutputStream(client.getOutputStream())
            val path = assetPath(head.target)
            val body = if (path == CODE_CHECK_PATH && webSockets != null) {
                """{"ok":${webSockets.isAuthorized(head.target)}}""".toByteArray()
            } else {
                path?.let(::loadCachedAsset)
            }
            when {
                head.method != "GET" && head.method != "HEAD" -> out.write(responseHead("405 Method Not Allowed", TEXT, 0))
                path == null || body == null -> out.write(responseHead("404 Not Found", TEXT, 0))
                else -> {
                    val cacheControl = if (isImmutableAsset(path)) CACHE_IMMUTABLE else CACHE_NO_CACHE
                    out.write(responseHead("200 OK", contentType(path), body.size, cacheControl))
                    if (head.method == "GET") out.write(body)
                }
            }
            out.flush()
            client.close()
        } catch (t: Throwable) {
            log("request ended: ${t.message}")
        } finally {
            if (!handedOver) runCatching { raw.close() }
        }
    }

    private fun wrapTls(raw: Socket, tls: SSLContext): Socket =
        (tls.socketFactory.createSocket(raw, raw.inetAddress.hostAddress, raw.port, true) as SSLSocket)
            .apply { useClientMode = false }

    companion object {
        /** Tells the page whether its pairing code is right, because a browser does not say why a connection failed. */
        const val CODE_CHECK_PATH = "code.json"
        private const val WORKERS = 8
        private const val READ_TIMEOUT_MS = 5_000
        // 64 KB keeps kernel TCP bufferbloat 4x lower on slow Wi-Fi while holding a full video frame.
        internal const val SEND_BUFFER_BYTES = 64 * 1024
        private const val MAX_HEAD_BYTES = 16 * 1024
        private const val MAX_CACHED_ASSETS = 64
        private const val TEXT = "text/plain; charset=utf-8"
        internal const val CACHE_NO_CACHE = "no-cache"
        internal const val CACHE_IMMUTABLE = "public, max-age=31536000, immutable"
        private val SAFE_PATH = Regex("[A-Za-z0-9._/-]+")

        internal fun isImmutableAsset(path: String): Boolean = path.startsWith("assets/")

        /**
         * Reads the HTTP request line and headers into a bounded byte buffer without over-reading past `\r\n\r\n`
         * (so upgraded WebSocket payload bytes remain intact in [input]).
         */
        internal fun readRequestHead(input: InputStream): WebSocketHub.RequestHead? {
            val lineBuf = ByteArray(4096)
            var totalBytes = 0

            fun readHeaderLine(): String? {
                var len = 0
                var prevCr = false
                while (true) {
                    if (totalBytes >= MAX_HEAD_BYTES) return null
                    val b = input.read()
                    if (b < 0) return null
                    totalBytes++
                    if (prevCr && b == '\n'.code) {
                        return String(lineBuf, 0, len - 1, Charsets.ISO_8859_1)
                    }
                    if (len >= lineBuf.size) return null
                    lineBuf[len++] = b.toByte()
                    prevCr = b == '\r'.code
                }
            }

            val requestLine = readHeaderLine() ?: return null
            val firstSpace = requestLine.indexOf(' ')
            if (firstSpace <= 0) return null
            val secondSpace = requestLine.indexOf(' ', firstSpace + 1)
            if (secondSpace <= firstSpace + 1 || requestLine.indexOf(' ', secondSpace + 1) >= 0) return null
            val method = requestLine.substring(0, firstSpace)
            val target = requestLine.substring(firstSpace + 1, secondSpace)

            val headers = HashMap<String, String>(16)
            while (true) {
                val line = readHeaderLine() ?: return null
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val name = line.substring(0, colon).trim().lowercase(Locale.ROOT)
                    val value = line.substring(colon + 1).trim()
                    headers[name] = value
                }
            }
            return WebSocketHub.RequestHead(method, target, headers)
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
            "json" -> "application/json"
            "png" -> "image/png"
            "woff2" -> "font/woff2"
            "webmanifest" -> "application/manifest+json"
            else -> "application/octet-stream"
        }

        private fun responseHead(
            status: String,
            type: String,
            length: Int,
            cacheControl: String = CACHE_NO_CACHE,
        ): ByteArray =
            (
                "HTTP/1.1 $status\r\nContent-Type: $type\r\nContent-Length: $length\r\n" +
                    "Cache-Control: $cacheControl\r\nX-Content-Type-Options: nosniff\r\nConnection: close\r\n\r\n"
                ).toByteArray(Charsets.US_ASCII)
    }
}
