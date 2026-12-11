package jenavi.sta

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.apache.jena.rdf.model.Model
import org.apache.jena.rdf.model.ModelFactory
import org.apache.jena.vocabulary.RDF
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.net.URI
import java.time.Instant

class StaObservationRdfTests {
    private val json = jacksonObjectMapper()
    private val base = "http://example.test/FROST-Server/v2.0"
    private val stream = "$base/Datastreams(19)"
    private val ns = StaObservationRdf.NS
    private fun Model.withModel(block: (Model) -> Unit) {
        try { block(this) } finally { close() }
    }

    @Test
    fun `compound results and period times survive RDF and duplicate conversion`() {
        val input = json.readTree("""{
          "id": 123, "phenomenonTime": {"start":"2026-11-19T10:00:00.123456789Z","end":"2026-11-19T10:01:00Z"},
          "resultTime": {"start":"2026-11-19T10:01:01Z"},
          "validTime": {"start":"2026-11-19T10:00:00Z","end":"2026-11-19T10:02:00Z"},
          "result":{"temperature":21.5,"category":"p","active":true,"samples":[1,null,"가"]},
          "properties":{"quality":"checked"}, "ProximateFeatureOfInterest":{"id":49}
        }""")
        val first = StaObservationRdf.parse(stream, input)
        val second = StaObservationRdf.parse(stream, input)
        first.model.withModel { model ->
            second.model.withModel { duplicate ->
                val subject = model.getResource(first.uri)
                val result = subject.getRequiredProperty(model.createProperty(ns + "result")).literal
                assertEquals(RDF.uri + "JSON", result.datatypeURI)
                assertEquals(input["result"], json.readTree(result.lexicalForm))
                assertEquals(input["result"], first.result)
                assertEquals(Instant.parse("2026-11-19T10:01:00Z"), first.timestamp)
                val period = model.getResource(first.uri + "/phenomenonTime")
                assertTrue(period.hasProperty(RDF.type, model.createResource(ns + "TimePeriod")))
                assertEquals("2026-11-19T10:00:00.123456789Z", period.getRequiredProperty(model.createProperty(ns + "start")).string)
                assertEquals("$base/Features(49)", subject.getRequiredProperty(model.createProperty(ns + "proximateFeatureOfInterest")).resource.uri)
                assertEquals(input["properties"], json.readTree(subject.getRequiredProperty(model.createProperty(ns + "properties")).string))
                val size = model.size()
                model.add(duplicate)
                assertEquals(size, model.size())
            }
        }
    }

    @Test
    fun `legacy times and scalar JSON preserve value types`() {
        for (value in listOf("12345678901234567890", "1.25", "true", "\"p\"", "null", "[2,3]")) {
            val input = json.readTree("""{"@iot.id":1,"phenomenonTime":"2026-11-19T19:00:00+09:00","result":$value}""")
            StaObservationRdf.parse(stream, input).model.withModel { model ->
                val result = model.getResource("$base/Observations(1)").getRequiredProperty(model.createProperty(ns + "result")).literal
                assertEquals(json.readTree(value), json.readTree(result.lexicalForm))
            }
        }
        val interval = json.readTree("""{"id":2,"phenomenonTime":"2026-11-19T10:00:00Z/2026-11-19T11:00:00Z","result":false}""")
        val converted = StaObservationRdf.parse(stream, interval)
        converted.model.withModel { assertEquals("2026-11-19T11:00:00Z", converted.time) }
    }

    @Test
    fun `entity IDs cannot escape the collection URI`() {
        val uri = StaObservationRdf.entityUri(base, "Observations", json.readTree("\"a')/../../Things(9)?x=#\""))
        assertNull(URI(uri).rawQuery)
        assertNull(URI(uri).rawFragment)
        assertTrue(uri.startsWith("$base/Observations('"))
        assertTrue(uri.contains("%2F"))
        assertNotEquals(StaObservationRdf.entityUri(base, "Observations", json.readTree("1")),
            StaObservationRdf.entityUri(base, "Observations", json.readTree("\"1\"")))
        for (value in listOf("null", "true", "1.5", "{}", "[]", "\"\"")) {
            assertThrows(IllegalArgumentException::class.java) { StaObservationRdf.entityUri(base, "Observations", json.readTree(value)) }
        }
        assertThrows(IllegalArgumentException::class.java) { StaObservationRdf.entityUri("http://user:secret@example.test/v2.0", "Observations", json.readTree("1")) }
    }

    @Test
    fun `malformed observations fail before they can change a destination model`() {
        val cases = listOf(
            """{"id":1,"result":2}""",
            """{"id":1,"phenomenonTime":{"end":"2026-11-19T10:00:00Z"},"result":2}""",
            """{"id":1,"phenomenonTime":{"start":"2026-11-19T11:00:00Z","end":"2026-11-19T10:00:00Z"},"result":2}""",
            """{"id":1,"phenomenonTime":"2026-11-19T10:00:00Z"}""",
            """{"id":1,"phenomenonTime":"2026-11-19T10:00:00Z","result":2,"properties":[]}"""
        )
        ModelFactory.createDefaultModel().withModel { destination ->
            for (input in cases) {
                assertThrows(RuntimeException::class.java) { destination.add(StaObservationRdf.parse(stream, json.readTree(input)).model) }
            }
            assertEquals(0, destination.size())
        }
    }
}
