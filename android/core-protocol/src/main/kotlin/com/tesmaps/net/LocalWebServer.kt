package com.tesmaps.net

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

    private fun handle(raw: Socket, tls: SSLContext?) {
        var handedOver = false
        try {
            raw.soTimeout = READ_TIMEOUT_MS
            raw.sendBufferSize = SEND_BUFFER_BYTES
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
                }, "tesmaps-ws-read").apply { isDaemon = true }.start()
                handedOver = true
                return
            }
            val out = BufferedOutputStream(client.getOutputStream())
            val path = assetPath(head.target)
            val body = if (path == CODE_CHECK_PATH && webSockets != null) {
                """{"ok":${webSockets.isAuthorized(head.target)}}""".toByteArray()
            } else {
                path?.let(loadAsset)
            }
            when {
                head.method != "GET" && head.method != "HEAD" -> out.write(responseHead("405 Method Not Allowed", TEXT, 0))
                path == null || body == null -> out.write(responseHead("404 Not Found", TEXT, 0))
                else -> {
                    out.write(responseHead("200 OK", contentType(path), body.size))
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
        // Keeps a slow link's backlog in our queue, where stale video can be dropped, instead of in the kernel.
        private const val SEND_BUFFER_BYTES = 256 * 1024
        private const val MAX_HEAD_BYTES = 16 * 1024
        private const val TEXT = "text/plain; charset=utf-8"
        private val SAFE_PATH = Regex("[A-Za-z0-9._/-]+")

        /** Reads the request line and headers, or returns null if there is no valid head. */
        internal fun readRequestHead(input: InputStream): WebSocketHub.RequestHead? {
            val text = StringBuilder()
            while (!text.endsWith("\r\n\r\n")) {
                val b = input.read()
                if (b < 0 || text.length >= MAX_HEAD_BYTES) return null
                text.append(b.toChar())
            }
            val lines = text.lines()
            val request = lines.first().split(' ')
            if (request.size != 3) return null
            val headers = lines.drop(1).filter { ':' in it }
                .associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
            return WebSocketHub.RequestHead(request[0], request[1], headers)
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

        private fun responseHead(status: String, type: String, length: Int): ByteArray =
            (
                "HTTP/1.1 $status\r\nContent-Type: $type\r\nContent-Length: $length\r\n" +
                    "Cache-Control: no-cache\r\nX-Content-Type-Options: nosniff\r\nConnection: close\r\n\r\n"
                ).toByteArray(Charsets.US_ASCII)
    }
}
