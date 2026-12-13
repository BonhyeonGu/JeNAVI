package jenavi.sta

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpServer
import jenavi.Ontology
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.net.InetSocketAddress
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

class StaRoomReadingsControllerTest {
    @Test
    fun `malformed and noncanonical source IRIs fail before configuring an upstream`() = withController("") { http ->
        val invalid = listOf(
            "http://other.invalid:49711/FROST-Server/v2.0/Things(98)",
            "$FROST_CANONICAL_BASE/Things(98)/Datastreams",
            "$FROST_CANONICAL_BASE/Things(98)?\$expand=Datastreams",
            "$FROST_CANONICAL_BASE/Things(98)#fragment",
            "$FROST_CANONICAL_BASE/Things(text)",
            "$FROST_CANONICAL_BASE/Things(1.5)",
            "$FROST_CANONICAL_BASE/things(98)",
            "$FROST_CANONICAL_BASE/Things(-1)",
            "$FROST_CANONICAL_BASE/Things(9223372036854775808)",
            "$FROST_CANONICAL_BASE/Tasks(98)",
        )
        for (iri in invalid) {
            http.perform(get("/api/sta2/source").param("uri", iri))
                .andExpect(status().isBadRequest)
                .andExpect(jsonPath("$.message").value("Expected a canonical FROST entity IRI"))
        }
        http.perform(get("/api/sta2/source"))
            .andExpect(status().isBadRequest)
        http.perform(get("/api/sta2/source").param("uri", "$FROST_CANONICAL_BASE/Things(98)"))
            .andExpect(status().isServiceUnavailable)
            .andExpect(jsonPath("$.message").value("STA source is not configured"))
    }

    @Test
    fun `source sends one authenticated GET to the configured base and returns the original JSON`() {
        val sourceJson = """
            {
              "id": 98,
              "name": "SMARTCITYLAB_LIGHT1",
              "description": "모니터룸1 조명",
              "Datastreams@navigationLink": "$FROST_CANONICAL_BASE/Things(98)/Datastreams"
            }
        """.trimIndent()
        val upstreamStatus = AtomicInteger(200)
        data class Request(val method: String, val uri: String, val accept: String?, val authorization: String?)
        val requests = Collections.synchronizedList(mutableListOf<Request>())
        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        upstream.createContext("/") { exchange ->
            requests.add(Request(exchange.requestMethod, exchange.requestURI.toString(),
                exchange.requestHeaders.getFirst("Accept"), exchange.requestHeaders.getFirst("Authorization")))
            val code = upstreamStatus.get()
            val upstreamBody = when {
                code != 200 -> "private upstream details"
                exchange.requestURI.path.endsWith("/Things(99)") -> "$sourceJson private upstream details"
                else -> sourceJson
            }.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            if (code == 302) exchange.responseHeaders.set("Location", "/other")
            exchange.sendResponseHeaders(code, upstreamBody.size.toLong())
            exchange.responseBody.use { it.write(upstreamBody) }
        }
        upstream.start()
        try {
            withController("http://127.0.0.1:${upstream.address.port}/stub/v2.0/") { http ->
                val request = get("/api/sta2/source").param("uri", "$FROST_CANONICAL_BASE/Things(98)")
                http.perform(request)
                    .andExpect(status().isOk)
                    .andExpect(content().contentType("application/json"))
                    .andExpect(content().bytes(sourceJson.toByteArray(Charsets.UTF_8)))
                val first = Request("GET", "/stub/v2.0/Things(98)", "application/json", "Basic ZGVtbzpmaXh0dXJl")
                assertEquals(listOf(first), requests.toList())

                upstreamStatus.set(404)
                http.perform(request)
                    .andExpect(status().isNotFound)
                    .andExpect(jsonPath("$.message").value("FROST returned HTTP 404"))

                val badGatewayCodes = listOf(201, 302, 401, 403, 500)
                for (code in badGatewayCodes) {
                    upstreamStatus.set(code)
                    http.perform(request)
                        .andExpect(status().isBadGateway)
                        .andExpect(content().json("""{"message":"FROST returned HTTP $code"}""", true))
                }
                assertEquals(List(2 + badGatewayCodes.size) { first }, requests.toList())

                upstreamStatus.set(200)
                http.perform(get("/api/sta2/source").param("uri", "$FROST_CANONICAL_BASE/Things(99)"))
                    .andExpect(status().isBadGateway)
                    .andExpect(content().json("""{"message":"Could not read the FROST entity"}""", true))

                val collections = listOf("Things", "Datastreams", "Sensors", "ObservedProperties", "Observations",
                    "TaskingCapabilities", "Actuators", "Locations", "Features")
                for (collection in collections) {
                    http.perform(get("/api/sta2/source").param("uri", "$FROST_CANONICAL_BASE/$collection(0)"))
                        .andExpect(status().isOk)
                    assertEquals(first.copy(uri = "/stub/v2.0/$collection(0)"), requests.last())
                }
            }
        } finally {
            upstream.stop(0)
        }
    }

    @Test
    fun `source returns a FeatureType entity`() {
        val sourceJson = """{"id":1,"name":"Room","Features@navigationLink":"$FROST_CANONICAL_BASE/FeatureTypes(1)/Features"}"""
        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        upstream.createContext("/stub/v2.0/FeatureTypes(1)") { exchange ->
            if (exchange.requestMethod != "GET" || exchange.requestURI.toString() != "/stub/v2.0/FeatureTypes(1)") {
                exchange.sendResponseHeaders(400, -1)
                exchange.close()
            } else {
                val body = sourceJson.toByteArray(Charsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
        }
        upstream.start()
        try {
            withController("http://127.0.0.1:${upstream.address.port}/stub/v2.0/") { http ->
                http.perform(get("/api/sta2/source").param("uri", "$FROST_CANONICAL_BASE/FeatureTypes(1)"))
                    .andExpect(status().isOk)
                    .andExpect(content().contentType("application/json"))
                    .andExpect(content().string(sourceJson))
            }
        } finally {
            upstream.stop(0)
        }
    }

    private fun withController(base: String, run: (MockMvc) -> Unit) {
        val ontology = Ontology.createForStartup(false)
        val service = StaObservationService(ontology, jacksonObjectMapper(), base, "demo", "fixture",
            false, 15, "unused", startOnBoot = false)
        try {
            run(MockMvcBuilders.standaloneSetup(StaRoomReadingsController(service)).build())
        } finally {
            service.stop()
            ontology.ontologyModel.close()
        }
    }
}
