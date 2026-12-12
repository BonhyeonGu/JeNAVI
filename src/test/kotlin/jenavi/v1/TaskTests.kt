package jenavi.v1

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpServer
import jenavi.Ontology
import jenavi.sta.StaActuationRdf
import jenavi.sta.StaObservationService
import jenavi.sta.STA_TASK_BASE
import org.apache.jena.ontology.OntModelSpec
import org.apache.jena.rdf.model.ModelFactory
import org.apache.jena.vocabulary.RDF
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.server.ResponseStatusException
import java.net.InetSocketAddress

class TaskTests {
    private val mapper = jacksonObjectMapper()
    private val token = "command-secret-at-least-32-characters"
    private val command = TaskRequest(7, mapper.readTree("""{"power":"on"}"""))

    @Test
    fun `dispatch uses console contract and rejects unsafe transport before sending`() {
        var count = 0
        var code = 200
        var response = """{"ok":true,"task":{"id":123,"status":"Running"},"dispatch":{"secret":"must-not-leak"}}"""
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/tasks") { exchange ->
            count++
            assertEquals("POST", exchange.requestMethod)
            assertTrue(exchange.requestHeaders.getFirst("Authorization").startsWith("Basic "))
            val body = mapper.readTree(exchange.requestBody)
            assertEquals(7, body.path("tasking_capability_id").asInt())
            assertEquals("on", body.path("parameters").path("power").asText())
            val bytes = response.toByteArray()
            exchange.sendResponseHeaders(code, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            assertThrows(ResponseStatusException::class.java) { PlaneTaskClient(base, "admin", "secret", false, mapper) }
            assertThrows(ResponseStatusException::class.java) { PlaneTaskClient("https://user:secret@example.org", "admin", "secret", false, mapper) }
            assertEquals(0, count)
            val client = PlaneTaskClient(base, "admin", "secret", true, mapper)
            val accepted = client.submit(command)
            assertEquals(123L, accepted.taskId)
            assertEquals("Running", accepted.status)
            assertFalse(mapper.writeValueAsString(accepted).contains("must-not-leak"))
            code = 422
            assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException::class.java) { client.submit(command) }.statusCode)
            code = 500
            val error = assertThrows(ResponseStatusException::class.java) { client.submit(command) }
            assertTrue(error.reason!!.contains("unknown"))
            assertFalse(error.reason!!.contains("must-not-leak"))
            assertEquals(3, count)
            code = 200
            response = "invalid"
            assertThrows(ResponseStatusException::class.java) { client.submit(command) }
            assertEquals(4, count)
            code = 404
            val missing = assertThrows(ResponseStatusException::class.java) { client.submit(command) }
            assertEquals(HttpStatus.NOT_FOUND, missing.statusCode)
            assertEquals("Capability no longer exists at Plane", missing.reason)
            assertEquals(5, count)
        } finally { server.stop(0) }
    }

    @Test
    fun `disabled command API returns its reason to the UI`() {
        val model = ModelFactory.createOntologyModel(OntModelSpec.OWL_MEM)
        try {
            val controller = TaskController(TaskService(Ontology(model), mapper))
            MockMvcBuilders.standaloneSetup(controller).build()
                .perform(post("/api/v1/tasks").contentType("application/json").content(mapper.writeValueAsBytes(command)))
                .andExpect(status().isServiceUnavailable)
                .andExpect(jsonPath("$.message").value("Command API is not configured"))
        } finally { model.close() }
    }

    @Test
    fun `controller fails closed authenticates and validates known capability`() {
        val model = ModelFactory.createOntologyModel(OntModelSpec.OWL_MEM)
        try {
            val ontology = Ontology(model)
            val servlet = MockHttpServletRequest().apply { remoteAddr = "127.0.0.1" }
            assertEquals(HttpStatus.SERVICE_UNAVAILABLE, assertThrows(ResponseStatusException::class.java) {
                TaskController(TaskService(ontology, mapper)).submit(null, command, servlet)
            }.statusCode)
            val controller = TaskController(TaskService(ontology, mapper, true, token))
            assertEquals(HttpStatus.UNAUTHORIZED, assertThrows(ResponseStatusException::class.java) {
                controller.submit("Bearer wrong", command, servlet)
            }.statusCode)
            servlet.remoteAddr = "192.0.2.1"
            assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException::class.java) {
                controller.submit("Bearer $token", command, servlet)
            }.statusCode)
            servlet.remoteAddr = "127.0.0.1"
            assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException::class.java) {
                controller.submit("Bearer $token", command.copy(parameters = mapper.readTree("[]")), servlet)
            }.statusCode)
            assertEquals(HttpStatus.NOT_FOUND, assertThrows(ResponseStatusException::class.java) {
                controller.submit("Bearer $token", command, servlet)
            }.statusCode)
            model.createResource("$STA_TASK_BASE/TaskingCapabilities(7)")
                .addProperty(RDF.type, model.createResource(StaActuationRdf.NS + "TaskingCapability"))
                .addLiteral(model.createProperty(StaActuationRdf.NS + "id"), 7L)
            assertEquals(HttpStatus.SERVICE_UNAVAILABLE, assertThrows(ResponseStatusException::class.java) {
                controller.submit("Bearer $token", command, servlet)
            }.statusCode)
            // With no token configured, a remote plain-HTTP caller passes the gates and reaches the unconfigured gateway.
            servlet.remoteAddr = "192.0.2.1"
            assertEquals(HttpStatus.SERVICE_UNAVAILABLE, assertThrows(ResponseStatusException::class.java) {
                TaskController(TaskService(ontology, mapper, true, "")).submit(null, command, servlet)
            }.statusCode)
            assertEquals(HttpStatus.NOT_FOUND, assertThrows(ResponseStatusException::class.java) { controller.task(999) }.statusCode)
        } finally { model.close() }
    }

    @Test
    fun `unarchived task is read from STA until the poller archives it`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v2.0/Tasks(5)") { exchange ->
            val bytes = """{"id":5,"status":"Completed","creationTime":"2026-11-26T08:53:42Z","taskingParameters":{"power":"off"},
                "runLog":{"ok":true},"TaskingCapability":{"id":7}}""".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val model = ModelFactory.createOntologyModel(OntModelSpec.OWL_MEM)
        val sta = StaObservationService(Ontology(model), mapper, "http://127.0.0.1:${server.address.port}/v2.0", "", "",
            true, 15, "unused", startOnBoot = false)
        try {
            val tasks = TaskService(Ontology(model), mapper, sta = sta)
            val task = tasks.task(5)
            assertEquals(7L, task.capabilityId)
            assertEquals("completed", task.status)
            assertEquals("off", task.parameters?.path("power")?.asText())
            assertEquals(HttpStatus.NOT_FOUND, assertThrows(ResponseStatusException::class.java) { tasks.task(6) }.statusCode)
            server.stop(0)
            assertEquals(HttpStatus.BAD_GATEWAY, assertThrows(ResponseStatusException::class.java) { tasks.task(6) }.statusCode)
        } finally {
            sta.stop()
            server.stop(0)
            model.close()
        }
    }
}
