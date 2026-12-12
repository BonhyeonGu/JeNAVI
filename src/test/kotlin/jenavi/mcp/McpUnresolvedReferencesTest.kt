package jenavi.mcp

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import jenavi.Ontology
import jenavi.OntologyLoadSummary
import jenavi.WebController
import jenavi.city.CityBuildingParts
import jenavi.city.CityRepository
import jenavi.city.CityService
import jenavi.spatial.ProximityService
import jenavi.spatial.SurfaceService
import jenavi.spatial.SurfaceController
import jenavi.sta.StaCollectionStatus
import jenavi.sta.StaLatestObservation
import jenavi.sta.StaObservationRdf
import jenavi.sta.StaObservationService
import jenavi.v1.EntityService
import jenavi.v1.ObservationService
import jenavi.v1.RouteController
import jenavi.v1.TaskService
import org.apache.jena.ontology.OntModelSpec
import org.apache.jena.query.Dataset
import org.apache.jena.query.DatasetFactory
import org.apache.jena.rdf.model.ModelFactory
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.io.StringReader
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class McpUnresolvedReferencesTest {
    private val mapper = jacksonObjectMapper()
    private val datasetId = "SMARTCITY_LAB__RV2024__mod-IFC4x3"
    private val buildingName = "Smart City Lab"
    private val indoorId = "indoorgml:$datasetId/IF_$datasetId"
    private val cityModelId = "citygml:${datasetId}_pre"
    private val city = McpAliases.expand(cityModelId)
    private val room = "citygml:${datasetId}_pre#room"
    private val roomAlias = "indoorgml:$datasetId/C_room_10_29.7"
    private val thing = "sta:Things(101)"
    private val light = "sta:Things(104)"
    private val location = "sta:Locations(104)"
    private val legacyProperties = """{"epsg5186":{"easting":201234.5,"northing":598765.4},"site":"Lab"}"""
    private val stream = McpAliases.expand("sta:Datastreams(101)")
    private val now = Instant.parse("2026-11-21T00:00:00Z")
    private val model = ModelFactory.createOntologyModel(OntModelSpec.OWL_MEM).apply {
        read(StringReader("""
            @prefix ig: <${CityRepository.IGML}> .
            @prefix core: <${CityRepository.CITY_CORE}> .
            @prefix bldg: <${CityBuildingParts.BLDG}> .
            @prefix sta: <${StaObservationRdf.NS}> .
            @prefix link: <https://paper.9bon.org/ontologies/citylink/1.0#> .
            @prefix geo: <http://www.opengis.net/ont/geosparql#> .
            @prefix gml: <http://www.opengis.net/ont/gml#> .
            <${McpAliases.expand(indoorId)}> a ig:IndoorFeatures ;
                ig:name "$buildingName" ; ig:primalSpaceFeatures <urn:test:primal> .
            <urn:test:primal> ig:cellSpaceMember <urn:test:cell> .
            <urn:test:cell> a ig:CellSpace ; ig:name "모니터룸1" ;
                ig:externalReference <urn:test:external> .
            <urn:test:external> ig:uri <$city#room> .
            <$city> a core:CityModel ; core:CityModel.cityObjectMember <$city#building> .
            <$city#building> a bldg:Building ; geo:hasGeometry <$city#surface> .
            <$city#room> a bldg:Room .
            <$city#surface> a gml:MultiSurface ;
                geo:asWKT "<http://www.opengis.net/def/crs/EPSG/0/5186> MULTIPOLYGON (((200000 500000, 200010 500000, 200010 500010, 200000 500000)))" .
            <${McpAliases.expand(thing)}> a sta:Thing ; sta:name "Temperature sensor" ;
                link:locatedInCityObject <$city#room> .
            <$stream> a sta:Datastream ; sta:thing <${McpAliases.expand(thing)}> ;
                sta:observedProperty <urn:test:temperature> ;
                sta:resultType '{"name":"temperature","uom":{"symbol":"°C"}}' .
            <urn:test:temperature> a sta:ObservedProperty ; sta:name "Temperature" .
        """.trimIndent()), null, "TURTLE")
    }
    private val dataset = DatasetFactory.create(model.baseModel).apply {
        addNamedModel("urn:jenavi:ontology", model.baseModel)
    }
    private val sta = Mockito.mock(StaObservationService::class.java) { invocation ->
        when {
            invocation.method.name.startsWith("readCombinedDataset") ->
                invocation.getArgument<(Dataset) -> Any?>(0)(dataset)
            invocation.method.name.startsWith("historyStart") -> now.minusSeconds(3600)
            invocation.method.name == "collectionStatus" -> StaCollectionStatus(true, "connected")
            invocation.method.name == "latestObservations" -> mapOf(
                stream to StaLatestObservation(McpAliases.expand("sta:Observations(101)"),
                    mapper.readTree("20.0"), now.minusSeconds(10)))
            else -> Mockito.RETURNS_DEFAULTS.answer(invocation)
        }
    }
    private val ontology = Ontology(model)
    private val cities = CityService(CityRepository(ontology))
    private val observations = ObservationService(ontology, sta, cities, mapper).apply {
        clock = Clock.fixed(now, ZoneOffset.UTC)
    }
    private val controller = McpController(mapper, McpTools(mapper, EntityService(ontology, cities),
        observations, RouteController(cities), TaskService(ontology, mapper), sta,
        McpEntityInspector(sta), ProximityService(ontology, cities, mapper), SurfaceService(ontology, cities),
        enableSparql = true))

    @AfterEach
    fun closeDataset() = dataset.close()

    @Test
    fun `search reports the total when the offset is past the last opening`() {
        addOpenings()

        val page = payload("find_entities", mapOf("type" to "window", "building" to datasetId, "offset" to 100))

        assertEquals(12, page.path("total").asInt())
        assertTrue(page.path("items").isEmpty)
        assertNotEquals("empty", page.path("status").asText())
        val reason = page.path("reason").asText()
        assertTrue(reason.contains("offset", ignoreCase = true), reason)
        assertTrue(reason.contains("12"), reason)
    }

    @Test
    fun `room opening search explains missing IndoorGML links and points to nearby geometry`() {
        addOpenings()
        addRoomAlias()

        for ((type, linked, total) in listOf(Triple("window", 2, 12), Triple("door", 1, 2))) {
            val missed = payload("find_entities", mapOf("type" to type, "space" to roomAlias))
            assertEquals(0, missed.path("total").asInt(-1))
            assertNotEquals("empty", missed.path("status").asText())
            val hint = missed.path("hint").asText()
            for (text in listOf("IndoorGML", "$linked of $total", "find_nearby", "originId=$room", "targetType=$type")) {
                assertTrue(hint.contains(text), hint)
            }
            val linkedRoom = payload("find_entities", mapOf("type" to type, "space" to "$cityModelId#other-room"))
            assertEquals(linked, linkedRoom.path("total").asInt(-1))
            assertFalse(linkedRoom.has("hint"))
        }

        val nearby = payload("find_nearby", mapOf("originId" to room, "targetType" to "window", "limit" to 1))
        assertEquals("$cityModelId#window-3", nearby.at("/items/0/id").asText())
        assertEquals(0.45, nearby.at("/items/0/distanceMeters").asDouble(), 1e-8)

        val summary = payload("describe_entity", mapOf("id" to "$cityModelId#other-room"))
        assertEquals("$cityModelId#door-1", summary.at("/doors/0/id").asText())
        assertEquals(1, summary.path("doors").size())
        assertFalse(summary.has("windows"))
        val note = summary.path("openingNote").asText()
        for (text in listOf("IndoorGML", "find_nearby", "window", "unlinked door")) {
            assertTrue(note.contains(text), note)
        }
    }

    @Test
    fun `observation series without samples keeps its continuation`() {
        Mockito.doReturn(now.minusSeconds(62_000)).`when`(sta).historyStart()
        val archive = ModelFactory.createDefaultModel()
        archive.read(StringReader("""
            @prefix sta: <${StaObservationRdf.NS}> .
            <urn:test:later-sample> a sta:Observation ; sta:datastream <$stream> ; sta:result "21.0" ;
                sta:phenomenonTime [ sta:inXSDDateTime "${now.minusSeconds(10)}"^^<http://www.w3.org/2001/XMLSchema#dateTime> ] .
        """.trimIndent()), null, "TURTLE")
        dataset.addNamedModel("urn:jenavi:archive", archive)
        val arguments = mapOf("thing" to thing, "from" to now.minusSeconds(61_000).toString(), "to" to now.toString())

        val first = payload("get_observation_series", arguments)
        assertEquals(0, first.at("/items/0/sampleCount").asInt(-1))
        assertFalse(first.path("truncated").asBoolean())
        assertTrue(first.hasNonNull("nextFrom"))
        assertEquals(first.path("nextFrom"), first.at("/reuseHint/nextArguments/pageFrom"))
        assertNotEquals("empty", first.path("status").asText())

        val next = payload("get_observation_series", arguments + ("pageFrom" to first.path("nextFrom").asText()))
        assertEquals(1, next.at("/items/0/sampleCount").asInt(-1))
        assertEquals(21.0, next.at("/items/0/samples/0/value").asDouble())
        assertFalse(next.hasNonNull("nextFrom"))
    }

    @Test
    fun `noncanonical building identifier returns a normal unresolved reference with the dataset suggestion`() {
        val given = "citygml:$datasetId"
        val result = call("find_entities", mapOf("building" to given, "type" to "actuator"))
        val payload = result.path("structuredContent")
        assertFalse(result.path("isError").asBoolean())
        assertEquals(payload, mapper.readTree(result.at("/content/0/text").asText()))
        assertEquals("unresolved", payload.path("status").asText())
        val unresolved = payload.path("unresolved").single()
        assertEquals("building", unresolved.path("field").asText())
        assertEquals(given, unresolved.path("value").asText())
        assertEquals(datasetId, unresolved.path("suggestions").single().asText())
    }

    @Test
    fun `all canonical building forms resolve across search observations proximity surfaces and routes`() {
        for (building in listOf(datasetId, buildingName.lowercase(), cityModelId, indoorId)) {
            val scope = mapOf("building" to building)
            val discovered = payload("find_entities", scope + ("type" to "building"))
            assertEquals(cityModelId, discovered.at("/items/0/id").asText(), building)
            val latest = payload("get_latest_observations", scope)
            assertEquals(thing, latest.at("/items/0/thing").asText(), building)
            assertEquals(20.0, latest.at("/items/0/value").asDouble(), building)
            assertFalse(latest.has("status"), building)
            val nearby = payload("find_nearby", scope + mapOf("coordinates" to listOf(200000.0, 500000.0),
                "crs" to "EPSG:5186", "targetType" to "building"))
            assertEquals(cityModelId, nearby.at("/items/0/id").asText(), building)
            val surfaces = payload("list_surfaces", scope)
            assertEquals("$cityModelId#surface", surfaces.at("/items/0/id").asText(), building)
            val route = payload("plan_route", scope + mapOf("from" to room, "to" to room))
            assertEquals(0, route.at("/candidates/0/transitionCount").asInt(-1), building)
        }
    }

    @Test
    fun `unknown thing is an unresolved reference while a known thing can have an empty interval`() {
        val unknown = "sta:Things(102)"
        val latest = payload("get_latest_observations", mapOf("thing" to unknown))
        assertEquals("unresolved", latest.path("status").asText())
        assertEquals("thing", latest.at("/unresolved/0/field").asText())
        assertEquals(unknown, latest.at("/unresolved/0/value").asText())
        assertEquals(thing, latest.at("/unresolved/0/suggestions/0").asText())
        val series = payload("get_observation_series", mapOf("thing" to thing,
            "from" to now.minusSeconds(600).toString(), "to" to now.minusSeconds(300).toString()))
        assertEquals("empty", series.path("status").asText())
        assertTrue(series.path("reason").asText().isNotBlank())
        assertEquals(1, series.path("matchedFields").asInt())
        assertEquals(0, series.at("/items/0/sampleCount").asInt(-1))
    }

    @Test
    fun `room aliases match the same observations and aggregation groups as the CityGML room`() {
        addRoomAlias()
        val archive = ModelFactory.createDefaultModel()
        archive.read(StringReader("""
            @prefix sta: <${StaObservationRdf.NS}> .
            <urn:test:archived-observation> a sta:Observation ; sta:datastream <$stream> ; sta:result "20.0" ;
                sta:phenomenonTime [ sta:inXSDDateTime "${now.minusSeconds(10)}"^^<http://www.w3.org/2001/XMLSchema#dateTime> ] .
        """.trimIndent()), null, "TURTLE")
        dataset.addNamedModel("urn:jenavi:archive", archive)
        val interval = mapOf("metric" to "temperature", "lookbackSeconds" to 300)
        val series = payload("get_observation_series", interval + ("space" to room))
        for (alias in listOf(roomAlias, McpAliases.expand(roomAlias), "urn:test:cell")) {
            assertEquals(series, payload("get_observation_series", interval + ("space" to alias)), alias)
        }
        assertEquals(1, series.path("matchedFields").asInt())
        assertEquals(1, series.at("/items/0/sampleCount").asInt())
        for (tool in listOf("get_latest_observations", "rank_observations")) {
            val options = if (tool == "rank_observations") interval else mapOf("metric" to "temperature")
            val result = payload(tool, options + ("space" to room))
            assertEquals(thing, result.at("/items/0/thing").asText(), tool)
            assertEquals(result, payload(tool, options + ("space" to roomAlias)), tool)
        }
        val groupOptions = interval + ("groupBy" to "space")
        val ranking = payload("rank_observations", groupOptions + ("space" to room))
        assertEquals(room, ranking.at("/groups/0/space/id").asText())
        assertEquals(ranking, payload("rank_observations", groupOptions + ("space" to roomAlias)))

        fun aggregate(space: String) = payload("aggregate_observations", interval + mapOf(
            "space" to space, "groups" to listOf(mapOf("space" to space))))
        val aggregation = aggregate(room)
        assertEquals(1, aggregation.at("/aggregation/groups/0/fieldCount").asInt())
        assertEquals(room, aggregation.at("/aggregation/groups/0/group/space").asText())
        assertEquals(aggregation, aggregate(roomAlias))
    }

    @Test
    fun `room alias selects the same installed actuators as the CityGML room`() {
        addRoomAlias()
        addLight()
        val readings = StaObservationService(ontology, mapper, "", "", "", false, 1, "", startOnBoot = false)
        try {
            Mockito.doAnswer { invocation -> readings.roomReadings(invocation.getArgument<String>(0)) }
                .`when`(sta).roomReadings(Mockito.anyString())
            val result = payload("list_room_actuators", mapOf("space" to room))
            assertEquals(room, result.path("space").asText())
            assertEquals(light, result.at("/actuators/0/id").asText())
            assertEquals(result, payload("list_room_actuators", mapOf("space" to roomAlias)))
        } finally {
            readings.stop()
        }
    }

    @Test
    fun `room identifiers are interchangeable in search inspection routing and proximity`() {
        addRoomAlias()
        model.read(StringReader("""
            @prefix geo: <http://www.opengis.net/ont/geosparql#> .
            <$city#room> geo:hasGeometry <urn:test:room-geometry> .
            <urn:test:room-geometry> geo:asWKT "<http://www.opengis.net/def/crs/EPSG/0/5186> POINT (200001 500001)" .
        """.trimIndent()), null, "TURTLE")
        fun find(space: String) = payload("find_entities", mapOf("type" to "sensor", "space" to space))
        assertEquals(thing, find(roomAlias).at("/items/0/id").asText())
        assertEquals(find(room), find(roomAlias))
        for (view in listOf("summary", "details", "properties")) {
            fun describe(id: String) = payload("describe_entity", mapOf("id" to id, "view" to view))
            assertEquals(room, describe(roomAlias).path("id").asText(), view)
            assertEquals(describe(room), describe(roomAlias), view)
        }
        fun route(id: String) = payload("plan_route", mapOf("building" to datasetId, "from" to id, "to" to id))
        assertEquals(0, route(roomAlias).at("/candidates/0/transitionCount").asInt(-1))
        assertEquals(route(room), route(roomAlias))

        val building = "$cityModelId#building"
        fun nearby(id: String) = payload("find_nearby", mapOf("originId" to id, "targetIds" to listOf(building)))
        assertEquals(room, nearby(roomAlias).at("/origin/id").asText())
        assertEquals(building, nearby(roomAlias).at("/items/0/id").asText())
        assertEquals(nearby(room), nearby(roomAlias))
        val pair = payload("find_nearby", mapOf("originIds" to listOf(building), "targetIds" to listOf(roomAlias),
            "building" to datasetId))
        assertEquals(room, pair.at("/rows/0/target/id").asText())
    }

    @Test
    fun `unresolved room and thing names suggest canonical IDs`() {
        addRoomAlias()
        addLight()
        model.read(StringReader("""
            @prefix ig: <${CityRepository.IGML}> .
            @prefix bldg: <${CityBuildingParts.BLDG}> .
            <urn:test:primal> ig:cellSpaceMember <urn:test:other-monitor-cell> .
            <urn:test:other-monitor-cell> a ig:CellSpace ; ig:name "모니터룸10" ;
                ig:externalReference <urn:test:other-monitor-reference> .
            <urn:test:other-monitor-reference> ig:uri <$city#a> .
            <$city#a> a bldg:Room .
            <$city#b> a bldg:Room .
            <$city#c> a bldg:Room .
        """.trimIndent()), null, "TURTLE")
        for ((field, name, expected) in listOf(
            Triple("space", "모니터룸1", listOf(room, "$cityModelId#a")),
            Triple("space", "모니터 룸1", listOf(room, "$cityModelId#a")),
            Triple("thing", "ＳＭＡＲＴＣＩＴＹＬＡＢ_ｌｉｇｈｔ１", listOf(light)),
            Triple("building", "Smart City", listOf(datasetId)),
        )) {
            val result = payload("get_latest_observations", mapOf(field to name))
            val unresolved = result.path("unresolved").single()
            assertEquals("unresolved", result.path("status").asText(), field)
            assertEquals(field, unresolved.path("field").asText())
            assertEquals(name, unresolved.path("value").asText())
            val suggestions = unresolved.path("suggestions").map { it.asText() }
            assertEquals(expected, suggestions.take(expected.size), name)
            if (field == "space") {
                assertEquals(3, suggestions.size, name)
                assertTrue(suggestions.all { it.startsWith("$cityModelId#") }, name)
            } else assertTrue(suggestions.size <= 3, name)
        }
    }

    @Test
    fun `reports both unresolved fields from the same call`() {
        val latest = payload("get_latest_observations", mapOf("building" to "missing building",
            "thing" to "sta:Things(102)"))
        assertEquals("unresolved", latest.path("status").asText())
        assertEquals(mapOf("building" to "missing building", "thing" to "sta:Things(102)"),
            latest.path("unresolved").associate { it.path("field").asText() to it.path("value").asText() })
    }

    @Test
    fun `reports unresolved references in aggregation groups and route exclusions`() {
        val groups = listOf(mapOf("things" to listOf(thing, "sta:Things(102)")), mapOf("space" to "urn:no-room"))
        val aggregation = payload("aggregate_observations", mapOf("metric" to "Temperature",
            "lookbackSeconds" to 600, "groups" to groups))
        assertEquals("unresolved", aggregation.path("status").asText())
        assertEquals(mapOf("groups[0].things[1]" to "sta:Things(102)", "groups[1].space" to "urn:no-room"),
            aggregation.path("unresolved").associate { it.path("field").asText() to it.path("value").asText() })

        val route = payload("plan_route", mapOf("building" to datasetId, "from" to "urn:no-start", "to" to "urn:no-target",
            "blockedSpaces" to listOf(room, "urn:no-room"), "blockedTransitions" to listOf("urn:no-transition")))
        assertEquals("unresolved", route.path("status").asText())
        assertEquals(mapOf("from" to "urn:no-start", "to" to "urn:no-target",
            "blockedSpaces[1]" to "urn:no-room", "blockedTransitions[0]" to "urn:no-transition"),
            route.path("unresolved").associate { it.path("field").asText() to it.path("value").asText() })
    }

    @Test
    fun `space ranking exposes groups with compact IDs and preserves ungrouped output`() {
        val arguments = mapOf("metric" to "temperature", "lookbackSeconds" to 300)
        val grouped = payload("rank_observations", arguments + ("groupBy" to "space"))
        assertNotEquals("empty", grouped.path("status").asText())
        assertEquals(room, grouped.at("/groups/0/space/id").asText())
        assertEquals(20.0, grouped.at("/groups/0/mean").asDouble())
        assertEquals(1, grouped.at("/groups/0/basis/installed").asInt())
        assertEquals("Temperature sensor", grouped.at("/groups/0/sensors/0").asText())
        assertTrue(grouped.path("unplaced").isEmpty)
        assertEquals("space", grouped.at("/reuseHint/arguments/groupBy").asText())

        val ungrouped = payload("rank_observations", arguments)
        assertEquals(1, ungrouped.path("items").size())
        assertFalse(ungrouped.has("groups"))
        assertFalse(ungrouped.has("unplaced"))
        assertFalse(ungrouped.has("groupBy"))
        assertTrue(call("rank_observations", arguments + ("groupBy" to "thing")).path("isError").asBoolean())

        model.getResource(McpAliases.expand(thing)).removeAll(
            model.getProperty("https://paper.9bon.org/ontologies/citylink/1.0#locatedInCityObject"))
        val unplaced = payload("rank_observations", arguments + ("groupBy" to "space"))
        assertEquals("empty", unplaced.path("status").asText())
        assertEquals("No rankable observations have an observed or installed space", unplaced.path("reason").asText())
        assertTrue(unplaced.path("groups").isEmpty)
        assertEquals(listOf("Temperature sensor"), unplaced.path("unplaced").map { it.asText() })
    }

    @Test
    fun `nearby building IDs round trip through discovery inspection surfaces and proximity`() {
        val window = "$cityModelId#GML_window"
        model.read(StringReader("""
            @prefix geo: <http://www.opengis.net/ont/geosparql#> .
            <$city#GML_window> a <${CityBuildingParts.BLDG}Window> ; geo:hasGeometry <urn:windowGeometry> .
            <urn:windowGeometry> geo:asWKT "<http://www.opengis.net/def/crs/EPSG/0/5186> POINT (200013 500000)" .
            <$city> <http://www.w3.org/2000/01/rdf-schema#label> "P-001" .
        """.trimIndent()), null, "TURTLE")
        val nearby = payload("find_nearby", mapOf("originId" to window, "targetType" to "building"))
        val id = nearby.at("/items/0/id").asText()
        assertEquals(cityModelId, id)
        assertEquals(buildingName, nearby.at("/items/0/name").asText())
        assertEquals(id, payload("find_entities", mapOf("type" to "building", "id" to id)).at("/items/0/id").asText())
        assertEquals(id, payload("describe_entity", mapOf("id" to id)).path("id").asText())
        assertEquals("$cityModelId#surface", payload("list_surfaces", mapOf("building" to id)).at("/items/0/id").asText())
        val measured = payload("list_surfaces", mapOf("mode" to "measure", "entityIds" to listOf(id))).at("/items/0")
        assertEquals(id, measured.path("id").asText())
        assertEquals(buildingName, measured.path("name").asText())
        assertEquals(50.0, measured.path("area").asDouble())
        val reverse = payload("find_nearby", mapOf("originId" to id, "targetIds" to listOf(window)))
        assertEquals(3.0, reverse.at("/items/0/distanceMeters").asDouble())
        val batch = payload("find_nearby", mapOf("originIds" to listOf(id, window), "targetIds" to listOf(window, id), "building" to id))
        assertEquals(setOf(id to window, window to id), batch.path("rows").map {
            it.at("/origin/id").asText() to it.at("/target/id").asText()
        }.toSet())
        assertEquals("unresolved", payload("list_surfaces", mapOf("building" to "$cityModelId#building")).path("status").asText())
    }

    @Test
    fun `surface measurement accepts compact batch building IDs and preserves list output`() {
        val result = payload("list_surfaces", mapOf("mode" to "measure", "entityIds" to listOf(cityModelId), "sortBy" to "volume"))
        assertEquals("measure", result.path("mode").asText())
        assertEquals(cityModelId, result.at("/items/0/id").asText())
        assertEquals(50.0, result.at("/items/0/area").asDouble())
        assertTrue(result.at("/items/0/volume").isNull)
        assertFalse(result.at("/items/0/closed").asBoolean())
        assertEquals("m²", result.path("areaUnit").asText())
        assertEquals("m³", result.path("volumeUnit").asText())
        assertFalse(payload("list_surfaces", mapOf("building" to datasetId)).has("mode"))

        val unresolved = payload("list_surfaces", mapOf("mode" to "measure", "entityIds" to listOf("$cityModelId#missing")))
        assertEquals("unresolved", unresolved.path("status").asText())
        assertEquals("entityIds[0]", unresolved.at("/unresolved/0/field").asText())
        for (arguments in listOf(
            mapOf("entityIds" to listOf(cityModelId)),
            mapOf("mode" to "measure", "entityIds" to emptyList<String>()),
            mapOf("mode" to "measure", "entityIds" to List(51) { cityModelId }),
            mapOf("mode" to "measure", "entityIds" to listOf(cityModelId), "entityId" to room),
            mapOf("mode" to "measure", "entityId" to room, "cursor" to "unused"),
        )) assertTrue(call("list_surfaces", arguments).path("isError").asBoolean())

        val mvc = MockMvcBuilders.standaloneSetup(SurfaceController(SurfaceService(ontology, cities))).build()
        val response = mvc.perform(get("/api/v1/spatial/surfaces")
            .param("mode", "measure").param("entityIds", cityModelId).param("sortBy", "volume"))
            .andExpect(status().isOk).andReturn().response.contentAsString
        assertEquals(50.0, mapper.readTree(response).at("/items/0/area").asDouble())
    }

    @Test
    fun `graph and geometry inputs use unresolved reference results`() {
        val calls = listOf(
            Triple("describe_entity", mapOf("id" to "urn:no-entity"), setOf("id")),
            Triple("find_entities", mapOf("id" to "urn:no-entity"), setOf("id")),
            Triple("find_nearby", mapOf("originId" to "urn:no-origin", "targetType" to "room"), setOf("originId")),
            Triple("list_surfaces", mapOf("entityId" to "urn:no-entity", "geometryId" to "urn:no-geometry"),
                setOf("entityId", "geometryId"))
        )
        for ((name, arguments, fields) in calls) {
            val result = payload(name, arguments)
            assertEquals("unresolved", result.path("status").asText(), name)
            assertEquals(fields, result.path("unresolved").map { it.path("field").asText() }.toSet(), name)
        }
    }

    @Test
    fun `nearby arrays accept compact IDs and return compact IDs in rows`() {
        val building = "$cityModelId#building"
        val door = "$cityModelId#monitorDoor"
        model.read(StringReader("""
            <$city#monitorDoor> a <${CityBuildingParts.BLDG}Door> ;
                <http://www.opengis.net/ont/geosparql#hasGeometry> <urn:test:doorGeometry> .
            <urn:test:doorGeometry> <http://www.opengis.net/ont/geosparql#asWKT>
                "<http://www.opengis.net/def/crs/EPSG/0/5186> POINT (200008 500009)" .
        """.trimIndent()), null, "TURTLE")

        val result = payload("find_nearby", mapOf("originIds" to listOf(building, room), "targetIds" to listOf(door)))
        val row = result.path("rows").single()
        assertFalse(result.has("origins"))
        assertTrue(row.at("/origin/name").asText().isNotBlank())
        assertEquals(building, row.at("/origin/id").asText())
        assertEquals(door, row.at("/target/id").asText())
        assertEquals(kotlin.math.sqrt(0.5), row.path("distance").asDouble(), 1e-8)
        assertEquals(5.0, row.path("centerDistance").asDouble(), 1e-8)
        assertEquals(room, result.at("/skipped/0/id").asText())
    }

    @Test
    fun `nearby reports original IDs and array indices for unresolved references`() {
        val unknownOrigin = "$cityModelId#unknownOrigin"
        val unknownTarget = "$cityModelId#unknownTarget"
        val result = payload("find_nearby", mapOf("originIds" to listOf(room, unknownOrigin), "targetIds" to listOf(unknownTarget)))

        assertEquals("unresolved", result.path("status").asText())
        assertEquals(mapOf("originIds[1]" to unknownOrigin, "targetIds[0]" to unknownTarget),
            result.path("unresolved").associate { it.path("field").asText() to it.path("value").asText() })
    }

    @Test
    fun `spatial ID fields suggest canonical IDs for names without resolving them`() {
        model.read(StringReader("""
            @prefix sta: <${StaObservationRdf.NS}> .
            @prefix link: <https://paper.9bon.org/ontologies/citylink/1.0#> .
            @prefix bldg: <${CityBuildingParts.BLDG}> .
            @prefix skos: <http://www.w3.org/2004/02/skos/core#> .
            <$city#window> a bldg:Window ; skos:altLabel "SSW2:SSW2:901643" .
            ${(1..12).joinToString("\n") { number ->
                val id = McpAliases.expand("sta:Things(${10000 + number})")
                val locationId = McpAliases.expand("sta:Locations(${10000 + number})")
                """
                <$id> a sta:Thing ; sta:name "SMARTCITYLAB_LIGHT$number" ;
                    sta:hasLocation <$locationId> ; link:locatedInCityObject <$city#room> .
                <$locationId> a sta:Location ; sta:location '{"type":"Point","coordinates":[127,38,30]}' .
                <urn:test:light-control:$number> a sta:TaskingCapability ; sta:thing <$id> .
                """.trimIndent()
            }}
        """.trimIndent()), null, "TURTLE")

        val lightName = "SMARTCITYLAB_LIGHT1"
        val lightId = "sta:Things(10001)"
        val calls = listOf(
            Triple("describe_entity", "id", mapOf("id" to lightName)),
            Triple("find_nearby", "originId", mapOf("originId" to lightName, "targetType" to "window")),
            Triple("list_surfaces", "entityId", mapOf("entityId" to lightName)),
        )
        for ((tool, field, args) in calls) {
            val result = payload(tool, args)
            assertEquals("unresolved", result.path("status").asText(), tool)
            val reference = result.path("unresolved").single()
            assertEquals(field, reference.path("field").asText(), tool)
            assertEquals(lightName, reference.path("value").asText(), tool)
            assertEquals(lightId, reference.at("/suggestions/0").asText(), tool)
            assertTrue(reference.path("suggestions").size() <= 3, tool)
        }

        val unknown = "$cityModelId#missing"
        val labels = listOf(lightName, unknown, "모니터룸1")
        val nearby = payload("find_nearby", mapOf(
            "originIds" to listOf(lightId) + labels,
            "targetIds" to listOf("SMARTCITYLAB_LIGHT2", unknown),
        ))
        assertEquals("unresolved", nearby.path("status").asText())
        val nearbyReferences = nearby.path("unresolved").associateBy { it.path("field").asText() }
        assertEquals(mapOf("originIds[1]" to lightName, "originIds[2]" to unknown, "originIds[3]" to "모니터룸1",
            "targetIds[0]" to "SMARTCITYLAB_LIGHT2", "targetIds[1]" to unknown),
            nearbyReferences.mapValues { it.value.path("value").asText() })
        assertEquals(lightId, nearbyReferences.getValue("originIds[1]").at("/suggestions/0").asText())
        assertEquals(room, nearbyReferences.getValue("originIds[3]").at("/suggestions/0").asText())
        assertEquals("sta:Things(10002)", nearbyReferences.getValue("targetIds[0]").at("/suggestions/0").asText())

        val measured = payload("list_surfaces", mapOf("mode" to "measure",
            "entityIds" to listOf(room) + labels))
        assertEquals("unresolved", measured.path("status").asText())
        val measuredReferences = measured.path("unresolved").associateBy { it.path("field").asText() }
        assertEquals(labels.mapIndexed { index, label -> "entityIds[${index + 1}]" to label }.toMap(),
            measuredReferences.mapValues { it.value.path("value").asText() })
        assertEquals(lightId, measuredReferences.getValue("entityIds[1]").at("/suggestions/0").asText())
        assertEquals(room, measuredReferences.getValue("entityIds[3]").at("/suggestions/0").asText())

        val window = payload("describe_entity", mapOf("id" to "SSW2"))
        assertEquals("unresolved", window.path("status").asText())
        assertEquals("$cityModelId#window", window.at("/unresolved/0/suggestions/0").asText())
    }

    @Test
    fun `unknown IRIs suggest discoverable entities without model or vocabulary IDs`() {
        val known = "$cityModelId#window"
        model.read(StringReader("""
            <$city#window> a <${CityBuildingParts.BLDG}Window> .
            <$city#window-ontology> a <http://www.w3.org/2002/07/owl#Ontology> .
            <$city#window-class> a <http://www.w3.org/2002/07/owl#Class> .
        """.trimIndent()), null, "TURTLE")

        for ((tool, args) in listOf(
            "describe_entity" to mapOf("id" to "$cityModelId#missing"),
            "find_nearby" to mapOf("originId" to "$cityModelId#missing", "targetType" to "window"),
        )) {
            val result = payload(tool, args)
            assertEquals("unresolved", result.path("status").asText(), tool)
            val suggestions = result.at("/unresolved/0/suggestions").map { it.asText() }
            assertTrue(suggestions.isNotEmpty(), tool)
            assertTrue(suggestions.size <= 3, tool)
            assertTrue(suggestions.all { it in setOf(known, room, thing, "urn:test:temperature", "$cityModelId#building") },
                "$tool returned $suggestions")
        }
    }

    @Test
    fun `nearby reports missing origins and out of scope targets as different empty causes`() {
        val building = "$cityModelId#building"
        val missingOrigin = payload("find_nearby", mapOf("originIds" to listOf(room), "targetIds" to listOf(building)))
        val originReason = "No origin has usable geometry for the requested dimensions."
        assertEquals("empty", missingOrigin.path("status").asText())
        assertEquals(1, missingOrigin.path("candidateCount").asInt())
        assertEquals(originReason, missingOrigin.path("reason").asText())
        assertTrue(missingOrigin.path("warnings").any { it.asText() == originReason })

        val outsideWindow = "citygml:other_pre#window"
        model.read(StringReader("<${McpAliases.expand(outsideWindow)}> a <${CityBuildingParts.BLDG}Window> ."), null, "TURTLE")
        val excluded = payload("find_nearby", mapOf("originId" to building, "targetIds" to listOf(outsideWindow), "building" to datasetId))
        val scopeReason = "No target candidates matched the requested scope."
        assertEquals("empty", excluded.path("status").asText())
        assertEquals(0, excluded.path("candidateCount").asInt(-1))
        assertEquals("targetIds[0]", excluded.at("/skipped/0/field").asText())
        assertEquals(outsideWindow, excluded.at("/skipped/0/id").asText())
        assertEquals("Target is outside the requested building scope.", excluded.at("/skipped/0/reason").asText())
        assertEquals(scopeReason, excluded.path("reason").asText())
        assertTrue(excluded.path("warnings").any { it.asText() == scopeReason })
    }

    @Test
    fun `nearby rejects conflicting and out of bounds arrays`() {
        val valid = mapOf("originIds" to listOf(room), "targetIds" to listOf("$cityModelId#building"))
        val invalid = listOf(
            valid + ("originId" to room),
            valid + ("targetType" to "building"),
            valid + ("originIds" to emptyList<String>()),
            valid + ("targetIds" to List(51) { "$cityModelId#building" }),
        )
        for (arguments in invalid) {
            val result = call("find_nearby", arguments)
            assertTrue(result.path("isError").asBoolean(), result.toString())
        }
    }

    @Test
    fun `a known geometry outside the entity scope is an empty match`() {
        val geometry = "$cityModelId#surface"
        val result = payload("list_surfaces", mapOf("entityId" to room, "geometryId" to geometry))
        assertEquals("empty", result.path("status").asText())
        assertEquals(geometry, result.path("geometryId").asText())
        assertEquals(room, result.path("entityId").asText())
        assertTrue(result.path("items").isArray)
        assertTrue(result.path("items").isEmpty)
        assertTrue(result.path("reason").asText().isNotBlank())
    }

    @Test
    fun `malformed times and invalid ranges remain tool errors with an unresolved thing`() {
        val times = listOf(
            mapOf("from" to "yesterday"),
            mapOf("from" to now.toString(), "to" to now.minusSeconds(1).toString()),
            mapOf("lookbackSeconds" to -1)
        )
        for (interval in times) {
            val result = call("get_observation_series", interval + ("thing" to "sta:Things(102)"))
            assertTrue(result.path("isError").asBoolean(), result.toString())
        }
    }

    @Test
    fun `a known aggregation group with no matching fields is an empty match`() {
        val otherThing = "sta:Things(103)"
        model.read(StringReader("<${McpAliases.expand(otherThing)}> a <${StaObservationRdf.NS}Thing> ."), null, "TURTLE")

        val result = payload("aggregate_observations", mapOf("metric" to "Temperature", "lookbackSeconds" to 600,
            "groups" to listOf(mapOf("things" to listOf(otherThing)))))

        assertEquals("empty", result.path("status").asText())
        assertEquals("no_common_buckets", result.at("/aggregation/status").asText())
        assertEquals(otherThing, result.at("/aggregation/groups/0/group/things/0").asText())
        assertEquals(0, result.at("/aggregation/groups/0/fieldCount").asInt(-1))
    }

    @Test
    fun `known route endpoint in another building is an empty match`() {
        val outsideScope = "urn:test:other-cell"
        model.read(StringReader("""
            @prefix ig: <${CityRepository.IGML}> .
            <${McpAliases.expand("indoorgml:other/IF_other")}> a ig:IndoorFeatures ; ig:primalSpaceFeatures <urn:test:other-primal> .
            <urn:test:other-primal> ig:cellSpaceMember <$outsideScope> .
            <$outsideScope> a ig:CellSpace .
        """.trimIndent()), null, "TURTLE")

        val result = payload("plan_route", mapOf("building" to datasetId, "from" to room, "to" to outsideScope))

        assertEquals("empty", result.path("status").asText())
        assertEquals(datasetId, result.path("building").asText())
        assertTrue(result.path("candidates").isArray)
        assertTrue(result.path("candidates").isEmpty)
    }

    @Test
    fun `invalid options remain tool errors with unresolved spatial references`() {
        val calls = listOf(
            "describe_entity" to mapOf("id" to "urn:no-entity", "view" to "summary", "attributeName" to "Dimensions.Area"),
            "list_surfaces" to mapOf("entityId" to "urn:no-owner", "geometryId" to "urn:no-geometry", "cursor" to "invalid"),
            "find_nearby" to mapOf("building" to "no building", "targetType" to "room",
                "coordinates" to listOf(200.0, 50.0), "crs" to "OGC:CRS84")
        )
        calls.forEach { (name, args) ->
            val result = call(name, args)
            assertTrue(result.path("isError").asBoolean(), result.toString())
        }
    }

    @Test
    fun `unresolved geometry owner suggests a nearby canonical window identifier`() {
        model.read(StringReader("<$city#window2> a <${CityBuildingParts.BLDG}Window> ."), null, "TURTLE")

        val result = payload("list_surfaces", mapOf("entityId" to "$cityModelId#window22"))

        assertEquals("unresolved", result.path("status").asText())
        assertEquals("$cityModelId#window2", result.at("/unresolved/0/suggestions/0").asText())
    }

    @Test
    fun `empty text search suggests available names and metrics`() {
        val light = McpAliases.expand("sta:Things(104)")
        model.read(StringReader("""
            @prefix sta: <${StaObservationRdf.NS}> .
            <$light> a sta:Thing ; sta:name "SMARTCITYLAB_LIGHT1" .
            <urn:test:light-control> a sta:TaskingCapability ; sta:thing <$light> .
            <urn:test:co2> a sta:ObservedProperty ; sta:name "CO2" .
        """.trimIndent()), null, "TURTLE")

        val result = payload("find_entities", mapOf("type" to "actuator", "q" to "조명"))

        assertEquals("empty", result.path("status").asText())
        assertTrue(result.path("items").isEmpty)
        assertEquals(listOf("SMARTCITYLAB_LIGHT1"), result.at("/hints/available").map { it.asText() })
        assertEquals(setOf("CO2", "Temperature"), result.at("/hints/metrics").map { it.asText() }.toSet())
        assertEquals("Room names are Korean; building, device and metric names are English.", result.at("/hints/note").asText())

        for (query in listOf("CO₂", "co2")) {
            val match = payload("find_entities", mapOf("type" to "metric", "q" to query))
            assertEquals("urn:test:co2", match.at("/items/0/id").asText())
            assertFalse(match.has("hints"))
        }
    }

    @Test
    fun `metric search and observation filters share text normalization`() {
        val metric = "Ｔemp erature"

        val discovered = payload("find_entities", mapOf("type" to "metric", "q" to metric))
        val latest = payload("get_latest_observations", mapOf("metric" to metric))

        assertEquals("urn:test:temperature", discovered.at("/items/0/id").asText())
        assertEquals(20.0, latest.at("/items/0/value").asDouble())
    }

    @Test
    fun `window summary includes generic dimensions with units when stored`() {
        val window = "GML_3lEqUasdb3rAwPgbLelIfb"
        val core = CityRepository.CITY_CORE
        model.read(StringReader("""
            @prefix core: <$core> .
            @prefix gen: <${core.removeSuffix("core#")}generics#> .
            @prefix skos: <http://www.w3.org/2004/02/skos/core#> .
            <$city#$window> a <${CityBuildingParts.BLDG}Window> ; skos:prefLabel "SSW2" ;
                core:AbstractCityObject.abstractGenericAttribute [
                    skos:prefLabel "Dimensions.Area" ; gen:MeasureAttribute.value 2.4 ; gen:MeasureAttribute.uom "m²"
                ], [
                    skos:prefLabel "Dimensions.Volume" ; gen:DoubleAttribute.value 0.12
                ] .
        """.trimIndent()), null, "TURTLE")
        val result = payload("describe_entity", mapOf("id" to "$cityModelId#$window"))
        assertEquals(2.4, result.at("/attributes/Dimensions.Area/value").asDouble())
        assertEquals("m²", result.at("/attributes/Dimensions.Area/unit").asText())
        assertEquals(0.12, result.at("/attributes/Dimensions.Volume").asDouble())
    }

    @Test
    fun `default room summary includes all named attributes and compact room relations`() {
        val core = CityRepository.CITY_CORE
        val generics = core.removeSuffix("core#") + "generics#"
        model.read(StringReader("""
            @prefix ig: <${CityRepository.IGML}> .
            @prefix core: <$core> .
            @prefix gen: <$generics> .
            @prefix bldg: <${CityBuildingParts.BLDG}> .
            @prefix skos: <http://www.w3.org/2004/02/skos/core#> .
            <urn:test:cell> ig:duality <urn:test:room-state> .
            <urn:test:room-state> a ig:State ; ig:duality <urn:test:cell> .
            <$city#room> skos:prefLabel "모니터룸1" ;
                core:AbstractCityObject.abstractGenericAttribute [
                    skos:prefLabel "Dimensions.Area" ;
                    gen:MeasureAttribute.value 64.61 ;
                    gen:MeasureAttribute.uom "m²"
                ], [
                    skos:prefLabel "Dimensions.Height" ;
                    gen:MeasureAttribute.value 4.0 ;
                    gen:MeasureAttribute.uom <${McpAliases.expand("gen:metre")}>
                ], [
                    skos:prefLabel "Related.Distance" ;
                    gen:UriAttribute.value <$city#door>
                ] .
            <urn:test:door-boundary> a ig:ConnectionBoundary ; ig:externalReference [ ig:uri "$city#door" ] ;
                ig:duality <urn:test:door-transition> .
            <urn:test:door-transition> a ig:Transition ; ig:connects <urn:test:room-state> .
            <$city#door> a bldg:Door ; skos:prefLabel "Room door" .
        """.trimIndent()), null, "TURTLE")
        val roomEntity = model.getResource("$city#room")
        repeat(35) { index ->
            roomEntity.addProperty(model.createProperty(core + "AbstractCityObject.abstractGenericAttribute"),
                model.createResource()
                    .addProperty(model.createProperty("http://www.w3.org/2004/02/skos/core#prefLabel"), "Fixture.$index")
                    .addLiteral(model.createProperty(generics + "IntAttribute.value"), index))
        }
        addLight()

        val result = payload("describe_entity", mapOf("id" to room, "limit" to 1))

        assertEquals(room, result.path("id").asText())
        assertEquals("모니터룸1", result.path("name").asText())
        assertEquals(38, result.path("attributes").size())
        assertEquals(64.61, result.at("/attributes/Dimensions.Area/value").asDouble())
        assertEquals("m²", result.at("/attributes/Dimensions.Area/unit").asText())
        assertEquals("gen:metre", result.at("/attributes/Dimensions.Height/unit").asText())
        assertEquals("$cityModelId#door", result.at("/attributes/Related.Distance").asText())
        assertEquals(34, result.at("/attributes/Fixture.34").asInt(-1))
        assertEquals(2, result.at("/devices/counts/device").asInt())
        assertEquals(1, result.at("/devices/counts/sensor").asInt())
        assertEquals(1, result.at("/devices/counts/actuator").asInt())
        assertTrue(result.at("/devices/names").any { it.asText() == "SMARTCITYLAB_LIGHT1" })
        assertEquals("urn:test:cell", result.at("/indoorIds/0").asText())
        assertEquals("$cityModelId#door", result.at("/doors/0/id").asText())
        assertTrue(mapper.writeValueAsBytes(result).size < 4096)
        val full = payload("describe_entity", mapOf("id" to room, "includeIris" to true))
        assertEquals(McpAliases.expand("gen:metre"), full.at("/attributes/Dimensions.Height/unit").asText())
        assertEquals("$city#door", full.at("/attributes/Related.Distance").asText())

        val attribute = mapOf("id" to room, "attributeName" to "Dimensions.Area")
        val detailed = payload("describe_entity", attribute)
        assertEquals(payload("describe_entity", attribute + ("view" to "details")), detailed)
        assertEquals("Dimensions.Area", detailed.at("/genericAttributes/items/0/name/value").asText())
        assertEquals("64.61", detailed.at("/genericAttributes/items/0/value/value").asText())
        assertEquals(1, detailed.at("/genericAttributes/items").size())
        assertFalse(detailed.has("outgoing"))
        assertFalse(detailed.has("incoming"))

        val properties = payload("describe_entity", attribute + ("view" to "properties"))
        assertEquals(payload("describe_entity", mapOf("id" to room, "view" to "properties")), properties)
        assertTrue(properties.has("predicates"))
    }

    @Test
    fun `thing summary uses the linked location and keeps installed and observed spaces distinct`() {
        addLight()
        model.read(StringReader("""
            @prefix sta: <${StaObservationRdf.NS}> .
            @prefix link: <https://paper.9bon.org/ontologies/citylink/1.0#> .
            <$stream> sta:proximateFeatureOfInterest <${McpAliases.expand("sta:FeaturesOfInterest(101)")}> .
            <${McpAliases.expand("sta:FeaturesOfInterest(101)")}> a sta:FeatureOfInterest ;
                link:representsCityObject <$city#observed> .
            <${McpAliases.expand(thing)}> link:locatedInCityObject <$city#room> .
        """.trimIndent()), null, "TURTLE")

        val result = payload("describe_entity", mapOf("id" to light, "view" to "summary"))
        val sensor = payload("describe_entity", mapOf("id" to thing))

        assertEquals("SMARTCITYLAB_LIGHT1", result.path("name").asText())
        assertEquals("Ceiling light", result.path("description").asText())
        assertEquals(room, result.at("/installedSpace/id").asText())
        assertEquals(1, result.path("capabilityCount").asInt())
        assertEquals("EPSG:5186", result.at("/location/crs").asText())
        assertEquals(location, result.at("/location/source").asText())
        val coordinates = result.at("/location/coordinates").map { it.asDouble() }
        assertEquals(3, coordinates.size)
        assertEquals(200000.0, coordinates[0], 0.5)
        assertEquals(600000.0, coordinates[1], 0.5)
        assertEquals(30.0, coordinates[2])
        assertFalse(result.toString().contains("epsg5186"))
        assertEquals(room, sensor.at("/installedSpace/id").asText())
        assertEquals("$cityModelId#observed", sensor.at("/datastreams/0/observedSpace/id").asText())
        assertEquals("Temperature", sensor.at("/datastreams/0/metrics/0").asText())
    }

    @Test
    fun `details and MCP SPARQL remove legacy coordinates while the REST query preserves the literal`() {
        addLight()
        val query = "SELECT ?properties WHERE { <${McpAliases.expand(light)}> <${StaObservationRdf.NS}properties> ?properties }"
        val details = payload("describe_entity", mapOf("id" to light, "view" to "details"))
        val properties = details.at("/outgoing/items").single { it.at("/predicate/value").asText() == "sensorthings:properties" }
        assertEquals("""{"site":"Lab"}""", properties.at("/value/value").asText())

        val result = call("query_sparql", mapOf("query" to query, "includeIris" to true))
        val structured = result.path("structuredContent")
        assertEquals("""{"site":"Lab"}""", structured.at("/bindings/0/properties/value").asText())
        assertEquals(structured, mapper.readTree(result.at("/content/0/text").asText()))
        val empty = payload("query_sparql", mapOf("query" to """SELECT ('{"epsg5186":{}}' AS ?value) WHERE {}"""))
        assertEquals("{}", empty.at("/bindings/0/value/value").asText())

        val startup = Mockito.mock(Ontology::class.java)
        Mockito.`when`(startup.loadDefaultOntologies(false)).thenReturn(OntologyLoadSummary(0, 0, 0, emptyList(), emptyList(), 0))
        val http = MockMvcBuilders.standaloneSetup(WebController(startup, sta)).build()
        val response = http.perform(post("/api/query").contentType(MediaType.APPLICATION_JSON)
            .content(mapper.writeValueAsBytes(mapOf("query" to query))))
            .andExpect(status().isOk).andReturn().response
        assertEquals(legacyProperties, mapper.readTree(response.contentAsString).at("/data/rows/0/0").asText())
    }

    private fun addRoomAlias() {
        val cell = McpAliases.expand(roomAlias)
        model.read(StringReader("""
            @prefix ig: <${CityRepository.IGML}> .
            <urn:test:primal> ig:cellSpaceMember <$cell> .
            <$cell> a ig:CellSpace ; ig:name "모니터룸1" ; ig:externalReference <urn:test:alias-reference> .
            <urn:test:alias-reference> ig:uri <$city#room> .
        """.trimIndent()), null, "TURTLE")
    }

    private fun addOpenings() {
        val links = listOf("window-1", "window-2", "door-1")
        val windows = (1..12).joinToString("\n") { "<$city#window-$it> a bldg:Window ." }
        val boundaries = links.joinToString("\n") { opening ->
            """
            <urn:test:boundary:$opening> a ig:ConnectionBoundary ; ig:externalReference [ ig:uri "$city#$opening" ] ;
                ig:duality <urn:test:transition:$opening> .
            <urn:test:transition:$opening> a ig:Transition ; ig:connects <urn:test:other-room-state> .
            """.trimIndent()
        }
        model.read(StringReader("""
            @prefix ig: <${CityRepository.IGML}> .
            @prefix bldg: <${CityBuildingParts.BLDG}> .
            @prefix geo: <http://www.opengis.net/ont/geosparql#> .
            <urn:test:primal> ig:cellSpaceMember <urn:test:other-room-cell> .
            <urn:test:other-room-cell> a ig:CellSpace ; ig:name "복도" ;
                ig:externalReference <urn:test:other-room-reference> ; ig:duality <urn:test:other-room-state> .
            <urn:test:other-room-reference> ig:uri <$city#other-room> .
            <urn:test:other-room-state> a ig:State .
            <$city#other-room> a bldg:Room .
            $windows
            <$city#door-1> a bldg:Door .
            <$city#door-2> a bldg:Door .
            $boundaries
            <$city#room> geo:hasGeometry <urn:test:test-room-polygon> .
            <urn:test:test-room-polygon> geo:asWKT
                "<http://www.opengis.net/def/crs/EPSG/0/5186> POLYGON ((200000 500000, 200010 500000, 200010 500010, 200000 500010, 200000 500000))" .
            <$city#window-3> geo:hasGeometry <urn:test:unlinked-window-geometry> .
            <urn:test:unlinked-window-geometry> geo:asWKT
                "<http://www.opengis.net/def/crs/EPSG/0/5186> LINESTRING (200001 500010.45, 200002 500010.45)" .
        """.trimIndent()), null, "TURTLE")
    }

    private fun addLight() {
        val fullLight = McpAliases.expand(light)
        val fullLocation = McpAliases.expand(location)
        model.read(StringReader("""
            @prefix sta: <${StaObservationRdf.NS}> .
            @prefix link: <https://paper.9bon.org/ontologies/citylink/1.0#> .
            <$fullLight> a sta:Thing ; sta:name "SMARTCITYLAB_LIGHT1" ; sta:description "Ceiling light" ;
                sta:hasLocation <$fullLocation> ; sta:properties '$legacyProperties' ;
                link:locatedInCityObject <$city#room> .
            <$fullLocation> a sta:Location ; sta:location '{"type":"Point","coordinates":[127,38,30]}' .
            <urn:test:light-control> a sta:TaskingCapability ; sta:thing <$fullLight> .
        """.trimIndent()), null, "TURTLE")
    }

    private fun payload(name: String, arguments: Map<String, Any>): JsonNode {
        val result = call(name, arguments)
        assertFalse(result.path("isError").asBoolean(), result.toString())
        return result.path("structuredContent")
    }

    private fun call(name: String, arguments: Map<String, Any>): JsonNode {
        val request = MockHttpServletRequest().apply {
            addHeader("MCP-Protocol-Version", "2025-11-25")
            setContent(mapper.writeValueAsBytes(mapOf("jsonrpc" to "2.0", "id" to 1,
                "method" to "tools/call", "params" to mapOf("name" to name, "arguments" to arguments))))
        }
        return mapper.valueToTree<JsonNode>(controller.post(request).body).path("result")
    }
}
