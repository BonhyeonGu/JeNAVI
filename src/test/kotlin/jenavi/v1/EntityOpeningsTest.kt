package jenavi.v1

import com.fasterxml.jackson.databind.ObjectMapper
import jenavi.Ontology
import jenavi.city.CityBuildingParts
import jenavi.city.CityRepository
import jenavi.city.CityService
import jenavi.mcp.McpEntitySummary
import jenavi.spatial.ProximityRequest
import jenavi.spatial.ProximityService
import jenavi.sta.StaObservationService
import org.apache.jena.ontology.OntModelSpec
import org.apache.jena.query.Dataset
import org.apache.jena.query.DatasetFactory
import org.apache.jena.rdf.model.ModelFactory
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import java.io.StringReader

class EntityOpeningsTest {
    private val city = "https://example.test/city/lab_pre"
    private val door = "$city#GML_door"
    private val linkedWindow = "$city#GML_roomWindow"
    private val unlinkedWindow = "$city#GML_3lEqUasdb3rAwPgbLelIfb"
    private val unlinkedDoor = "$city#GML_unlinkedDoor"
    private val doorWithoutGeometry = "$city#GML_doorWithoutGeometry"
    private val foreignCity = "https://example.test/city/lab-extension_pre"

    @Test
    fun `opening search follows boundary duality to adjoining rooms`() = fixture { service, _, _ ->
        val room = service.search(q = "모니터룸1", type = "space").items.single()
        val adjoiningDoor = service.search(type = "door", space = room.id).items.single()
        assertEquals(door, adjoiningDoor.id)
        assertEquals(setOf("urn:room1", "urn:room2"), adjoiningDoor.relatedSpaces.map { it.id }.toSet())
        assertTrue(adjoiningDoor.installedSpaces.isEmpty())
        assertEquals(door, service.search(type = "door", space = "urn:cell2").items.single().id)
        assertEquals(linkedWindow, service.search(type = "window", space = room.id).items.single().id)
        assertTrue(service.search(type = "window", space = "urn:room2", building = "lab").items.isEmpty())
    }

    @Test
    fun `building without a CityGML model has no opening candidates`() = fixture { service, proximity, _ ->
        val adjoining = service.search(type = "window", space = "urn:cellWithoutCityModel").items.single()
        assertEquals("$foreignCity#window", adjoining.id)
        assertEquals(EntityReference("lab-extension", "Lab extension"), adjoining.building)
        assertEquals(0, service.search(type = "window", building = "no-city-model").total)
        assertEquals(0, proximity.nearby(ProximityRequest(coordinates = listOf(200000.0, 500000.0),
            crs = "EPSG:5186", targetType = "window", building = "no-city-model")).candidateCount)
    }

    @Test
    fun `building search and proximity use the same opening candidates`() = fixture { service, proximity, _ ->
        val candidates = mapOf("window" to setOf(linkedWindow, unlinkedWindow),
            "door" to setOf(door, unlinkedDoor, doorWithoutGeometry))
        for ((type, expected) in candidates) {
            val search = service.search(type = type, building = "lab")
            val nearby = proximity.nearby(ProximityRequest(coordinates = listOf(200000.0, 500000.0),
                crs = "EPSG:5186", targetType = type, building = "lab"))

            assertEquals(expected, search.items.map { it.id }.toSet())
            assertEquals(search.total, nearby.candidateCount)
            assertEquals(expected - doorWithoutGeometry, nearby.items.map { it.id }.toSet())
            assertEquals(if (type == "door") 1 else 0, nearby.excludedCount)
            assertTrue(search.items.all { it.building == EntityReference("lab", "Lab") })
            assertTrue(search.items.single { it.id in setOf(unlinkedWindow, unlinkedDoor) }.relatedSpaces.isEmpty())
        }
        val windows = service.search(type = "window", building = "lab").items.associateBy { it.id }
        assertEquals(EntityReference("$city#floor1", "1F"), windows.getValue(linkedWindow).floor)
        assertNull(windows.getValue(unlinkedWindow).floor)
        assertEquals(setOf(linkedWindow), service.search(type = "window", building = "lab", floor = "1F")
            .items.map { it.id }.toSet())
    }

    @Test
    fun `opening names agree across search description and proximity and local IDs are aliases`() =
        fixture { service, proximity, summary ->
            for ((id, name) in mapOf(door to "SSD12:SSD12:899924", unlinkedWindow to "SSW2:SSW2:901643")) {
                val found = service.search(id = id).items.single()
                val nearby = proximity.nearby(ProximityRequest(coordinates = listOf(200000.0, 500000.0),
                    crs = "EPSG:5186", targetIds = listOf(id))).items.single()
                assertEquals(name, found.name)
                assertEquals(name, summary.summarize(id)["name"])
                assertEquals(name, nearby.name)
                assertTrue(id.substringAfter('#') in found.aliases)
            }
            for (q in listOf("SSW2", unlinkedWindow.substringAfter('#'))) {
                assertEquals(unlinkedWindow, service.search(q = q, type = "window", building = "lab").items.single().id)
            }
        }

    private fun fixture(block: (EntityService, ProximityService, McpEntitySummary) -> Unit) {
        val model = ModelFactory.createOntologyModel(OntModelSpec.OWL_MEM)
        try {
            model.read(StringReader("""
                @prefix ig: <${CityRepository.IGML}> .
                @prefix core: <${CityRepository.CITY_CORE}> .
                @prefix bldg: <${CityBuildingParts.BLDG}> .
                @prefix skos: <http://www.w3.org/2004/02/skos/core#> .
                @prefix geo: <http://www.opengis.net/ont/geosparql#> .
                <$city#model> a core:CityModel ; core:CityModel.cityObjectMember <$city#floor1> .
                <$city#floor1> a bldg:BuildingPart ; skos:altLabel "1F" ;
                    bldg:AbstractBuilding.interiorRoom <urn:room1>, <urn:room2> .
                <$foreignCity#model> a core:CityModel .
                <https://example.test/indoor/lab/features> a ig:IndoorFeatures ; ig:name "Lab" ; ig:primalSpaceFeatures <urn:primal> .
                <https://example.test/indoor/lab-extension/features> a ig:IndoorFeatures ; ig:name "Lab extension" .
                <https://example.test/indoor/no-city-model/features> a ig:IndoorFeatures ; ig:name "No city model" ;
                    ig:primalSpaceFeatures <urn:primalWithoutCityModel> .
                <urn:primal> ig:cellSpaceMember <urn:cell1>, <urn:cell2> .
                <urn:primalWithoutCityModel> ig:cellSpaceMember <urn:cellWithoutCityModel> .
                <urn:cellWithoutCityModel> a ig:CellSpace ; ig:duality <urn:stateWithoutCityModel> .
                <urn:cell1> a ig:CellSpace ; ig:name "모니터룸1" ; ig:duality <urn:state1> ; ig:externalReference <urn:roomRef1> .
                <urn:cell2> a ig:CellSpace ; ig:name "모니터룸2" ; ig:duality <urn:state2> ; ig:externalReference <urn:roomRef2> .
                <urn:roomRef1> ig:uri "urn:room1" .
                <urn:roomRef2> ig:uri <urn:room2> .
                <urn:room1> a bldg:Room . <urn:room2> a bldg:Room .
                <urn:state1> a ig:State ; ig:duality <urn:cell1> ; ig:connects <urn:doorTransition>, <urn:windowTransition> .
                <urn:state2> a ig:State ; ig:connects <urn:doorTransition> .
                <$door> a bldg:Door ; skos:prefLabel "GML_door" ;
                    skos:altLabel "SSD12:SSD12:899924" ; geo:hasGeometry <urn:openingGeometry> .
                <$linkedWindow> a bldg:Window ; geo:hasGeometry <urn:openingGeometry> .
                <$unlinkedWindow> a bldg:Window ; skos:prefLabel "GML_3lEqUasdb3rAwPgbLelIfb" ;
                    skos:altLabel "SSW2:SSW2:901643" ; geo:hasGeometry <urn:openingGeometry> .
                <$unlinkedDoor> a bldg:Door ; geo:hasGeometry <urn:openingGeometry> .
                <$doorWithoutGeometry> a bldg:Door .
                <$foreignCity#window> a bldg:Window ; geo:hasGeometry <urn:openingGeometry> .
                <urn:openingGeometry> geo:asWKT "<http://www.opengis.net/def/crs/EPSG/0/5186> POINT (200001 500000)" .
                <urn:doorBoundary> a ig:ConnectionBoundary ; ig:duality <urn:doorTransition> ; ig:externalReference <urn:doorRef> .
                <urn:doorRef> ig:uri "$door" .
                <urn:doorTransition> a ig:Transition ; ig:duality <urn:doorBoundary> ; ig:connects <urn:state1>, <urn:state2> .
                <urn:windowBoundary> a ig:ConnectionBoundary ; ig:externalReference <urn:windowRef> .
                <urn:windowRef> ig:uri <$linkedWindow> .
                <urn:windowTransition> a ig:Transition ; ig:duality <urn:windowBoundary> ; ig:connects <urn:state1> .
                <urn:foreignWindowBoundary> a ig:ConnectionBoundary ; ig:externalReference <urn:foreignWindowRef> .
                <urn:foreignWindowRef> ig:uri <$foreignCity#window> .
                <urn:foreignWindowTransition> a ig:Transition ; ig:duality <urn:foreignWindowBoundary> ;
                    ig:connects <urn:state2>, <urn:stateWithoutCityModel> .
            """.trimIndent()), null, "TURTLE")
            val ontology = Ontology(model)
            val cities = CityService(CityRepository(ontology))
            val entities = EntityService(ontology, cities)
            val mapper = ObjectMapper()
            val dataset = DatasetFactory.create(model.baseModel)
            val sta = Mockito.mock(StaObservationService::class.java) { invocation ->
                if (invocation.method.name.startsWith("readCombinedDataset")) {
                    invocation.getArgument<(Dataset) -> Any>(0)(dataset)
                } else Mockito.RETURNS_DEFAULTS.answer(invocation)
            }
            block(entities, ProximityService(ontology, cities, mapper), McpEntitySummary(sta, entities, mapper))
        } finally { model.close() }
    }
}
