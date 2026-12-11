package jenavi.v1

import jenavi.Ontology
import jenavi.city.CityBuildingParts
import jenavi.city.CityRepository
import jenavi.city.CityService
import org.apache.jena.ontology.OntModelSpec
import org.apache.jena.rdf.model.ModelFactory
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.StringReader

class EntityOpeningsTest {
    @Test
    fun `door and window search follows boundary duality to adjoining rooms and keeps unlinked openings`() {
        val model = ModelFactory.createOntologyModel(OntModelSpec.OWL_MEM)
        try {
            model.read(StringReader("""
                @prefix ig: <${CityRepository.IGML}> .
                @prefix bldg: <${CityBuildingParts.BLDG}> .
                @prefix skos: <http://www.w3.org/2004/02/skos/core#> .
                <https://example.test/indoor/lab/features> a ig:IndoorFeatures ; ig:name "Lab" ; ig:primalSpaceFeatures <urn:primal> .
                <urn:primal> ig:cellSpaceMember <urn:cell1>, <urn:cell2> .
                <urn:cell1> a ig:CellSpace ; ig:name "모니터룸1" ; ig:duality <urn:state1> ; ig:externalReference <urn:roomRef1> .
                <urn:cell2> a ig:CellSpace ; ig:name "모니터룸2" ; ig:duality <urn:state2> ; ig:externalReference <urn:roomRef2> .
                <urn:roomRef1> ig:uri "urn:room1" .
                <urn:roomRef2> ig:uri <urn:room2> .
                <urn:room1> a bldg:Room . <urn:room2> a bldg:Room .
                <urn:state1> a ig:State ; ig:duality <urn:cell1> ; ig:connects <urn:doorTransition>, <urn:windowTransition> .
                <urn:state2> a ig:State ; ig:connects <urn:doorTransition> .
                <urn:door> a bldg:Door ; skos:altLabel "Shared door" .
                <urn:window> a bldg:Window ; skos:prefLabel "Room window" .
                <urn:unlinked> a bldg:Door ; skos:altLabel "Unlinked door" .
                <urn:doorBoundary> a ig:ConnectionBoundary ; ig:duality <urn:doorTransition> ; ig:externalReference <urn:doorRef> .
                <urn:doorRef> ig:uri "urn:door" .
                <urn:doorTransition> a ig:Transition ; ig:duality <urn:doorBoundary> ; ig:connects <urn:state1>, <urn:state2> .
                <urn:windowBoundary> a ig:ConnectionBoundary ; ig:externalReference <urn:windowRef> .
                <urn:windowRef> ig:uri <urn:window> .
                <urn:windowTransition> a ig:Transition ; ig:duality <urn:windowBoundary> ; ig:connects <urn:state1> .
            """.trimIndent()), null, "TURTLE")
            val ontology = Ontology(model)
            val service = EntityService(ontology, CityService(CityRepository(ontology)))
            val room = service.search(q = "모니터룸1", type = "space").items.single()
            val door = service.search(type = "door", space = room.id).items.single()
            assertEquals("urn:door", door.id)
            assertEquals("Shared door", door.name)
            assertEquals(setOf("urn:room1", "urn:room2"), door.relatedSpaces.map { it.id }.toSet())
            assertTrue(door.installedSpaces.isEmpty())
            assertEquals("urn:door", service.search(type = "door", space = "urn:cell2").items.single().id)
            assertEquals("urn:door", service.search(type = "door", building = "lab").items.single().id)
            assertEquals("urn:window", service.search(type = "window", space = room.id).items.single().id)
            assertTrue(service.search(type = "window", space = "urn:room2").items.isEmpty())
            val allDoors = service.search(type = "door")
            assertEquals(2, allDoors.total)
            assertTrue(allDoors.items.single { it.id == "urn:unlinked" }.relatedSpaces.isEmpty())
        } finally { model.close() }
    }
}
