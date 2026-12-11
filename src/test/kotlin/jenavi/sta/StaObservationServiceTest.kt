package jenavi.sta

import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import jenavi.Ontology
import org.apache.jena.dboe.base.block.FileMode
import org.apache.jena.dboe.base.file.Location
import org.apache.jena.query.QueryExecution
import org.apache.jena.query.QueryFactory
import org.apache.jena.riot.Lang
import org.apache.jena.riot.RDFParser
import org.apache.jena.tdb2.params.StoreParams
import org.apache.jena.tdb2.params.StoreParamsCodec
import org.apache.jena.vocabulary.RDF
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

// stop() waits on a non-interruptible lock, so only a separate thread can fail a hung run.
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class StaObservationServiceTest {
    @TempDir lateinit var temp: Path

    @Test
    fun `polls incrementally and restores the latest observation from its RDF archive`() {
        val sta = StaObservationRdf.NS
        val room = "urn:test:room"
        val root = "http://aidtlab.com:49711/FROST-Server/v2.0"
        val ontology = Ontology.createForStartup(false)
        ontology.writeTx { graph ->
            RDFParser.fromString("""
                @prefix sta: <$sta> .
                <$root/Datastreams(30)> a sta:Datastream ; sta:thing <$root/Things(97)> ;
                    sta:name "Server room air" ; sta:resultType '{"fields":[{"name":"temperature","uom":{"symbol":"°C"}}]}' .
                <$root/Things(97)> a sta:Thing ; sta:name "Server room sensor" ;
                    sta:hasLocation <$root/Locations(76)> ;
                    <https://paper.9bon.org/ontologies/citylink/1.0#locatedInCityObject> <$room> .
                <$root/Locations(76)> sta:location '{"type":"Point","coordinates":[128.91367722,35.12885463,32.3115]}' .
            """.trimIndent()).lang(Lang.TURTLE).parse(graph)
        }

        val newer = AtomicBoolean(false)
        val resumedCursor = AtomicBoolean(false)
        val lateArrival = AtomicBoolean(false)
        val requests = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v2.0/Datastreams") { exchange ->
            val body = if ("id gt 30" in exchange.requestURI.query) """{"value":[]}""" else """{"value":[{"id":30}]}"""
            val bytes = body.toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.createContext("/v2.0/Datastreams(30)/Observations") { exchange ->
            requests.incrementAndGet()
            val query = exchange.requestURI.query
            if ("id gt 83" in query) resumedCursor.set(true)
            val body = when {
                "id le" in query -> """{"value":[]}"""
                "id desc" in query -> """{"value":[{"id":80,"phenomenonTime":{"start":"2026-11-19T09:00:00Z"},"resultTime":"2026-11-19T09:00:01Z","validTime":"2026-11-19T09:00:00Z/2026-11-19T09:05:00Z","result":{"temperature":20.5}}]}"""
                "id gt 80" in query && newer.get() -> """
                    {"value":[
                      {"id":81,"phenomenonTime":{"start":"2026-11-19T09:01:00Z"},"result":{"temperature":21.5,"occupied":false}},
                      {"id":82,"phenomenonTime":{"start":"2026-11-19T08:59:00Z"},"result":{"temperature":20.0}}
                    ]}
                """.trimIndent()
                "id gt 82" in query && lateArrival.get() -> """{"value":[{"id":83,"phenomenonTime":"2026-11-19T08:58:00Z","result":{"temperature":19.0}}]}"""
                else -> """{"value":[]}"""
            }
            val bytes = body.toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val url = "http://127.0.0.1:${server.address.port}/v2.0"
        val path = testArchive("archive")
        fun service() = StaObservationService(
            ontology, ObjectMapper(), url, "", "", false, 1, path, startOnBoot = false
        ).apply { clock = Clock.fixed(Instant.parse("2026-11-19T09:30:00Z"), ZoneOffset.UTC) }
        val poller = service()
        try {
            poller.loadArchive()
            assertEquals(StaCollectionStatus(false, "disabled"), poller.collectionStatus())
            Thread.sleep(1100)
            assertEquals(0, requests.get())
            assertTrue(poller.enable().enabled)
            await { poller.roomReadings(room).devices.single().streams.single().result?.get("temperature")?.asDouble() == 20.5 }
            newer.set(true)
            await { ontology.readTx { it.listResourcesWithProperty(RDF.type, it.createResource(sta + "Observation")).toList().size == 3 } }
            val response = poller.roomReadings(room)
            val reading = response.devices.single().streams.single()
            assertEquals("$root/Datastreams(30)", reading.uri)
            assertEquals("$root/Things(97)", response.devices.single().uri)
            assertEquals(mapOf(room to 1), response.rooms)
            val point = response.points.single()
            assertEquals(room, point.room)
            assertEquals(374432.84, point.easting, 0.02)
            assertEquals(283066.81, point.northing, 0.02)
            assertEquals("2026-11-19T09:01:00Z", reading.time)
            assertEquals(21.5, reading.result?.get("temperature")?.asDouble())
            assertEquals(false, reading.result?.get("occupied")?.asBoolean())
            assertEquals("°C", reading.units["temperature"])
            ontology.readTx { graph ->
                val observation = graph.getResource("$root/Observations(81)")
                assertEquals(RDF.uri + "JSON", observation.getProperty(graph.createProperty(sta + "result")).literal.datatypeURI)
                assertTrue(graph.contains(observation, graph.createProperty(sta + "datastream"), graph.getResource("$root/Datastreams(30)")))
            }
            assertEquals(StaCollectionStatus(false, "disabled"), poller.disable())
            val previousRequests = requests.get()
            Thread.sleep(1100)
            assertEquals(previousRequests, requests.get())
            assertEquals(86400L, poller.apiStatus().memoryWindowSeconds)
            poller.clock = Clock.fixed(Instant.parse("2026-11-20T09:01:00Z"), ZoneOffset.UTC)
            poller.expireWindow()
            ontology.readTx { graph ->
                assertEquals(1, graph.listResourcesWithProperty(RDF.type, graph.createResource(sta + "Observation")).toList().size)
                listOf("", "/phenomenonTime", "/resultTime", "/validTime").forEach { suffix ->
                    assertTrue(!graph.containsResource(graph.createResource("$root/Observations(80)$suffix")))
                }
                assertTrue(graph.contains(graph.createResource("$root/Datastreams(30)"), RDF.type, graph.createResource(sta + "Datastream")))
            }
            poller.readCombinedDataset { dataset ->
                val query = QueryFactory.create("""
                    PREFIX sta: <$sta>
                    SELECT (COUNT(?observation) AS ?count) WHERE {
                      ?observation sta:datastream ?stream .
                      ?stream sta:name "Server room air" .
                    }
                """.trimIndent())
                QueryExecution.create(query, dataset).use {
                    assertEquals(3L, it.execSelect().nextSolution().getLiteral("count").long)
                }
            }
            poller.clock = Clock.fixed(Instant.parse("2026-11-20T09:02:00Z"), ZoneOffset.UTC)
            poller.expireWindow()
            assertEquals(21.5, poller.roomReadings(room).devices.single().streams.single().result?.get("temperature")?.asDouble())
        } catch (error: Throwable) {
            server.stop(0)
            throw error
        } finally {
            poller.stop()
        }

        ontology.writeTx { graph ->
            graph.removeAll(null, graph.createProperty(sta + "result"), null)
        }
        val restarted = service()
        try {
            restarted.clock = Clock.fixed(Instant.parse("2026-11-20T09:02:00Z"), ZoneOffset.UTC)
            restarted.restore()
            assertEquals(StaCollectionStatus(false, "disabled"), restarted.collectionStatus())
            assertEquals(21.5, restarted.roomReadings(room).devices.single().streams.single().result?.get("temperature")?.asDouble())
            assertEquals(0, ontology.readTx { it.listStatements(null, it.createProperty(sta + "result"), null as org.apache.jena.rdf.model.RDFNode?).toList().size })
            resumedCursor.set(false)
            lateArrival.set(true)
            restarted.enable()
            await { resumedCursor.get() }
            restarted.disable()
            assertEquals(0, ontology.readTx { it.listResourcesWithProperty(RDF.type, it.createResource(sta + "Observation")).toList().size })
            assertEquals(21.5, restarted.roomReadings(room).devices.single().streams.single().result?.get("temperature")?.asDouble())
            // Reopening the earlier window proves expiration kept every archived observation.
            restarted.clock = Clock.fixed(Instant.parse("2026-11-19T09:30:00Z"), ZoneOffset.UTC)
            restarted.restore()
            assertEquals(4, ontology.readTx { it.listResourcesWithProperty(RDF.type, it.createResource(sta + "Observation")).toList().size })
        } finally {
            restarted.stop()
            server.stop(0)
        }
    }

    @Test
    fun `automatically backfills remote streams and resumes the durable page checkpoint on restart`() {
        val root = "http://aidtlab.com:49711/FROST-Server/v2.0"
        val ontology = Ontology.createForStartup(false)
        val firstPages = AtomicInteger()
        val resumePages = AtomicInteger()
        val secondPageAvailable = AtomicBoolean(false)
        val liveAvailable = AtomicBoolean(false)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v2.0/Datastreams") { exchange ->
            val body = if ("id gt 101" in exchange.requestURI.query) """{"value":[]}""" else """{"value":[{"id":101}]}"""
            val bytes = body.toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        fun row(id: Int, at: String) = """{"value":[{"id":$id,"phenomenonTime":"$at","result":$id}]}"""
        server.createContext("/v2.0/Datastreams(101)/Observations") { exchange ->
            val query = exchange.requestURI.query
            var status = 200
            val response = when {
                "phenomenonTime ge 2026-11-18T15:00:00Z" !in query -> {
                    status = 400
                    """{"value":[]}"""
                }
                "id le 12" in query && "id gt 11" in query -> {
                    if (secondPageAvailable.get()) {
                        resumePages.incrementAndGet()
                        row(12, "2026-11-19T09:00:00Z")
                    } else {
                        status = 503
                        """{"value":[]}"""
                    }
                }
                "id le 12" in query -> {
                    firstPages.incrementAndGet()
                    row(11, "2026-11-18T15:00:00Z")
                }
                "id desc" in query -> row(12, "2026-11-19T09:00:00Z")
                "id gt 12" in query && liveAvailable.get() -> row(13, "2026-11-19T09:03:00Z")
                else -> """{"value":[]}"""
            }
            val bytes = response.toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val rest = "http://127.0.0.1:${server.address.port}/v2.0"
        val path = testArchive("history")
        // Observation 11 sits at the history start and must be older than the 24-hour memory window.
        fun service() = StaObservationService(ontology, ObjectMapper(), rest, "", "", false, 1, path)
            .apply { clock = Clock.fixed(Instant.parse("2026-11-19T16:00:00Z"), ZoneOffset.UTC) }
        fun archived(current: StaObservationService, id: Int) = current.readArchive {
            it.contains(it.createResource("$root/Observations($id)"), RDF.type,
                it.createResource(StaObservationRdf.NS + "Observation"))
        }
        try {
            val first = service()
            try {
                first.loadArchive()
                assertTrue(first.collectionStatus().enabled)
                await { archived(first, 11) && archived(first, 12) }
                assertTrue(!ontology.readTx { it.containsResource(it.createResource("$root/Observations(11)")) })
                liveAvailable.set(true)
                await { archived(first, 13) }
            } finally {
                first.stop()
            }
            secondPageAvailable.set(true)
            val restarted = service()
            try {
                restarted.loadArchive()
                await { resumePages.get() == 1 }
                assertEquals(1, firstPages.get())
                assertEquals(Instant.parse("2026-11-18T15:00:00Z"), restarted.historyStart())
                assertTrue(archived(restarted, 11) && archived(restarted, 13))
                assertEquals("13", restarted.latestObservations().values.single().result.asText())
            } finally {
                restarted.stop()
            }
        } finally {
            server.stop(0)
        }
    }

    private fun testArchive(name: String): String {
        val path = Files.createDirectories(temp.resolve(name)).toString()
        // Direct I/O lets JUnit remove the files after closing TDB2 on Windows.
        StoreParamsCodec.write(Location.create(path), StoreParams.builder().fileMode(FileMode.direct).build())
        return path
    }

    private fun await(check: () -> Boolean) {
        val end = System.nanoTime() + 12_000_000_000
        while (!check()) {
            kotlin.check(System.nanoTime() < end) { "STA polling did not finish" }
            Thread.sleep(50)
        }
    }
}
