package jenavi.sta

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI
import java.util.Base64

class StaReportedStateClientTest {
    private val mapper = jacksonObjectMapper()

    @Test
    fun `reads reported states using GET without treating task results or sampling time as reports`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var method: String? = null
        var authorization: String? = null
        server.createContext("/console/api/actuators") { exchange ->
            method = exchange.requestMethod
            authorization = exchange.requestHeaders.getFirst("Authorization")
            val bytes = """{"actuators":[{"capabilities":[
                {"id":5,"runtime":{"reportedState":{"power":true,"brightness":42}},"recentTasks":[{"result":{"power":false}}]},
                {"id":6,"runtime":{"reportedState":null}},
                {"id":7,"runtime":{}},
                {"id":"8","runtime":{"reportedState":{}}}
            ]}]}""".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val base = URI("http://127.0.0.1:${server.address.port}/console/")
            val rows = StaReportedStateClient(base, mapper, "reader", "secret").states()
            assertEquals("GET", method)
            assertEquals("Basic " + Base64.getEncoder().encodeToString("reader:secret".toByteArray()), authorization)
            assertEquals(listOf(5L, 8L), rows.map { it.capabilityId })
            assertTrue(rows[0].state.path("power").asBoolean())
            assertEquals(42, rows[0].state.path("brightness").asInt())
            assertTrue(rows[1].state.isEmpty)
            assertTrue(rows.all { it.reportedAt == null })
            assertEquals("${base}api/actuators", rows[0].source)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `rejects invalid payloads and never includes response bodies in errors`() {
        var body = ""
        var status = 200
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val client = StaReportedStateClient(URI("http://127.0.0.1:${server.address.port}"), mapper)
            for (invalid in listOf(
                "sensitive-response", "{}", """{"actuators":[{}]}""",
                """{"actuators":[{"capabilities":[{"id":-1,"runtime":{}}]}]}""",
                """{"actuators":[{"capabilities":[{"id":1,"runtime":{}},{"id":1,"runtime":{}}]}]}""",
                """{"actuators":[{"capabilities":[{"id":1}]}]}""",
                """{"actuators":[{"capabilities":[{"id":1,"runtime":{"reportedState":false}}]}]}""",
            )) {
                body = invalid
                val error = assertThrows(IOException::class.java) { client.states() }
                assertFalse(error.message.orEmpty().contains("sensitive-response"))
            }
            body = "sensitive-response"
            for (code in listOf(401, 403)) {
                status = code
                val error = assertThrows(StaAuthenticationException::class.java) { client.states() }
                assertFalse(error.message.orEmpty().contains(body))
            }
            status = 500
            assertThrows(IOException::class.java) { client.states() }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `rejects plaintext remote credentials and incomplete credentials before connecting`() {
        val base = URI("http://example.invalid")
        val remote = StaReportedStateClient(base, mapper, "console-admin", "private-password")
        assertThrows(StaAuthenticationException::class.java) { remote.states() }
        for ((user, password) in listOf("user" to null, null to "password", "bad:user" to "password")) {
            val client = StaReportedStateClient(base, mapper, user, password)
            assertThrows(StaAuthenticationException::class.java) { client.states() }
        }
        for (url in listOf("ftp://example.invalid", "https://user:secret@example.invalid", "https://example.invalid/?secret=x", "https://example.invalid/#fragment")) {
            assertThrows(IllegalArgumentException::class.java) { StaReportedStateClient(URI(url), mapper) }
        }
    }

    @Test
    fun `does not follow redirects carrying credentials`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var redirected = false
        server.createContext("/api/actuators") { exchange ->
            exchange.responseHeaders.add("Location", "/redirected")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        server.createContext("/redirected") { exchange ->
            redirected = true
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        server.start()
        try {
            val client = StaReportedStateClient(URI("http://127.0.0.1:${server.address.port}"), mapper, "user", "password")
            assertThrows(IOException::class.java) { client.states() }
            assertFalse(redirected)
        } finally {
            server.stop(0)
        }
    }
}
