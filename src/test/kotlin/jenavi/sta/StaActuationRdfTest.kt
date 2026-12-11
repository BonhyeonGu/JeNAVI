package jenavi.sta

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.apache.jena.vocabulary.RDF
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class StaActuationRdfTest {
    private val mapper = jacksonObjectMapper()
    private val base = "https://example.test/v2.0"
    private val ns = StaActuationRdf.NS

    @Test
    fun `definitions join shared actuator to physical Thing without copying connection metadata`() {
        val row = mapper.readTree("""{"id":12,"name":"light","taskingParameters":{"type":"DataRecord"},
            "properties":{"password":"secret"},"Actuator":{"id":3,"name":"controller","metadata":"secret"},
            "Thing":{"id":20,"name":"Room light","properties":{"token":"secret"}},
            "ActuatableProperties":[{"id":7,"name":"brightness"}]}""")
        val model = StaActuationRdf.definitions(listOf(row), base)
        try {
            val cap = model.createResource("$base/TaskingCapabilities(12)")
            assertTrue(model.contains(cap, model.createProperty(ns + "thing"), model.createResource("$base/Things(20)")))
            assertTrue(model.contains(cap, model.createProperty(ns + "actuator"), model.createResource("$base/Actuators(3)")))
            assertTrue(model.contains(cap, model.createProperty(ns + "actuatableProperty"), model.createResource("$base/ObservedProperties(7)")))
            assertFalse(model.contains(null, model.createProperty(ns + "properties")))
            assertFalse(model.contains(null, model.createProperty(ns + "metadata")))
        } finally { model.close() }
    }

    @Test
    fun `tasks preserve command payload and map status and both time forms`() {
        val row = mapper.readTree("""{"id":55,"taskingParameters":{"brightness":0},"status":"COMPLETED",
            "TaskingCapability":{"id":12},"creationTime":"2026-11-19T00:00:00Z",
            "runTime":{"start":"2026-11-19T00:00:01Z","end":"2026-11-19T00:00:02Z"},"runLog":{"ok":true}}""")
        val model = StaActuationRdf.task(row, base)
        try {
            val task = model.createResource("$base/Tasks(55)")
            assertEquals("{\"brightness\":0}", task.getProperty(model.createProperty(ns + "taskingParameters")).string)
            assertEquals(ns + "completed", task.getPropertyResourceValue(model.createProperty(ns + "status")).uri)
            assertTrue(model.contains(model.createResource(task.uri + "/creationTime"), RDF.type, model.createResource(ns + "TimeInstant")))
            assertTrue(model.contains(model.createResource(task.uri + "/runTime"), RDF.type, model.createResource(ns + "TimePeriod")))
            assertEquals("{\"ok\":true}", task.getProperty(model.createProperty(ns + "runLog")).string)
        } finally { model.close() }
    }

    @Test
    fun `missing status is not guessed and invalid identifiers or intervals are rejected`() {
        val row = mapper.readTree("""{"id":55,"taskingParameters":{},"TaskingCapability":{"id":12}}""")
        StaActuationRdf.task(row, base).let { model ->
            try { assertFalse(model.contains(null, model.createProperty(ns + "status"))) } finally { model.close() }
        }
        for (extra in listOf("\"status\":\"invented\"", "\"creationTime\":\"2026-11-19T00:00:00Z/2026-11-20T00:00:00Z\"",
            "\"runTime\":\"2026-11-20T00:00:00Z/2026-11-19T00:00:00Z\"")) {
            val invalid = mapper.readTree("""{"id":55,"taskingParameters":{},"TaskingCapability":{"id":12},$extra}""")
            assertThrows(IllegalArgumentException::class.java) { StaActuationRdf.task(invalid, base) }
        }
        assertThrows(IllegalArgumentException::class.java) { StaActuationRdf.task(row, "https://user:secret@example.test/v2.0") }
    }
}
