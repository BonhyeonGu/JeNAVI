package jenavi.mcp

import jenavi.sta.StaObservationService
import org.apache.jena.query.Dataset
import org.apache.jena.query.DatasetFactory
import org.apache.jena.system.Txn
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock

class McpEntityInspectorTest {
    private fun fixture(block: (McpEntityInspector) -> Unit) {
        val dataset = DatasetFactory.createTxnMem()
        try {
            Txn.executeWrite(dataset) {
                val model = dataset.defaultModel
                val room = model.createResource("urn:room")
                val attribute = model.createResource("urn:area")
                val city = "https://dataset-dl.liris.cnrs.fr/rdf-owl-urban-data-ontologies/Ontologies/CityGML/2.0/"
                room.addProperty(model.createProperty(city + "core#AbstractCityObject.abstractGenericAttribute"), attribute)
                attribute.addProperty(model.createProperty("http://www.w3.org/2004/02/skos/core#altLabel"), "Dimensions.Area")
                attribute.addProperty(model.createProperty(city + "generics#StringAttribute.value"), "64.61")
                room.addProperty(model.createProperty("urn:geometry"), "x".repeat(400))
                room.addProperty(model.createProperty("urn:label"), model.createLiteral("방", "ko"))
                model.createResource("urn:sensor").addProperty(model.createProperty("urn:locatedIn"), room)
            }
            val sta = mock(StaObservationService::class.java) { invocation ->
                if (invocation.method.name.startsWith("readCombinedDataset")) {
                    @Suppress("UNCHECKED_CAST")
                    val callback = invocation.arguments[0] as (Dataset) -> Any
                    Txn.calculateRead(dataset) { callback(dataset) }
                } else null
            }
            block(McpEntityInspector(sta))
        } finally { dataset.close() }
    }

    @Test
    fun `reveals named attributes without inventing units and preserves RDF terms`() = fixture { inspector ->
        val description = inspector.describe("urn:room", 100)
        assertEquals(true, description["found"])
        val attributes = description["genericAttributes"] as McpEntityInspector.Section
        val area = attributes.items.single()
        assertEquals("Dimensions.Area", area["name"]!!["value"])
        assertEquals("64.61", area["value"]!!["value"])
        assertEquals("http://www.w3.org/2001/XMLSchema#string", area["value"]!!["datatype"])
        assertFalse(area.containsKey("unit"))
        val outgoing = description["outgoing"] as McpEntityInspector.Section
        assertFalse(outgoing.truncated)
        val geometry = outgoing.items.single { it["predicate"]!!["value"] == "urn:geometry" }["value"]!!
        assertEquals(true, geometry["truncated"])
        assertEquals(400, geometry["originalLength"])
        assertEquals(256, (geometry["value"] as String).length)
        assertEquals("ko", outgoing.items.single { it["predicate"]!!["value"] == "urn:label" }["value"]!!["language"])
        val incoming = description["incoming"] as McpEntityInspector.Section
        assertEquals("urn:sensor", incoming.items.single()["subject"]!!["value"])
    }

    @Test
    fun `selects named attributes safely while preserving entity existence and omitting unrelated links`() = fixture { inspector ->
        val selected = inspector.describe("urn:room", 5, "Dimensions.Area")
        assertEquals("64.61", (selected["genericAttributes"] as McpEntityInspector.Section).items.single()["value"]!!["value"])
        val missing = inspector.describe("urn:room", 5, "Dimensions.Perimeter")
        assertEquals(true, missing["found"])
        assertTrue((missing["genericAttributes"] as McpEntityInspector.Section).items.isEmpty())
        assertFalse(missing.containsKey("incoming"))
        assertFalse(selected.containsKey("outgoing"))
        val escaped = inspector.describe("urn:room", 5, "\" ) } UNION { ?s ?p ?o } #")
        assertTrue((escaped["genericAttributes"] as McpEntityInspector.Section).items.isEmpty())
        assertThrows(IllegalArgumentException::class.java) { inspector.describe("urn:room", 5, " ") }
    }

    @Test
    fun `property discovery omits values and related entities while exposing names and datatypes`() = fixture { inspector ->
        val result = inspector.properties("urn:room", 100)
        assertEquals(true, result["found"])
        assertFalse(result.containsKey("outgoing"))
        val attributes = result["genericAttributes"] as McpEntityInspector.Section
        val attribute = attributes.items.single()
        assertEquals("Dimensions.Area", attribute["name"]!!["value"])
        assertEquals("http://www.w3.org/2001/XMLSchema#string", attribute["datatype"]!!["value"])
        assertFalse(attribute.containsKey("value"))
        assertFalse(attribute.containsKey("unit"))
        val properties = result["predicates"] as McpEntityInspector.Section
        assertTrue(properties.items.any { it["predicate"]!!["value"] == "urn:locatedIn" && it["direction"]!!["value"] == "incoming" })
        assertTrue(properties.items.none { it.containsKey("term") || it.containsKey("subject") })
        assertTrue((inspector.properties("urn:room", 1)["predicates"] as McpEntityInspector.Section).truncated)
        assertEquals(false, inspector.properties("urn:missing", 10)["found"])
    }

    @Test
    fun `limits sections independently and distinguishes missing resources`() = fixture { inspector ->
        val description = inspector.describe("urn:room", 1)
        assertTrue((description["outgoing"] as McpEntityInspector.Section).truncated)
        assertFalse((description["incoming"] as McpEntityInspector.Section).truncated)
        assertEquals(1, (description["genericAttributes"] as McpEntityInspector.Section).items.size)
        assertEquals(false, inspector.describe("urn:missing", 10)["found"])
        assertThrows(IllegalArgumentException::class.java) { inspector.describe("not an IRI", 10) }
        assertThrows(IllegalArgumentException::class.java) { inspector.describe("urn:room", 0) }
    }
}
