package jenavi.v1

import com.fasterxml.jackson.databind.ObjectMapper
import jenavi.Ontology
import jenavi.city.CityRepository
import jenavi.city.CityService
import jenavi.sta.StaCollectionStatus
import jenavi.sta.StaLatestObservation
import jenavi.sta.StaObservationRdf
import jenavi.sta.StaObservationService
import org.apache.jena.ontology.OntModelSpec
import org.apache.jena.rdf.model.ModelFactory
import org.apache.jena.rdf.model.Model
import org.apache.jena.query.Dataset
import org.apache.jena.query.DatasetFactory
import org.apache.jena.vocabulary.RDF
import org.apache.jena.vocabulary.RDFS
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.web.server.ResponseStatusException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class ObservationTests {
    private val mapper = ObjectMapper()
    private val now = Instant.parse("2026-11-21T00:00:00Z")
    private val sta = StaObservationRdf.NS
    private val base = "http://aidtlab.com:49711/FROST-Server/v2.0"
    private val room = "urn:test:room"
    private val metric = "urn:test:temperature"

    @Test
    fun `ranking normalizes units excludes stale readings and preserves installation versus target`() {
        val fixture = fixture()
        try {
            addStream(fixture, 1, "°C", 24.0, now.minusSeconds(10))
            addStream(fixture, 2, "K", 300.15, now.minusSeconds(20), measuredRoom = room)
            addStream(fixture, 3, "°F", 120.0, now.minusSeconds(600))
            val result = fixture.service.query(ObservationRequest(mode = "ranking", metric = "temperature", limit = 2))
            assertEquals(3, result.matchedFields)
            assertEquals(1, result.excludedFromRanking)
            assertEquals(1, result.staleFields)
            assertEquals(300L, result.maxAgeSeconds)
            assertEquals("$base/Things(2)", result.items[0].thing)
            assertEquals(27.0, result.items[0].value as Double, 0.00001)
            assertEquals("°C", result.items[0].unit)
            assertTrue(result.items[0].installedSpaces.isEmpty())
            assertEquals(room, result.items[0].observedSpaces.single().id)
            assertEquals("Test room", result.items[0].observedSpaces.single().name)
            val json = mapper.valueToTree<com.fasterxml.jackson.databind.JsonNode>(result)
            assertTrue(listOf("groupBy", "groups", "unplaced").none { json.has(it) })
            val scoped = fixture.service.query(ObservationRequest(space = room))
            assertEquals(3, scoped.matchedFields)
            assertTrue(scoped.items.first { it.thing.endsWith("(1)") }.observedSpaces.isEmpty())
        } finally { fixture.ontology.ontologyModel.close(); fixture.archive.close() }
    }

    @Test
    fun `space ranking groups the latest readings from the six sensor snapshot`() {
        val fixture = fixture()
        try {
            val server = "urn:test:server"
            val monitoring = "urn:test:monitoring"
            val testRoom = "urn:test:indoor-test"
            fixture.ontology.writeTx { model ->
                for ((id, name) in mapOf(server to "서버실", monitoring to "모니터룸1", testRoom to "실내테스트실")) {
                    model.createResource(id).addProperty(RDFS.label, name)
                }
            }
            val time = now.minusSeconds(10)
            addStream(fixture, 1, "°C", 25.01, time, installedRoom = monitoring, name = "IEQ3")
            addStream(fixture, 2, "°C", 24.34, time, measuredRoom = server, name = "SERVER_ROOM_WHT")
            addStream(fixture, 3, "°C", 23.36, time, measuredRoom = monitoring, installedRoom = server, name = "MONITORING_ROOM_WHT")
            addStream(fixture, 4, "°C", 20.10, time, installedRoom = monitoring, name = "IEQ2")
            addStream(fixture, 5, "°C", 19.70, time, installedRoom = monitoring, name = "IEQ1")
            addStream(fixture, 6, "°C", 15.20, time, measuredRoom = testRoom, name = "TESTROOM_DDS-200")

            val request = ObservationRequest(mode = "ranking", metric = metric, groupBy = "space")
            val result = fixture.service.query(request)
            val groups = result.groups!!
            assertEquals(listOf(server, monitoring, testRoom), groups.map { it.space.id })
            assertEquals(listOf("서버실", "모니터룸1", "실내테스트실"), groups.map { it.space.name })
            assertEquals(listOf(24.34, 22.04, 15.20), groups.map { it.mean })
            assertEquals(listOf(1, 4, 1), groups.map { it.sensorCount })
            val monitor = groups[1]
            assertEquals(19.70, monitor.min)
            assertEquals(25.01, monitor.max)
            assertEquals(1, monitor.basis.observed)
            assertEquals(3, monitor.basis.installed)
            assertEquals(setOf("IEQ1", "IEQ2", "IEQ3", "MONITORING_ROOM_WHT"), monitor.sensors.toSet())
            assertEquals("°C", monitor.unit)
            assertEquals(3, result.returnedFields)
            assertFalse(result.truncated)
            assertTrue(result.items.isEmpty())

            val hottest = fixture.service.query(request.copy(limit = 1))
            assertEquals(server, hottest.groups!!.single().space.id)
            assertTrue(hottest.truncated)
            val coldest = fixture.service.query(request.copy(order = "asc", limit = 1))
            assertEquals(testRoom, coldest.groups!!.single().space.id)
        } finally { fixture.ontology.ontologyModel.close(); fixture.archive.close() }
    }

    @Test
    fun `space ranking lists only fresh rankable sensors with neither space as unplaced`() {
        val fixture = fixture()
        try {
            addStream(fixture, 1, "°C", 26.0, now.minusSeconds(10), installedRoom = null, name = "Unlinked sensor")
            addStream(fixture, 2, "°C", 99.0, now.minusSeconds(600), installedRoom = null, name = "Stale sensor")
            addStream(fixture, 3, "K", 300.15, now.minusSeconds(10), measuredRoom = room)
            addStream(fixture, 4, "°C", 25.0, now.minusSeconds(10))

            val result = fixture.service.query(ObservationRequest(mode = "ranking", metric = metric, groupBy = "space", limit = 1))
            assertEquals(listOf("Unlinked sensor"), result.unplaced)
            assertEquals(1, result.excludedFromRanking)
            assertEquals(26.0, result.groups!!.single().mean)
            assertFalse(result.truncated)
        } finally { fixture.ontology.ontologyModel.close(); fixture.archive.close() }
    }

    @Test
    fun `space ranking averages large finite values without overflowing`() {
        val fixture = fixture()
        try {
            addStream(fixture, 1, "°C", 1e308, now.minusSeconds(10))
            addStream(fixture, 2, "°C", 1e308, now.minusSeconds(10))
            val result = fixture.service.query(ObservationRequest(mode = "ranking", metric = metric, groupBy = "space"))
            assertEquals(1e308, result.groups!!.single().mean)
        } finally { fixture.ontology.ontologyModel.close(); fixture.archive.close() }
    }

    @Test
    fun `space ranking checks normalized units in each room and counts unique devices`() {
        val fixture = fixture()
        try {
            val time = now.minusSeconds(10)
            val otherRoom = "urn:test:server"
            addStream(fixture, 1, "Cel", 24.0, time, name = "IEQ1")
            addStream(fixture, 2, " K ", 299.15, time, name = "IEQ1", thingId = 1)
            addStream(fixture, 3, "°C", 25.0, time, name = "IEQ1")
            addStream(fixture, 4, "[ppm]", 600.0, time, measuredRoom = otherRoom, name = "SERVER_ROOM_WHT")
            addStream(fixture, 5, " ppm ", 800.0, time, measuredRoom = otherRoom, name = "IEQ2")
            addStream(fixture, 6, "Pa", 100.0, time, installedRoom = null)

            val request = ObservationRequest(mode = "ranking", metric = metric, groupBy = "space")
            val result = fixture.service.query(request)
            val groups = result.groups!!.associateBy { it.space.id }
            assertEquals(setOf(room, otherRoom), groups.keys)
            val monitoring = groups.getValue(room)
            assertEquals(2, monitoring.sensorCount)
            assertEquals(listOf("IEQ1"), monitoring.sensors)
            assertEquals(3, monitoring.basis.installed)
            assertEquals(25.0, monitoring.mean)
            assertEquals("°C", monitoring.unit)
            val server = groups.getValue(otherRoom)
            assertEquals(700.0, server.mean)
            assertEquals("ppm", server.unit)
            assertEquals(listOf("Sensor 6"), result.unplaced)
            assertThrows(ResponseStatusException::class.java) { fixture.service.query(request.copy(groupBy = null)) }
        } finally { fixture.ontology.ontologyModel.close(); fixture.archive.close() }
    }

    @Test
    fun `space ranking reports incompatible units and rejects unsupported grouping requests`() {
        val fixture = fixture()
        try {
            addStream(fixture, 1, "°C", 24.0, now.minusSeconds(10))
            addStream(fixture, 2, "ppm", 600.0, now.minusSeconds(10))
            val request = ObservationRequest(mode = "ranking", metric = metric, groupBy = "space")
            val conflict = assertThrows(ResponseStatusException::class.java) { fixture.service.query(request) }
            assertTrue(conflict.reason.orEmpty().contains("incompatible units"))
            assertThrows(ResponseStatusException::class.java) { fixture.service.query(request.copy(groupBy = "floor")) }
            assertThrows(ResponseStatusException::class.java) { fixture.service.query(request.copy(mode = "latest")) }
        } finally { fixture.ontology.ontologyModel.close(); fixture.archive.close() }
    }

    @Test
    fun `ranking lookback bounds latest readings and takes precedence over the legacy age limit`() {
        val fixture = fixture()
        try {
            fixture.service.clock = Clock.fixed(now.plusNanos(1), ZoneOffset.UTC)
            addStream(fixture, 1, "°C", 20.0, now.minusSeconds(299))
            addStream(fixture, 2, "°C", 25.0, now.minusSeconds(300))
            val request = ObservationRequest(mode = "ranking", metric = metric,
                lookbackSeconds = 300, maxAgeSeconds = 600)
            val result = fixture.service.query(request)
            assertEquals(now.minusSeconds(300).plusNanos(1).toString(), result.from)
            assertEquals(now.plusNanos(1).toString(), result.to)
            assertNull(result.pageFrom)
            assertEquals(300L, result.maxAgeSeconds)
            assertEquals(1, result.excludedFromRanking)
            assertEquals("$base/Things(1)", result.items.single().thing)
            assertEquals(2, fixture.service.query(request.copy(lookbackSeconds = null)).items.size)
            assertThrows(ResponseStatusException::class.java) {
                fixture.service.query(request.copy(lookbackSeconds = Long.MAX_VALUE))
            }
        } finally { fixture.ontology.ontologyModel.close(); fixture.archive.close() }
    }

    @Test
    fun `series joins memory metadata with archive once despite duplicated live observations and reports gaps`() {
        val fixture = fixture()
        try {
            addStream(fixture, 1, "°C", 28.0, now.minusSeconds(10))
            addObservation(fixture, 1, 11, 20.0, now.minusSeconds(150))
            addObservation(fixture, 1, 12, 24.0, now.minusSeconds(130))
            addObservation(fixture, 1, 13, 28.0, now.minusSeconds(10))
            val result = fixture.service.query(ObservationRequest(mode = "series", metric = metric, expectedIntervalSeconds = 30))
            val item = result.items.single()
            assertEquals(3, item.sampleCount)
            assertEquals(listOf(20.0, 24.0, 28.0), item.samples.map { it.value })
            assertEquals(1, item.gapCount)
            assertEquals(false, item.unchanged)
            assertEquals("fresh", item.freshness)
            assertTrue(result.limitations.any { it.contains("one SPARQL") })
        } finally { fixture.ontology.ontologyModel.close(); fixture.archive.close() }
    }

    @Test
    fun `assessment requires caller threshold and preserves unknown for stale data`() {
        val fixture = fixture()
        try {
            addStream(fixture, 1, "°C", 28.0, now.minusSeconds(10))
            addObservation(fixture, 1, 11, 27.0, now.minusSeconds(70))
            addObservation(fixture, 1, 12, 28.0, now.minusSeconds(10))
            val unknown = fixture.service.query(ObservationRequest(mode = "assessment", metric = metric))
            assertEquals("unknown", unknown.items.single().assessment?.status)
            val request = ObservationRequest(mode = "assessment", metric = metric,
                threshold = ObservationThreshold("gt", 26.0, "°C", "Synthetic trial criterion"))
            val assessed = fixture.service.query(request).items.single().assessment!!
            assertEquals("threshold_exceeded", assessed.status)
            assertEquals(2, assessed.exceedingSamples)
            assertEquals(60L, assessed.observedExceedanceSpanSeconds)
            assertTrue(assessed.explanation.contains("does not establish continuous"))
            val stale = fixture.service.query(request.copy(maxAgeSeconds = 5))
            assertEquals("unknown", stale.items.single().assessment?.status)
            val incompatible = fixture.service.query(request.copy(threshold = request.threshold!!.copy(unit = "ppm")))
            assertEquals("unknown", incompatible.items.single().assessment?.status)
        } finally { fixture.ontology.ontologyModel.close(); fixture.archive.close() }
    }

    @Test
    fun `relative assessment uses exactly the requested duration and separates earlier exceedances from the latest value`() {
        val fixture = fixture()
        try {
            addStream(fixture, 1, "°C", 25.0, now.minusSeconds(10))
            addObservation(fixture, 1, 11, 99.0, now.minusSeconds(301))
            addObservation(fixture, 1, 12, 28.0, now.minusSeconds(300))
            addObservation(fixture, 1, 13, 25.0, now.minusSeconds(10))
            val request = ObservationRequest(mode = "assessment", metric = metric, lookbackSeconds = 300,
                threshold = ObservationThreshold("gt", 25.0, "°C", "Test criterion"))
            val result = fixture.service.query(request)
            assertEquals(now.minusSeconds(300).toString(), result.from)
            assertEquals(now.toString(), result.to)
            assertEquals(2, result.items.single().sampleCount)
            assertEquals(25.0, result.items.single().value)
            assertEquals(1, result.items.single().assessment!!.exceedingSamples)
            assertThrows(ResponseStatusException::class.java) { fixture.service.query(request.copy(to = now.toString())) }
            assertThrows(ResponseStatusException::class.java) { fixture.service.query(request.copy(lookbackSeconds = Long.MAX_VALUE)) }
            assertThrows(ResponseStatusException::class.java) { fixture.service.query(ObservationRequest(lookbackSeconds = 300)) }
        } finally { fixture.ontology.ontologyModel.close(); fixture.archive.close() }
    }

    @Test
    fun `missing fields remain visible and invalid time ranges are rejected`() {
        val fixture = fixture()
        try {
            addStream(fixture, 1, "°C", 20.0, now.minusSeconds(10))
            fixture.latest.clear()
            val result = fixture.service.query(ObservationRequest(metric = metric))
            assertEquals(1, result.missingFields)
            assertNull(result.items.single().value)
            assertEquals("missing", result.items.single().freshness)
            assertThrows(ResponseStatusException::class.java) {
                fixture.service.query(ObservationRequest(mode = "series", from = "2026-11-18T00:00:00Z"))
            }
            assertThrows(ResponseStatusException::class.java) {
                fixture.service.query(ObservationRequest(mode = "ranking", metric = metric, maxAgeSeconds = Long.MAX_VALUE))
            }
            assertTrue(fixture.service.query(ObservationRequest(metric = "' } UNION { ?x ?y ?z")).items.isEmpty())
        } finally { fixture.ontology.ontologyModel.close(); fixture.archive.close() }
    }

    @Test
    fun `older and spanning ranges read archive only and disclose unverified coverage`() {
        val fixture = fixture()
        try {
            addStream(fixture, 1, "°C", 28.0, now.minusSeconds(10))
            addObservation(fixture, 1, 11, 99.0, now.minusSeconds(20))
            fixture.archive.removeAll()
            for ((id, seconds) in listOf(21 to 7200L, 22 to 10L)) {
                val mapped = StaObservationRdf.parse("$base/Datastreams(1)", mapper.readTree(
                    """{"id":$id,"phenomenonTime":"${now.minusSeconds(seconds)}","result":{"temperature":25.0}}"""))
                try { fixture.archive.add(mapped.model) } finally { mapped.model.close() }
            }
            val request = ObservationRequest(mode = "series", from = now.minusSeconds(10800).toString(), metric = metric)
            val result = fixture.service.query(request)
            assertEquals(2, result.items.single().sampleCount)
            assertEquals(listOf(25.0, 25.0), result.items.single().samples.map { it.value })
            assertEquals("unverified", result.historyCoverage)
            assertTrue(result.limitations.any { it.contains("TDB2") })
            val assessment = fixture.service.query(request.copy(mode = "assessment", from = now.minusSeconds(90000).toString(),
                threshold = ObservationThreshold("gt", 26.0, "°C", "Test criterion")))
            assertEquals("unknown", assessment.items.single().assessment?.status)
            assertThrows(ResponseStatusException::class.java) {
                fixture.service.query(request.copy(to = now.plusSeconds(1).toString()))
            }
            assertThrows(ResponseStatusException::class.java) {
                fixture.service.query(request.copy(from = now.toString(), to = now.toString()))
            }
        } finally { fixture.ontology.ontologyModel.close(); fixture.archive.close() }
    }

    @Test
    fun `series pages a range longer than seven days without losing the boundary observation`() {
        val fixture = fixture()
        try {
            addStream(fixture, 1, "°C", 28.0, now)
            for ((id, offset) in listOf(31 to 0L, 32 to 59999L, 33 to 60000L)) {
                val mapped = StaObservationRdf.parse("$base/Datastreams(1)", mapper.readTree(
                    """{"id":$id,"phenomenonTime":"${now.plusSeconds(offset)}","result":{"temperature":25.0}}"""))
                try { fixture.archive.add(mapped.model) } finally { mapped.model.close() }
            }
            fixture.service.clock = Clock.fixed(now.plusSeconds(864000), ZoneOffset.UTC)
            val request = ObservationRequest(mode = "series", metric = metric, from = now.toString(),
                to = now.plusSeconds(691200).toString())
            val first = fixture.service.query(request)
            assertEquals(now.plusSeconds(60000).minusNanos(1).toString(), first.pageTo)
            assertEquals(now.plusSeconds(60000).toString(), first.nextFrom)
            assertEquals(listOf(31, 32).map { "$base/Observations($it)" }, first.items.single().samples.map { it.observation })
            val second = fixture.service.query(request.copy(pageFrom = first.nextFrom))
            assertEquals(first.nextFrom, second.pageFrom)
            assertEquals("$base/Observations(33)", second.items.single().samples.single().observation)
            assertThrows(ResponseStatusException::class.java) {
                fixture.service.query(request.copy(pageFrom = now.minusSeconds(1).toString()))
            }
        } finally { fixture.ontology.ontologyModel.close(); fixture.archive.close() }
    }

    @Test
    fun `aggregate aligns buckets averages fields and excludes end boundary`() {
        val fixture = fixture()
        try {
            for (id in 1..3) addStream(fixture, id, "°C", 0.0, now)
            addObservation(fixture, 1, 101, 10.0, now.minusSeconds(120))
            addObservation(fixture, 1, 102, 20.0, now.minusSeconds(110))
            addObservation(fixture, 2, 103, 40.0, now.minusSeconds(100))
            addObservation(fixture, 3, 104, 60.0, now.minusSeconds(90))
            addObservation(fixture, 1, 105, 100.0, now.minusSeconds(50))
            for (id in 1..3) addObservation(fixture, id, 110 + id, 999.0, now)
            val request = ObservationRequest(mode = "aggregate", metric = metric, from = now.minusSeconds(120).toString(), to = now.toString(),
                aggregation = ObservationAggregationRequest(60, listOf(
                    ObservationGroup(things = listOf("$base/Things(1)", "$base/Things(2)")),
                    ObservationGroup(things = listOf("$base/Things(3)")))))
            val response = fixture.service.query(request)
            val aggregation = response.aggregation!!
            assertEquals(1, aggregation.commonBucketCount)
            assertEquals(listOf(30.0, 60.0), aggregation.groups.map { it.mean })
            assertEquals(listOf(2, 1), aggregation.groups.map { it.fieldCount })
            assertTrue(response.items.isEmpty())
            assertEquals("unverified", response.historyCoverage)
            assertThrows(ResponseStatusException::class.java) { fixture.service.query(request.copy(aggregation =
                ObservationAggregationRequest(groups = listOf(ObservationGroup(things = listOf("urn:missing")))))) }
        } finally { fixture.ontology.ontologyModel.close(); fixture.archive.close() }
    }

    private data class Fixture(
        val ontology: Ontology, val service: ObservationService,
        val latest: MutableMap<String, StaLatestObservation>, val archive: Model
    )

    private fun fixture(): Fixture {
        val ontology = Ontology(ModelFactory.createOntologyModel(OntModelSpec.OWL_MEM))
        val archive = ModelFactory.createDefaultModel()
        val collector = Mockito.mock(StaObservationService::class.java) { invocation ->
            if (invocation.method.name.startsWith("readCombinedDataset")) {
                val dataset = DatasetFactory.create()
                dataset.addNamedModel("urn:jenavi:ontology", ontology.ontologyModel.baseModel)
                dataset.addNamedModel("urn:jenavi:archive", archive)
                val block = invocation.getArgument<(Dataset) -> Any?>(0)
                block(dataset)
            } else Mockito.RETURNS_DEFAULTS.answer(invocation)
        }
        val latest = mutableMapOf<String, StaLatestObservation>()
        Mockito.`when`(collector.latestObservations()).thenAnswer { latest.toMap() }
        Mockito.`when`(collector.collectionStatus()).thenReturn(StaCollectionStatus(true, "connected"))
        Mockito.`when`(collector.historyStart()).thenReturn(Instant.parse("2026-11-18T15:00:00Z"))
        Mockito.`when`(collector.archiveSamplingInterval()).thenReturn(null)
        val service = ObservationService(ontology, collector, CityService(CityRepository(ontology)), mapper)
        service.clock = Clock.fixed(now, ZoneOffset.UTC)
        return Fixture(ontology, service, latest, archive)
    }

    private fun addStream(
        fixture: Fixture, id: Int, unit: String, value: Double, time: Instant, measuredRoom: String? = null,
        installedRoom: String? = if (measuredRoom == null) room else null, name: String = "Sensor $id", thingId: Int = id,
    ) {
        fixture.ontology.writeTx { model ->
            val thing = model.createResource("$base/Things($thingId)")
                .addProperty(RDF.type, model.createResource(sta + "Thing"))
                .addProperty(model.createProperty(sta + "name"), name)
            model.createResource(room).addProperty(RDFS.label, "Test room")
            if (installedRoom != null) thing.addProperty(model.createProperty("https://paper.9bon.org/ontologies/citylink/1.0#locatedInCityObject"), model.createResource(installedRoom))
            val stream = model.createResource("$base/Datastreams($id)")
                .addProperty(RDF.type, model.createResource(sta + "Datastream"))
                .addProperty(model.createProperty(sta + "thing"), thing)
                .addProperty(model.createProperty(sta + "observedProperty"), model.createResource(metric))
            val resultType = mapper.createObjectNode().putArray("fields").addObject()
                .put("name", "temperature").put("definition", metric)
            resultType.putObject("uom").put("symbol", unit)
            stream.addProperty(model.createProperty(sta + "resultType"), """{"fields":[$resultType]}""")
            model.createResource(metric).addProperty(model.createProperty(sta + "name"), "Temperature")
            if (measuredRoom != null) {
                val feature = model.createResource("urn:test:feature:$id")
                    .addProperty(model.createProperty("https://paper.9bon.org/ontologies/citylink/1.0#representsCityObject"), model.createResource(measuredRoom))
                stream.addProperty(model.createProperty(sta + "proximateFeatureOfInterest"), feature)
            }
        }
        fixture.latest["$base/Datastreams($id)"] = StaLatestObservation("$base/Observations($id)",
            mapper.readTree("""{"temperature":$value}"""), time)
    }

    private fun addObservation(fixture: Fixture, stream: Int, id: Int, value: Double, time: Instant) {
        val mapped = StaObservationRdf.parse("$base/Datastreams($stream)",
            mapper.readTree("""{"id":$id,"phenomenonTime":"$time","result":{"temperature":$value}}"""))
        try {
            fixture.ontology.writeTx { it.add(mapped.model) }
            fixture.archive.add(mapped.model)
        } finally { mapped.model.close() }
    }
}
