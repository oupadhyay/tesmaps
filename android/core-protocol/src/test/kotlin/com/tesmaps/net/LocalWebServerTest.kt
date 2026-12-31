package com.tesmaps.net

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyPairGenerator
import java.util.Base64

class LocalWebServerTest {

    private val server = LocalWebServer(webSockets = null) { path -> if (path == "index.html") "<p>hi</p>".toByteArray() else null }

    @Before
    fun start() = server.serve(ServerSocket(0, 50, InetAddress.getLoopbackAddress()))

    @After
    fun stop() = server.stop()

    private fun request(text: String): String =
        Socket(InetAddress.getLoopbackAddress(), server.port).use {
            it.soTimeout = 3_000
            it.getOutputStream().write(text.toByteArray())
            it.getInputStream().readBytes().decodeToString()
        }

    @Test
    fun servesIndexForRoot() {
        val response = request("GET /?v=1 HTTP/1.1\r\nHost: x\r\n\r\n")
        assertTrue(response.startsWith("HTTP/1.1 200 OK\r\n"))
        assertTrue(response.contains("Content-Type: text/html"))
        assertTrue(response.endsWith("\r\n\r\n<p>hi</p>"))
    }

    @Test
    fun headHasNoBodyAndOtherMethodsAreRefused() {
        assertTrue(request("HEAD / HTTP/1.1\r\n\r\n").endsWith("\r\n\r\n"))
        assertTrue(request("POST / HTTP/1.1\r\n\r\n").startsWith("HTTP/1.1 405"))
        assertTrue(request("GET /missing.js HTTP/1.1\r\n\r\n").startsWith("HTTP/1.1 404"))
    }

    @Test
    fun rejectsPathsOutsideTheWebFolder() {
        for (bad in listOf("/../secret", "/a/../../b", "//etc", "/%2e%2e/x", "/a\\b", "http://x/", "/./a")) {
            assertNull(bad, LocalWebServer.assetPath(bad))
        }
        assertEquals("assets/index-Ab_1.js", LocalWebServer.assetPath("/assets/index-Ab_1.js"))
        assertEquals("sw.js", LocalWebServer.assetPath("/sw.js"))
    }

    @Test
    fun tellsThePageItsVersion() {
        val html = """<link href="./assets/overpass-C9.woff2"><script src="./assets/index-Ab_-1.js"></script><link href="./assets/index-D2.css">"""
        val build = TransportMode.pageBuild(html)
        assertEquals("index-Ab_-1.js index-D2.css", build)
        assertNull(TransportMode.pageBuild("<script src=\"/src/main.ts\"></script>"))
        assertEquals("""{"transport":"ws","page":"$build"}""", TransportMode.WEBSOCKET.configJson(build).decodeToString())
        assertEquals("""{"transport":"wt"}""", TransportMode.WEBTRANSPORT.configJson(null).decodeToString())
        val flags = listOf("touch", "outage")
        assertEquals("""{"transport":"wt","page":"$build","flags":["touch","outage"]}""", TransportMode.WEBTRANSPORT.configJson(build, flags).decodeToString())
    }

    @Test
    fun parsesPkcs8KeyOnly() {
        val key = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair().private
        val body = Base64.getMimeEncoder().encodeToString(key.encoded)
        val label = "PRIVATE KEY"
        val parsed = TlsIdentity.parsePkcs8("-----BEGIN $label-----\n$body\n-----END $label-----\n", "EC")
        assertArrayEquals(key.encoded, parsed.encoded)
        assertTrue(runCatching { TlsIdentity.parsePkcs8("-----BEGIN EC $label-----\n$body", "EC") }.isFailure)
    }
}
