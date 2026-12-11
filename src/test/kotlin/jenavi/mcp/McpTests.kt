package jenavi.mcp

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpServer
import jenavi.Ontology
import jenavi.city.CityBuildingParts
import jenavi.city.CityService
import jenavi.spatial.ProximityOrigin
import jenavi.spatial.ProximityRequest
import jenavi.spatial.ProximityResponse
import jenavi.spatial.ProximityService
import jenavi.spatial.SurfacePage
import jenavi.spatial.SurfaceReference
import jenavi.spatial.SurfaceRequest
import jenavi.spatial.SurfaceService
import jenavi.sta.StaObservationService
import jenavi.sta.StaActuationRdf
import jenavi.sta.StaObservationRdf
import jenavi.sta.STA_TASK_BASE
import jenavi.v1.EntityItem
import jenavi.v1.EntityPage
import jenavi.v1.EntityService
import jenavi.v1.ObservationRequest
import jenavi.v1.ObservationResponse
import jenavi.v1.ObservationService
import jenavi.v1.ObservationAggregationRequest
import jenavi.v1.ObservationGroup
import jenavi.v1.ObservationThreshold
import jenavi.v1.TaskRequest
import jenavi.v1.RouteController
import jenavi.v1.TaskService
import org.apache.jena.query.Dataset
import org.apache.jena.query.DatasetFactory
import org.apache.jena.ontology.OntModelSpec
import org.apache.jena.rdf.model.ModelFactory
import org.apache.jena.system.Txn
import org.apache.jena.vocabulary.RDF
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.mock.web.MockHttpServletRequest
import java.net.InetSocketAddress
import java.util.concurrent.LinkedBlockingQueue

class McpTests {
    private val mapper = jacksonObjectMapper()
    private val entities = Mockito.mock(EntityService::class.java)
    private val observations = Mockito.mock(ObservationService::class.java)
    private val dataset = DatasetFactory.createTxnMem()
    private val sta = Mockito.mock(StaObservationService::class.java) { invocation ->
        if (invocation.method.name.startsWith("readCombinedDataset")) {
            val read = invocation.getArgument<(Dataset) -> Any>(0)
            Txn.calculateRead(dataset) { read(dataset) }
        } else Mockito.RETURNS_DEFAULTS.answer(invocation)
    }
    private val inspector = Mockito.mock(McpEntityInspector::class.java)
    private val proximity = Mockito.mock(ProximityService::class.java)
    private val surfaces = Mockito.mock(SurfaceService::class.java)
    private fun tools(enableSparql: Boolean = false, tasks: TaskService = Mockito.mock(TaskService::class.java)) = McpTools(mapper, entities, observations,
        Mockito.mock(RouteController::class.java), tasks,
        sta, inspector, proximity, surfaces, enableSparql)
    private val tools = tools(enableSparql = true)
    private val controller = McpController(mapper, tools)

    init {
        val cities = Mockito.mock(CityService::class.java)
        Mockito.`when`(entities.referenceCities).thenReturn(cities)
        Txn.executeWrite(dataset) {
            val model = dataset.getNamedModel("urn:jenavi:ontology")
            listOf("urn:room", "https://github.com/BonhyeonGu/resources/example#room",
                "https://github.com/BonhyeonGu/resources/example_pre#room-17").forEach { id ->
                model.createResource(id).addProperty(RDF.type, model.createResource(CityBuildingParts.BLDG + "Room"))
            }
            model.createResource("urn:test:co2")
                .addProperty(RDF.type, model.createResource(StaObservationRdf.NS + "ObservedProperty"))
                .addProperty(model.createProperty(StaObservationRdf.NS + "name"), "co2")
            dataset.defaultModel.add(model)
        }
    }

    @AfterEach
    fun closeDataset() = dataset.close()

    @Test
    fun `raw SPARQL is hidden and cannot be called in default mode`() {
        val defaults = McpController(mapper, tools())
        val list = mapper.valueToTree<JsonNode>(defaults.post(request("tools/list")).body).at("/result/tools")
        assertEquals(11, list.size())
        val view = list.single { it.path("name").asText() == "describe_entity" }.at("/inputSchema/properties/view")
        assertEquals("summary", view.path("default").asText())
        assertEquals(setOf("summary", "details", "properties"), view.path("enum").map { it.asText() }.toSet())
        assertFalse(list.any { it.path("name").asText() == "query_sparql" })
        assertFalse(list.any { it.path("name").asText() == "submit_task" })
        val hidden = defaults.post(request("tools/call", """{"name":"query_sparql","arguments":{"query":"ASK {}"}}"""))
        assertEquals("Unknown tool", mapper.valueToTree<JsonNode>(hidden.body).at("/error/message").asText())
    }

    @Test
    fun `legacy coordinates are removed only from complete JSON object strings`() {
        val malformed = """{"epsg5186":{}"""
        val trailing = """{"epsg5186":{}} {}"""
        val nested = """{"position":{"epsg5186":{}}}"""
        val array = """[{"epsg5186":{}}]"""
        val values = mapper.valueToTree<JsonNode>(mapOf(
            "epsg5186" to "ordinary object property",
            "payload" to listOf(
                mapOf("literal" to """{"epsg5186":{},"label":"Lab","position":{"epsg5186":{"easting":12}}}"""),
                """{"epsg5186":{}}""", malformed, trailing, nested, array, "epsg5186"
            )
        ))

        val filtered = filterLegacyCoordinates(values, mapper)

        assertEquals("ordinary object property", filtered.path("epsg5186").asText())
        assertEquals("""{"label":"Lab","position":{"epsg5186":{"easting":12}}}""", filtered.at("/payload/0/literal").asText())
        assertEquals(listOf("{}", malformed, trailing, nested, array, "epsg5186"),
            filtered.path("payload").drop(1).map { it.asText() })
    }

    @Test
    fun `command tool requires the command token over HTTPS and dispatches once`() {
        val model = ModelFactory.createOntologyModel(OntModelSpec.OWL_MEM)
        val gateway = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val received = LinkedBlockingQueue<JsonNode>()
        gateway.createContext("/api/tasks") { exchange ->
            received.add(mapper.readTree(exchange.requestBody))
            val bytes = """{"ok":true,"task":{"id":123,"status":"Running"}}""".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        gateway.start()
        try {
            model.createResource("$STA_TASK_BASE/TaskingCapabilities(7)")
                .addProperty(RDF.type, model.createResource(StaActuationRdf.NS + "TaskingCapability"))
            val token = "test-command-token-with-32-characters"
            val tasks = TaskService(Ontology(model), mapper, true, token,
                "http://127.0.0.1:${gateway.address.port}", "operator", "test", true)
            val commands = McpController(mapper, tools(tasks = tasks), allowRemote = true)

            fun remote(method: String, params: String, credential: String?, secure: Boolean) = request(method, params).apply {
                remoteAddr = "192.0.2.4"
                isSecure = secure
                credential?.let { addHeader("Authorization", "Bearer $it") }
            }
            fun names(credential: String?, secure: Boolean) = mapper.valueToTree<JsonNode>(
                commands.post(remote("tools/list", "{}", credential, secure)).body).at("/result/tools").map { it.path("name").asText() }
            assertFalse("submit_task" in names(null, true))
            assertFalse("submit_task" in names(token, false))
            val tool = mapper.valueToTree<JsonNode>(commands.post(remote("tools/list", "{}", token, true)).body)
                .at("/result/tools").single { it.path("name").asText() == "submit_task" }
            assertFalse(tool.at("/annotations/readOnlyHint").asBoolean(true))
            assertFalse(tool.at("/annotations/idempotentHint").asBoolean(true))

            fun submit(credential: String?, secure: Boolean): JsonNode = mapper.valueToTree<JsonNode>(commands.post(remote("tools/call",
                """{"name":"submit_task","arguments":{"capability":"sta:TaskingCapabilities(7)","parameters":{"power":"on"}}}""",
                credential, secure)).body)
            assertEquals("Unknown tool", submit(null, true).at("/error/message").asText())
            assertEquals("Unknown tool", submit(token, false).at("/error/message").asText())
            assertTrue(received.isEmpty())

            val accepted = submit(token, true).at("/result/structuredContent")
            assertEquals(123L, accepted.path("taskId").longValue())
            val body = received.single()
            assertEquals(7L, body.path("tasking_capability_id").longValue())
            assertEquals("on", body.at("/parameters/power").asText())

            // Without a configured command token, commands are open to plain HTTP callers (demo mode).
            val open = McpController(mapper, tools(tasks = TaskService(Ontology(model), mapper, true, "",
                "http://127.0.0.1:${gateway.address.port}", "operator", "test", true)), allowRemote = true)
            val openCall = mapper.valueToTree<JsonNode>(open.post(remote("tools/call",
                """{"name":"submit_task","arguments":{"capability":"sta:TaskingCapabilities(7)","parameters":{"power":"off"}}}""",
                null, false)).body)
            assertEquals(123L, openCall.at("/result/structuredContent/taskId").longValue())
            assertEquals("off", received.last().at("/parameters/power").asText())
        } finally {
            gateway.stop(0)
            model.close()
        }
    }

    @Test
    fun `MCP read token and command token grant separate permissions`() {
        val readToken = "jenavi-read-token-at-least-32-characters"
        val commandToken = "jenavi-command-token-at-least-32-chars"
        val tasks = Mockito.mock(TaskService::class.java)
        Mockito.`when`(tasks.isCommandToken(Mockito.anyString())).thenAnswer { it.getArgument<String>(0) == commandToken }
        val protected = McpController(mapper, tools(tasks = tasks), readToken)
        fun list(credential: String) = protected.post(request("tools/list").apply { addHeader("Authorization", "Bearer $credential") })
        fun names(credential: String) = mapper.valueToTree<JsonNode>(list(credential).body).at("/result/tools").map { it.path("name").asText() }
        assertFalse("submit_task" in names(readToken))
        assertTrue("submit_task" in names(commandToken))
        assertEquals(401, list("wrong-token-wrong-token-wrong-token").statusCode.value())

        val call = request("tools/call", """{"name":"submit_task","arguments":{"capability":"sta:TaskingCapabilities(7)","parameters":{}}}""")
            .apply { addHeader("Authorization", "Bearer $readToken") }
        assertEquals("Unknown tool", mapper.valueToTree<JsonNode>(protected.post(call).body).at("/error/message").asText())
        Mockito.verify(tasks, Mockito.never()).submit(Mockito.any() ?: TaskRequest(0, mapper.createObjectNode()))
        // The command token is refused over plain HTTP from another host, even with remote access allowed.
        val demo = McpController(mapper, tools(tasks = tasks), readToken, allowRemote = true)
        val insecure = request("tools/list").apply { remoteAddr = "192.0.2.4"; addHeader("Authorization", "Bearer $commandToken") }
        assertEquals(401, demo.post(insecure).statusCode.value())
    }

    @Test
    fun `series tool switches to assessment mode when a threshold is supplied`() {
        val threshold = ObservationThreshold("gt", 1000.0, "ppm", "test policy")
        val request = ObservationRequest(mode = "assessment", metric = "co2", lookbackSeconds = 600, maxAgeSeconds = 900, threshold = threshold)
        Mockito.`when`(observations.query(request)).thenReturn(ObservationResponse("assessment", "2026-11-19T00:10:00Z",
            "2026-11-19T00:00:00Z", "2026-11-19T00:10:00Z", 900, null, "connected", 0, 0, false, 0, 0, 0, emptyList(), emptyList()))
        val result = toolResult("get_observation_series", mapOf("metric" to "co2", "lookbackSeconds" to 600, "maxAgeSeconds" to 900,
            "threshold" to mapOf("operator" to "gt", "value" to 1000.0, "unit" to "ppm", "source" to "test policy")))
        assertEquals("assessment", result.at("/structuredContent/mode").asText())
    }

    @Test
    fun `aggregate tool nests buckets and expands group aliases for the shared service`() {
        val room = "https://github.com/BonhyeonGu/resources/example#room"
        val request = ObservationRequest(mode = "aggregate", metric = "co2", lookbackSeconds = 900,
            aggregation = ObservationAggregationRequest(300, listOf(ObservationGroup(space = room))))
        Mockito.`when`(observations.query(request)).thenReturn(ObservationResponse("aggregate", "2026-11-19T00:15:00Z",
            "2026-11-19T00:00:00Z", "2026-11-19T00:15:00Z", 300, null, "connected", 0, 0, false, 0, 0, 0, emptyList(), emptyList()))
        val result = toolResult("aggregate_observations", mapOf("metric" to "co2", "lookbackSeconds" to 900,
            "bucketSeconds" to 300, "groups" to listOf(mapOf("space" to "citygml:example#room"))))
        val hint = result.at("/structuredContent/reuseHint")
        assertEquals("aggregate_observations", hint.path("tool").asText())
        assertEquals("citygml:example#room", hint.at("/arguments/groups/0/space").asText())
        assertFalse(hint.path("arguments").has("mode"))
        val missingMetric = toolResult("rank_observations", mapOf("lookbackSeconds" to 300))
        assertTrue(missingMetric.path("isError").asBoolean())
    }

    @Test
    fun `SPARQL accepts compact vocabulary names shown in results`() {
        val located = "https://paper.9bon.org/ontologies/citylink/1.0#locatedInCityObject"
        Txn.executeWrite(dataset) {
            val model = dataset.defaultModel
            model.createResource("urn:light").addProperty(model.createProperty(located), model.createResource("urn:room"))
        }
        val result = toolResult("query_sparql", mapOf("query" to "SELECT ?p WHERE { <urn:light> ?p citylink:x . } ")).path("isError")
        assertFalse(result.asBoolean())
        val bound = toolResult("query_sparql", mapOf("query" to
            "PREFIX citylink: <https://paper.9bon.org/ontologies/citylink/1.0#> SELECT ?room ?p WHERE { <urn:light> citylink:locatedInCityObject ?room ; ?p ?room }"))
            .path("structuredContent")
        assertEquals("urn:room", bound.at("/bindings/0/room/value").asText())
        assertEquals("citylink:locatedInCityObject", bound.at("/bindings/0/p/value").asText())
        // Entity prefixes stay undeclared: `#` would start a comment, and `sta:` means the vocabulary in the ontology files.
        for (prefix in listOf("citygml", "indoorgml", "sta")) {
            assertTrue(toolResult("query_sparql", mapOf("query" to "SELECT ?s WHERE { ?s ?p $prefix:x }")).path("isError").asBoolean(), prefix)
        }
    }

    @Test
    fun `nearby expands the origin alias and compacts returned geometry IDs`() {
        val room = "https://github.com/BonhyeonGu/resources/example#room"
        val geometry = "https://github.com/BonhyeonGu/resources/example#geometry"
        val request = ProximityRequest(originId = room, targetType = "window")
        Mockito.`when`(proximity.nearby(request)).thenReturn(ProximityResponse(
            status = "ok", targetType = "window", building = null, dimensions = 2,
            origin = ProximityOrigin(room, listOf(374420.0, 283070.0), listOf(geometry)),
            items = emptyList(), candidateCount = 0, excludedCount = 0, truncated = false, warnings = emptyList()))
        val response = toolResult("find_nearby", mapOf("originId" to "citygml:example#room", "targetType" to "window"))
        assertEquals("citygml:example#room", response.at("/structuredContent/origin/id").asText())
        assertEquals("citygml:example#geometry", response.at("/structuredContent/origin/sourceIds/0").asText())
    }

    @Test
    fun `surface tool accepts a compact entity ID and returns compact references`() {
        val room = "https://github.com/BonhyeonGu/resources/example#room"
        val geometry = "https://github.com/BonhyeonGu/resources/example#geometry"
        Mockito.`when`(surfaces.list(SurfaceRequest(entityId = room))).thenReturn(
            SurfacePage(null, null, listOf(SurfaceReference(geometry, room)), null, entityId = room))
        val response = toolResult("list_surfaces", mapOf("entityId" to "citygml:example#room"))
        val page = response.path("structuredContent")
        assertEquals("citygml:example#room", page.path("entityId").asText())
        assertEquals("citygml:example#geometry", page.at("/items/0/id").asText())
        assertEquals("citygml:example#room", page.at("/items/0/sourceId").asText())
    }

    @Test
    fun `negotiates lists and calls only read tools`() {
        val initialize = controller.post(request("initialize", """{"protocolVersion":"2025-06-18"}"""))
        val server = mapper.valueToTree<JsonNode>(initialize.body).path("result")
        assertEquals("2025-06-18", server.path("protocolVersion").asText())
        assertTrue(server.path("instructions").asText().contains("/api/openapi.json"))
        val notification = request().apply {
            setContent("""{"jsonrpc":"2.0","method":"notifications/initialized"}""".toByteArray())
        }
        assertEquals(202, controller.post(notification).statusCode.value())
        val list = mapper.valueToTree<JsonNode>(controller.post(request("tools/list")).body)
        val advertised = list.at("/result/tools")
        assertEquals(setOf("find_entities", "describe_entity", "query_sparql", "get_latest_observations", "rank_observations", "get_observation_series", "aggregate_observations", "find_nearby", "list_surfaces", "plan_route", "list_room_actuators", "get_task_status"),
            advertised.map { it.path("name").asText() }.toSet())
        assertTrue(advertised.all { it.at("/annotations/readOnlyHint").asBoolean() })
        val room = "https://example.invalid/model#room-17"
        Mockito.`when`(entities.search(q = "관제실", type = "space"))
            .thenReturn(EntityPage(listOf(EntityItem(room, "관제실", listOf("space"))), 1, 50, 0, false))
        val call = request("tools/call", """{"name":"find_entities","arguments":{"q":"관제실","type":"space"}}""")
        val body = mapper.valueToTree<JsonNode>(controller.post(call).body)
        assertEquals(7, body.path("id").asInt())
        assertEquals(1, body.at("/result/structuredContent/total").asInt(-1))
        val item = body.at("/result/structuredContent/items/0")
        assertEquals(room, item.path("id").asText())
        assertEquals("describe_entity", item.at("/describe/tool").asText())
        assertEquals(room, item.at("/describe/arguments/id").asText())
        assertEquals("text", body.at("/result/content/0/type").asText())
        Mockito.verify(entities).search(q = "관제실", type = "space")
    }

    @Test
    fun `describes entity IDs and returns typed SPARQL bindings from joined graphs`() {
        Mockito.`when`(inspector.describe("urn:room", 30)).thenReturn(mapOf("id" to "urn:room", "found" to true))
        val described = toolResult("describe_entity", mapOf("id" to "urn:room", "view" to "details"))
        assertEquals("urn:room", described.at("/structuredContent/id").asText())
        assertTrue(described.at("/structuredContent/found").asBoolean())

        Txn.executeWrite(dataset) {
            val live = dataset.getNamedModel("urn:jenavi:ontology")
            live.createResource("urn:room").addProperty(live.createProperty("urn:stream"), live.createResource("urn:sensor"))
            val archive = dataset.getNamedModel("urn:jenavi:archive")
            archive.createResource("urn:read:1").addProperty(archive.createProperty("urn:stream"), archive.createResource("urn:sensor"))
                .addLiteral(archive.createProperty("urn:reading"), 42)
            archive.createResource("urn:read:2").addProperty(archive.createProperty("urn:stream"), archive.createResource("urn:sensor"))
                .addLiteral(archive.createProperty("urn:reading"), 50)
        }
        val query = """SELECT ?observation ?value WHERE {
            GRAPH <urn:jenavi:ontology> { <urn:room> <urn:stream> ?stream }
            GRAPH <urn:jenavi:archive> { ?observation <urn:stream> ?stream ; <urn:reading> ?value }
        } ORDER BY ?value""".trimIndent()
        val result = toolResult("query_sparql", mapOf("query" to query, "maxRows" to 1)).path("structuredContent")
        assertTrue(result.path("truncated").asBoolean())
        assertEquals("urn:read:1", result.at("/bindings/0/observation/value").asText())
        assertEquals("uri", result.at("/bindings/0/observation/type").asText())
        assertEquals("42", result.at("/bindings/0/value/value").asText())
        assertTrue(result.at("/bindings/0/value/datatype").asText().startsWith("http://www.w3.org/2001/XMLSchema#"))
        val ask = toolResult("query_sparql", mapOf("query" to "ASK { GRAPH <urn:jenavi:ontology> { <urn:room> <urn:stream> ?stream } }")).path("structuredContent")
        assertTrue(ask.path("value").asBoolean())
    }

    @Test
    fun `uses short identifiers in discovery inspection and SPARQL bindings`() {
        val room = "https://github.com/BonhyeonGu/resources/example_pre#room-17"
        val alias = "citygml:example_pre#room-17"
        Mockito.`when`(entities.search(q = "Example room", type = "space"))
            .thenReturn(EntityPage(listOf(EntityItem(room, "Example room", listOf("space"), sources = listOf(room))), 1, 50, 0, false))
        Mockito.`when`(inspector.describe(room, 30)).thenReturn(mapOf("id" to room, "found" to true))
        val found = toolResult("find_entities", mapOf("q" to "Example room", "type" to "space"))
            .at("/structuredContent/items/0")
        assertEquals(alias, found.path("id").asText())
        assertEquals(alias, found.at("/sources/0").asText())
        assertEquals(alias, found.at("/describe/arguments/id").asText())
        val described = toolResult("describe_entity", mapOf("id" to alias, "view" to "details")).path("structuredContent")
        assertEquals(alias, described.path("id").asText())
        assertTrue(described.path("found").asBoolean())
        assertEquals(room, toolResult("describe_entity", mapOf("id" to alias, "view" to "details", "includeIris" to true))
            .at("/structuredContent/id").asText())

        Txn.executeWrite(dataset) {
            val model = dataset.defaultModel
            model.createResource(room).addProperty(model.createProperty("urn:measure"), "64.61")
        }
        val args = mapOf("query" to "SELECT ?room ?area WHERE { ?room <urn:measure> ?area }",
            "bindings" to listOf(mapOf("variable" to "?room", "id" to alias)))
        val bound = toolResult("query_sparql", args).path("structuredContent")
        assertEquals(alias, bound.at("/bindings/0/room/value").asText())
        assertEquals("64.61", bound.at("/bindings/0/area/value").asText())
        assertEquals(room, toolResult("query_sparql", args + ("includeIris" to true))
            .at("/structuredContent/bindings/0/room/value").asText())
    }

    @Test
    fun `SPARQL tool bounds values and rejects updates external graphs and SERVICE`() {
        for (query in listOf("CLEAR ALL", "CONSTRUCT { ?s ?p ?o } WHERE { ?s ?p ?o }",
            "SELECT ?s FROM <https://example.invalid/data> WHERE { ?s ?p ?o }",
            "SELECT ?s WHERE { SERVICE <https://example.invalid/sparql> { ?s ?p ?o } }")) {
            assertTrue(toolResult("query_sparql", mapOf("query" to query)).path("isError").asBoolean(), query)
        }
        val result = toolResult("query_sparql", mapOf("query" to "SELECT ?value WHERE { BIND(\"${"a".repeat(500)}\"@en AS ?value) }",
            "maxValueChars" to 256)).path("structuredContent")
        assertTrue(result.path("valuesTruncated").asBoolean())
        assertEquals(256, result.at("/bindings/0/value/value").asText().length)
        assertEquals("en", result.at("/bindings/0/value/language").asText())
    }

    @Test
    fun `rejects malformed requests and arguments before invoking data access`() {
        val invalid = request("tools/call", """{"name":"find_entities","arguments":{"limit":"5"}}""")
        val body = mapper.valueToTree<JsonNode>(controller.post(invalid).body)
        assertTrue(body.at("/result/isError").asBoolean())
        Mockito.verifyNoInteractions(entities)
        val batch = request().apply { setContent("[]".toByteArray()) }
        assertEquals(400, controller.post(batch).statusCode.value())
        val trailing = request().apply { setContent("""{"jsonrpc":"2.0","id":7,"method":"ping"}{}""".toByteArray()) }
        assertEquals(400, controller.post(trailing).statusCode.value())
        val large = request().apply { setContent(ByteArray(32 * 1024 + 1)) }
        assertEquals(413, controller.post(large).statusCode.value())
        val old = request().apply { removeHeader("MCP-Protocol-Version"); addHeader("MCP-Protocol-Version", "old") }
        assertEquals(400, controller.post(old).statusCode.value())
    }

    @Test
    fun `protects the endpoint by origin host transport and bearer token`() {
        assertEquals(405, controller.noStream(request()).statusCode.value())
        val browser = request().apply { addHeader("Origin", "https://example.test") }
        assertEquals(403, controller.post(browser).statusCode.value())
        assertEquals(403, controller.noStream(browser).statusCode.value())
        val wrongHost = request().apply { serverName = "example.test" }
        assertEquals(403, controller.post(wrongHost).statusCode.value())
        val remote = request().apply { remoteAddr = "192.0.2.1" }
        assertEquals(403, controller.post(remote).statusCode.value())
        val token = "jenavi-test-token-at-least-32-characters"
        val protected = McpController(mapper, tools, token)
        assertEquals(401, protected.post(request()).statusCode.value())
        remote.addHeader("Authorization", "Bearer $token")
        assertEquals(403, protected.post(remote).statusCode.value())
        remote.isSecure = true
        assertEquals(200, protected.post(remote).statusCode.value())
    }

    @Test
    fun `demo mode accepts direct HTTP connections from other devices`() {
        val demo = McpController(mapper, tools, allowRemote = true)
        val request = request().apply {
            serverName = "192.0.2.2"
            remoteAddr = "192.0.2.1"
        }
        assertEquals(200, demo.post(request).statusCode.value())
    }

    @Test
    fun `observation hints replay fixed intervals without freezing default times`() {
        val from = "2026-11-18T15:00:00Z"
        val to = "2026-11-18T15:15:00Z"
        val base = ObservationRequest(mode = "series", space = "urn:room", metric = "co2")
        val response = ObservationResponse("series", to, from, to, 300, null, "connected",
            0, 0, false, 0, 0, 0, emptyList(), emptyList(), "unverified")
        Mockito.`when`(observations.query(base)).thenReturn(response)
        Mockito.`when`(observations.query(base.copy(from = "2026-11-19T00:00:00+09:00", to = to))).thenReturn(response)
        Mockito.`when`(observations.query(base.copy(from = from, to = to))).thenReturn(response)

        val fixed = """{"space":"urn:room","metric":"co2","from":"2026-11-19T00:00:00+09:00","to":"$to"}"""
        val result = mapper.valueToTree<JsonNode>(controller.post(request("tools/call",
            """{"name":"get_observation_series","arguments":$fixed}""")).body).path("result")
        val data = result.path("structuredContent")
        assertEquals(mapper.writeValueAsString(data), result.at("/content/0/text").asText())
        val hint = data.path("reuseHint")
        assertEquals("get_observation_series", hint.path("tool").asText())
        assertEquals(from, hint.at("/arguments/from").asText())
        assertEquals(to, hint.at("/arguments/to").asText())
        assertEquals(mapper.writeValueAsString(data),
            mapper.writeValueAsString(tools.call(hint.path("tool").asText(), hint.path("arguments"))))

        val defaults = tools.call("get_observation_series", mapper.readTree("""{"space":"urn:room","metric":"co2"}""")) as JsonNode
        assertFalse(defaults.at("/reuseHint/arguments").has("from"))
        assertFalse(defaults.at("/reuseHint/arguments").has("to"))
        assertTrue(Mockito.mockingDetails(entities).invocations.none { it.method.name == "search" })
    }

    @Test
    fun `observation hints refresh relative windows but pin pagination bounds`() {
        val from = "2026-11-19T00:00:00Z"
        val to = "2026-11-19T20:00:00Z"
        val next = "2026-11-19T16:40:00Z"
        val request = ObservationRequest(mode = "series", lookbackSeconds = 72000)
        Mockito.`when`(observations.query(request)).thenReturn(ObservationResponse("series", to, from, to,
            300, null, "connected", 0, 0, false, 0, 0, 0, emptyList(), emptyList(), nextFrom = next))
        val hint = toolResult("get_observation_series", mapOf("lookbackSeconds" to 72000))
            .at("/structuredContent/reuseHint")
        assertEquals(72000, hint.at("/arguments/lookbackSeconds").asInt())
        assertFalse(hint.path("arguments").has("from"))
        assertFalse(hint.path("nextArguments").has("lookbackSeconds"))
        assertEquals(from, hint.at("/nextArguments/from").asText())
        assertEquals(to, hint.at("/nextArguments/to").asText())
        assertEquals(next, hint.at("/nextArguments/pageFrom").asText())
    }

    private fun toolResult(name: String, args: Map<String, Any>): JsonNode {
        val params = mapper.writeValueAsString(mapOf("name" to name, "arguments" to args))
        return mapper.valueToTree<JsonNode>(controller.post(request("tools/call", params)).body).path("result")
    }

    private fun request(method: String = "ping", params: String = "{}") = MockHttpServletRequest().apply {
        addHeader("MCP-Protocol-Version", "2025-11-25")
        setContent("""{"jsonrpc":"2.0","id":7,"method":"$method","params":$params}""".toByteArray())
    }
}
