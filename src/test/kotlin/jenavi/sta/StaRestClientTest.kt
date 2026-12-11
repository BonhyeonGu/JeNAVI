package jenavi.sta

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI
import java.time.Instant

class StaRestClientTest {
    private val mapper = jacksonObjectMapper()

    @Test
    fun `tasking definitions paginate and task history and pending refresh stay read only`() {
        val requests = mutableListOf<String>()
        var definitionPages = 0
        var missing = false
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            assertEquals("GET", exchange.requestMethod)
            requests.add(exchange.requestURI.toString())
            val body = when (exchange.requestURI.path) {
                "/v2.0/TaskingCapabilities" -> if (++definitionPages == 1) """{"value":[{"id":12}]}""" else """{"value":[]}"""
                "/v2.0/Tasks" -> """{"value":[{"id":55}]}"""
                else -> """{"id":55,"status":"completed"}"""
            }.toByteArray()
            exchange.sendResponseHeaders(if (missing) 404 else 200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val client = StaRestClient(URI("http://127.0.0.1:${server.address.port}/v2.0"), mapper)
            assertEquals(12, client.actuationDefinitions().single().path("id").asInt())
            assertTrue(requests[1].contains("id%20gt%2012"))
            assertTrue(requests[0].contains("Actuator,Thing("))
            assertEquals(55, client.tasks(Instant.parse("2026-11-19T00:00:00Z"), 54).single().path("id").asInt())
            assertTrue(requests.last().contains("creationTime%20ge%202026-11-19T00:00:00Z%20and%20id%20gt%2054"))
            assertEquals("completed", client.task(55)?.path("status")?.asText())
            missing = true
            assertNull(client.task(55))
            assertThrows(IllegalArgumentException::class.java) { client.task(-1) }
        } finally { server.stop(0) }
    }

    @Test
    fun `datastream discovery continues short pages without trusting next links`() {
        val queries = mutableListOf<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v2.0/Datastreams") { exchange ->
            queries.add(exchange.requestURI.query)
            val body = when (queries.size) {
                1 -> """{"value":[{"id":0},{"id":19}],"@odata.nextLink":"http://untrusted.invalid/"}"""
                2 -> """{"value":[{"id":"25"}]}"""
                else -> """{"value":[]}"""
            }.toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val client = StaRestClient(URI("http://127.0.0.1:${server.address.port}/v2.0"), mapper)
            assertEquals(listOf(0L, 19L, 25L), client.datastreams())
            assertEquals(listOf(
                "\$select=id&\$top=100&\$orderby=id asc",
                "\$select=id&\$top=100&\$orderby=id asc&\$filter=id gt 19",
                "\$select=id&\$top=100&\$orderby=id asc&\$filter=id gt 25",
            ), queries)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `datastream discovery rejects non advancing and nonnumeric IDs`() {
        var body = """{"value":[{"id":19}]}"""
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val client = StaRestClient(URI("http://127.0.0.1:${server.address.port}/v2.0"), mapper)
            assertThrows(IOException::class.java) { client.datastreams() }
            body = """{"value":[{"id":"not-a-number"}]}"""
            assertThrows(IOException::class.java) { client.datastreams() }
            body = """{"value":[{"id":-1}]}"""
            assertThrows(IOException::class.java) { client.datastreams() }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `history and optional live lower bound use server side filters`() {
        val queries = mutableListOf<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v2.0/Datastreams(19)/Observations") { exchange ->
            queries.add(exchange.requestURI.query)
            val bytes = """{"value":[{"id":123,"result":22.4}]}""".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val client = StaRestClient(URI("http://127.0.0.1:${server.address.port}/v2.0"), mapper)
            val from = Instant.parse("2026-11-18T15:00:00Z")
            assertEquals(123, client.history(19, from, null).single().path("id").asInt())
            client.history(19, from, 100, 200)
            client.observations(19, null, from)
            client.observations(19, 100, from)
            assertEquals(listOf(
                "\$top=100&\$orderby=id asc&\$filter=phenomenonTime ge $from",
                "\$top=100&\$orderby=id asc&\$filter=phenomenonTime ge $from and id gt 100 and id le 200",
                "\$top=1&\$orderby=id desc&\$filter=phenomenonTime ge $from",
                "\$top=100&\$orderby=id asc&\$filter=id gt 100 and phenomenonTime ge $from",
            ), queries)
            assertThrows(IllegalArgumentException::class.java) { client.history(-1, from, null) }
            assertThrows(IllegalArgumentException::class.java) { client.history(19, from, -1) }
            assertThrows(IllegalArgumentException::class.java) { client.history(19, from, null, -1) }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `latest and incremental queries preserve results and ignore next links`() {
        val queries = mutableListOf<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v2.0/Datastreams(19)/Observations") { exchange ->
            queries.add(exchange.requestURI.query)
            assertEquals("GET", exchange.requestMethod)
            assertEquals("Basic dXNlcjpwYXNz", exchange.requestHeaders.getFirst("Authorization"))
            val body = """{"value":[{"id":123,"result":{"temperature":22.4,"active":true}}],"@iot.nextLink":"http://untrusted.invalid/"}""".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val client = StaRestClient(URI("http://127.0.0.1:${server.address.port}/v2.0/"), mapper, "user", "pass")
            assertEquals(22.4, client.observations(19, null).single().path("result").path("temperature").asDouble())
            assertTrue(client.observations(19, 122).single().path("result").path("active").asBoolean())
            assertEquals(listOf("\$top=1&\$orderby=id desc", "\$top=100&\$orderby=id asc&\$filter=id gt 122"), queries)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `authorization failures and redirects are explicit and responses are validated`() {
        var status = 401
        var body = "credentials must never appear in exception details"
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.responseHeaders.add("Location", "http://untrusted.invalid/")
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val client = StaRestClient(URI("http://127.0.0.1:${server.address.port}/v2.0"), mapper)
            assertThrows(StaAuthenticationException::class.java) { client.observations(19, null) }
            status = 403
            assertThrows(StaAuthenticationException::class.java) { client.observations(19, null) }
            status = 302
            assertEquals("STA observation request returned HTTP 302", assertThrows(IOException::class.java) { client.observations(19, null) }.message)
            status = 200
            body = "{}"
            assertThrows(IOException::class.java) { client.observations(19, null) }
            body = "{\"value\":[4]}"
            assertThrows(IOException::class.java) { client.observations(19, null) }
            body = "malformed response"
            assertEquals("STA observation response is invalid JSON", assertThrows(IOException::class.java) { client.observations(19, null) }.message)
            body = "{\"value\":[]}"
            assertTrue(client.observations(19, null).isEmpty())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `credentials require safe transport and IDs cannot alter the URL`() {
        val client = StaRestClient(URI("http://example.invalid/v2.0"), mapper, "user", "pass")
        assertThrows(StaAuthenticationException::class.java) { client.observations(19, null) }
        assertThrows(IllegalArgumentException::class.java) { client.observations(-1, null) }
        assertThrows(IllegalArgumentException::class.java) { client.observations(19, -1) }
        assertThrows(IllegalArgumentException::class.java) {
            StaRestClient(URI("https://user:pass@example.invalid/v2.0"), mapper)
        }
        assertThrows(IllegalArgumentException::class.java) {
            StaRestClient(URI("https://example.invalid/v2.0?redirect=bad"), mapper)
        }
    }
}
