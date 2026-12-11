package jenavi.spatial

import com.fasterxml.jackson.databind.ObjectMapper
import jenavi.Ontology
import jenavi.city.CityRepository
import jenavi.city.CityService
import jenavi.sta.StaObservationRdf
import org.apache.jena.ontology.OntModelSpec
import org.apache.jena.rdf.model.ModelFactory
import org.apache.jena.vocabulary.RDF
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.web.server.ResponseStatusException

class ProximityServiceTest {
    private val bldg = "https://dataset-dl.liris.cnrs.fr/rdf-owl-urban-data-ontologies/Ontologies/CityGML/2.0/building#"
    private val geo = "http://www.opengis.net/ont/geosparql#"
    private val ig = "https://paper.9bon.org/ontologies/indoorgml/1.1#"
    private fun fixture(block: (org.apache.jena.ontology.OntModel, ProximityService) -> Unit) {
        val model = ModelFactory.createOntologyModel(OntModelSpec.OWL_MEM)
        try {
            val ontology = Ontology(model)
            block(model, ProximityService(ontology, CityService(CityRepository(ontology)), ObjectMapper()))
        } finally { model.close() }
    }
    private fun geometry(model: org.apache.jena.rdf.model.Model, id: String, type: String, wkt: String) {
        val source = model.createResource("$id-geometry")
            .addProperty(model.createProperty(geo + "asWKT"), "<http://www.opengis.net/def/crs/EPSG/0/5186> $wkt")
        model.createResource(id).addProperty(RDF.type, model.createResource(bldg + type))
            .addProperty(model.createProperty(geo + "hasGeometry"), source)
    }

    @Test fun `ranks nearest geometry rather than target centroid and excludes missing geometry`() = fixture { model, service ->
        geometry(model, "urn:wide", "Window", "LINESTRING (2 0, 100 0)")
        geometry(model, "urn:small", "Window", "POINT (5 0)")
        model.createResource("urn:missing").addProperty(RDF.type, model.createResource(bldg + "Window"))
        val result = service.nearby(ProximityRequest(coordinates = listOf(0.0, 0.0), crs = "EPSG:5186", targetType = "window"))
        assertEquals(listOf("urn:wide", "urn:small"), result.items.map { it.id })
        assertEquals(2.0, result.items.first().distanceMeters, 1e-8)
        assertEquals(1, result.excludedCount)
        assertEquals(3, result.candidateCount)
        assertEquals(listOf("urn:wide-geometry"), result.items.first().geometrySourceIds)
    }

    @Test fun `building resolves geometry through building parts and boundary surfaces`() = fixture { model, service ->
        val building = model.createResource("urn:building").addProperty(RDF.type, model.createResource(bldg + "Building"))
        building.addProperty(model.createProperty(bldg + "AbstractBuilding.consistsOfBuildingPart"), model.createResource("urn:part"))
        model.createResource("urn:part").addProperty(model.createProperty(bldg + "AbstractBuilding.boundedBy"), model.createResource("urn:wall"))
        geometry(model, "urn:wall", "WallSurface", "LINESTRING (10 0, 10 20)")
        val result = service.nearby(ProximityRequest(coordinates = listOf(0.0, 0.0), crs = "EPSG:5186", targetType = "building"))
        assertEquals("urn:building", result.items.single().id)
        assertEquals(10.0, result.items.single().distanceMeters, 1e-8)
    }

    @Test fun `indoor origin follows declared city reference instead of fetching URI`() = fixture { model, service ->
        geometry(model, "urn:room", "Room", "POINT (0 0)")
        geometry(model, "urn:door", "Door", "POINT (3 4)")
        model.createResource("urn:cell").addProperty(model.createProperty(ig + "externalReference"), model.createResource("urn:ref"))
        model.createResource("urn:ref").addProperty(model.createProperty(ig + "uri"), "urn:room")
        val result = service.nearby(ProximityRequest(originId = "urn:cell", targetType = "door"))
        assertEquals(5.0, result.items.single().distanceMeters, 1e-8)
        assertEquals(listOf("urn:room-geometry"), result.origin.sourceIds)
        assertTrue(service.nearby(ProximityRequest(originId = "urn:cell", targetType = "room")).items.isEmpty())
    }

    @Test fun `sensor locations support geographic input but never invent elevation`() = fixture { model, service ->
        val sta = StaObservationRdf.NS
        val thing = model.createResource("urn:sensor").addProperty(RDF.type, model.createResource(sta + "Thing"))
        model.createResource("urn:stream").addProperty(RDF.type, model.createResource(sta + "Datastream"))
            .addProperty(model.createProperty(sta + "thing"), thing)
        thing.addProperty(model.createProperty(sta + "hasLocation"), model.createResource("urn:location"))
        model.createResource("urn:location").addProperty(model.createProperty(sta + "location"), """{"type":"Point","coordinates":[127.0,37.0]}""")
        val request = ProximityRequest(coordinates = listOf(127.0, 37.0), crs = "OGC:CRS84", targetType = "sensor")
        assertEquals(0.0, service.nearby(request).items.single().distanceMeters, 1e-5)
        val threeDimensional = service.nearby(request.copy(coordinates = listOf(127.0, 37.0, 10.0), dimensions = 3))
        assertTrue(threeDimensional.items.isEmpty())
        assertEquals(1, threeDimensional.excludedCount)
    }

    @Test fun `ambiguous origin missing CRS and invalid dimensions are rejected`() = fixture { _, service ->
        val request = ProximityRequest(coordinates = listOf(0.0, 0.0), targetType = "window")
        assertThrows(ResponseStatusException::class.java) { service.nearby(request) }
        assertThrows(ResponseStatusException::class.java) { service.nearby(request.copy(crs = "EPSG:5186", originId = "urn:x")) }
        assertThrows(ResponseStatusException::class.java) { service.nearby(request.copy(crs = "EPSG:5186", dimensions = 3)) }
        assertThrows(ResponseStatusException::class.java) { service.nearby(request.copy(crs = "EPSG:5186", limit = 51)) }
        assertThrows(ResponseStatusException::class.java) { service.nearby(ProximityRequest(originId = "urn:x", crs = "EPSG:5186", targetType = "room")) }
    }

    @Test fun `building filter uses associated dataset and excludes outside windows`() = fixture { model, service ->
        val core = "https://dataset-dl.liris.cnrs.fr/rdf-owl-urban-data-ontologies/Ontologies/CityGML/2.0/core#"
        model.createResource("https://example.org/indoor/demo/features")
            .addProperty(RDF.type, model.createResource(ig + "IndoorFeatures"))
            .addProperty(model.createProperty(ig + "name"), "demo")
        model.createResource("https://example.org/demo_pre#model").addProperty(RDF.type, model.createResource(core + "CityModel"))
        geometry(model, "https://example.org/demo_pre#window", "Window", "POINT (5 0)")
        geometry(model, "https://example.org/other_pre#window", "Window", "POINT (1 0)")
        val result = service.nearby(ProximityRequest(coordinates = listOf(0.0, 0.0), crs = "EPSG:5186", targetType = "window", building = "demo"))
        assertEquals("https://example.org/demo_pre#window", result.items.single().id)
    }
}
