package jenavi.spatial

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import jenavi.Ontology
import jenavi.city.CityRepository
import jenavi.city.CityService
import jenavi.sta.StaObservationRdf
import org.apache.jena.ontology.OntModelSpec
import org.apache.jena.rdf.model.ModelFactory
import org.apache.jena.vocabulary.RDF
import org.apache.jena.vocabulary.RDFS
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.web.server.ResponseStatusException

class ProximityServiceTest {
    @Test fun `null IDs in request arrays are rejected during decoding`() {
        val mapper = jacksonObjectMapper()
        for (json in listOf(
            """{"originIds":[null],"targetType":"window"}""",
            """{"originId":"urn:light","targetIds":[null]}""",
        )) assertThrows(JsonProcessingException::class.java) { mapper.readValue(json, ProximityRequest::class.java) }
    }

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
        assertTrue(result.skipped.isEmpty())
        assertEquals(3, result.candidateCount)
        assertEquals(listOf("urn:wide-geometry"), result.items.first().geometrySourceIds)
    }

    @Test fun `origin provenance warning appears only after five distinct sources`() = fixture { model, service ->
        geometry(model, "urn:window", "Window", "POINT (8 0)")
        val room = model.createResource("urn:room").addProperty(RDF.type, model.createResource(bldg + "Room"))
        for (i in 1..6) {
            val source = model.createResource("urn:wall-geometry-$i")
                .addProperty(model.createProperty(geo + "asWKT"), "<http://www.opengis.net/def/crs/EPSG/0/5186> LINESTRING ($i 0, $i 4)")
            room.addProperty(model.createProperty(geo + "hasGeometry"), source)
            if (i >= 5) {
                val result = service.nearby(ProximityRequest(originId = room.uri, targetType = "window"))
                assertEquals(5, result.origin.sourceIds.size)
                assertEquals(i > 5, result.warnings.any { it.contains("Origin provenance") })
            }
        }
    }

    @Test fun `long door ranks the light near its end first and distances are symmetric`() = fixture { model, service ->
        val door = "urn:longDoor"
        val nearEnd = "urn:nearEnd"
        val nearCenter = "urn:nearCenter"
        geometry(model, door, "Door", "POLYGON ((0 0, 20 0, 20 2, 0 2, 0 0))")
        geometry(model, nearEnd, "BuildingInstallation", "POINT (1 3)")
        geometry(model, nearCenter, "BuildingInstallation", "POINT (10 4)")

        val forward = service.nearby(ProximityRequest(originId = door, targetIds = listOf(nearCenter, nearEnd))).items
        assertEquals(listOf(nearEnd, nearCenter), forward.map { it.id })
        assertEquals(listOf(1.0, 2.0), forward.map { it.distanceMeters })
        for (item in forward) {
            val reverse = service.nearby(ProximityRequest(originId = item.id, targetIds = listOf(door))).items.single()
            assertEquals(item.distanceMeters, reverse.distanceMeters)
        }
    }

    @Test fun `windows in a room wall tie at zero and rank by center distance then ID`() = fixture { model, service ->
        val room = "urn:room"
        val far = "urn:aFarWindow"
        val near = "urn:bNearWindow"
        val equallyNear = "urn:cNearWindow"
        geometry(model, room, "Room", "POLYGON ((0 0, 10 0, 10 6, 0 6, 0 0))")
        geometry(model, far, "Window", "LINESTRING (0 0.5, 0 1.5)")
        geometry(model, near, "Window", "LINESTRING (4 0, 6 0)")
        geometry(model, equallyNear, "Window", "LINESTRING (4 6, 6 6)")

        val items = service.nearby(ProximityRequest(originId = room, targetType = "window")).items
        assertEquals(listOf(near, equallyNear, far), items.map { it.id })
        assertEquals(listOf(0.0, 0.0, 0.0), items.map { it.distanceMeters })
        assertEquals(3.0, items.first().centerDistance, 1e-8)
        assertEquals(kotlin.math.sqrt(29.0), items.last().centerDistance, 1e-8)

        val nearest = service.nearby(ProximityRequest(originIds = listOf(room), targetType = "window")).rows.single()
        assertEquals(near, nearest.target.id)
        assertEquals(0.0, nearest.distance)
        assertEquals(3.0, nearest.centerDistance, 1e-8)

        val rows = service.nearby(ProximityRequest(originIds = listOf(far, equallyNear, near), targetIds = listOf(room))).rows
        assertEquals(listOf(near, equallyNear, far), rows.map { it.origin.id })
        assertEquals(items.map { it.centerDistance }, rows.map { it.centerDistance })
    }

    @Test fun `3D rejects non-point origins and still measures from points`() = fixture { model, service ->
        val door = "urn:door"
        val light = "urn:light"
        geometry(model, door, "Door", "POLYGON Z ((0 0 0, 20 0 0, 20 2 0, 0 2 0, 0 0 0))")
        geometry(model, light, "BuildingInstallation", "POINT Z (1 1 3)")

        val fromPoint = service.nearby(ProximityRequest(originId = light, targetIds = listOf(door), dimensions = 3))
        assertEquals(3.0, fromPoint.items.single().distanceMeters, 1e-8)
        for (request in listOf(
            ProximityRequest(originId = door, targetIds = listOf(light), dimensions = 3),
            ProximityRequest(originIds = listOf(light, door), targetIds = listOf(light), dimensions = 3),
        )) {
            val error = assertThrows(ResponseStatusException::class.java) { service.nearby(request) }
            assertEquals(400, error.statusCode.value())
            assertTrue(error.reason.orEmpty().contains("point", ignoreCase = true))
        }
    }

    @Test fun `ranks each of twelve lights by distance to its nearest window`() = fixture { model, service ->
        val lights = lights(model)
        geometry(model, "urn:windowB", "Window", "POINT (0 0)")
        geometry(model, "urn:windowA", "Window", "POINT (0 0)")
        geometry(model, "urn:windowC", "Window", "POINT (20 0)")
        repeat(60) { index ->
            model.createResource("urn:missingWindow$index").addProperty(RDF.type, model.createResource(bldg + "Window"))
        }
        val request = ProximityRequest(originIds = lights.reversed(), targetType = "window")
        val result = service.nearby(request)

        assertEquals("EPSG:5186", result.crs)
        assertEquals(12, result.rows.size)
        assertEquals(60, result.excludedCount)
        assertTrue(result.skipped.isEmpty())
        assertEquals(lights.toSet(), result.rows.map { it.origin.id }.toSet())
        assertEquals(listOf(1.0, 1.0, 2.0, 3.0, 4.0, 5.0, 6.0, 7.0, 8.0, 9.0, 9.0, 10.0), result.rows.map { it.distance })
        assertEquals(listOf("urn:LIGHT1", "urn:LIGHT12"), result.rows.take(2).map { it.origin.id })
        assertEquals(listOf("urn:windowA", "urn:windowC"), result.rows.take(2).map { it.target.id })
        assertEquals(result.rows.take(3), service.nearby(request.copy(limit = 3)).rows)
    }

    @Test fun `compares twelve lights against the selected monitor room door`() = fixture { model, service ->
        val lights = lights(model)
        val door = "urn:monitorRoomDoor"
        geometry(model, door, "Door", "POINT (0 0)")
        model.getResource(door).addProperty(RDFS.label, "모니터룸1 door")
        geometry(model, "urn:otherDoor", "Door", "POINT (1 0)")

        val result = service.nearby(ProximityRequest(originIds = lights.reversed(), targetIds = listOf(door)))

        assertEquals(12, result.rows.size)
        assertEquals((1..11).map(Int::toDouble) + 19.0, result.rows.map { it.distance })
        assertEquals(lights, result.rows.map { it.origin.id })
        assertTrue(result.rows.all { it.target.id == door && it.target.name == "모니터룸1 door" })
    }

    @Test fun `skips origins and explicit targets without geometry while returning the usable pair`() = fixture { model, service ->
        geometry(model, "urn:light", "BuildingInstallation", "POINT (0 0)")
        geometry(model, "urn:window", "Window", "POINT (3 4)")
        model.createResource("urn:missingLight").addProperty(RDF.type, model.createResource(bldg + "BuildingInstallation"))
        model.createResource("urn:missingWindow").addProperty(RDF.type, model.createResource(bldg + "Window"))

        val result = service.nearby(ProximityRequest(originIds = listOf("urn:light", "urn:missingLight"),
            targetIds = listOf("urn:missingWindow", "urn:window")))

        assertEquals("urn:light", result.rows.single().origin.id)
        assertEquals("urn:window", result.rows.single().target.id)
        assertEquals(setOf("urn:missingLight", "urn:missingWindow"), result.skipped.map { it.id }.toSet())
        assertEquals(1, result.excludedCount)
        assertTrue(result.skipped.all { it.reason.isNotBlank() })
    }

    @Test fun `single origin returns the nearest five explicit targets with provenance`() = fixture { model, service ->
        val targets = (1..6).map { i -> "urn:target$i".also { geometry(model, it, "Door", "POINT ($i 0)") } }
        val result = service.nearby(ProximityRequest(coordinates = listOf(0.0, 0.0), crs = "EPSG:5186", targetIds = targets.reversed()))

        assertEquals(targets.take(5), result.items.map { it.id })
        assertEquals(listOf("urn:target1-geometry"), result.items.first().geometrySourceIds)
    }

    private fun lights(model: org.apache.jena.rdf.model.Model): List<String> = (1..12).map { i ->
        "urn:LIGHT$i".also { id -> geometry(model, id, "BuildingInstallation", "POINT (${if (i == 12) 19 else i} 0)") }
    }

    @Test fun `building resolves geometry through building parts and boundary surfaces`() = fixture { model, service ->
        val city = "https://example.org/lab_pre#model"
        val core = CityRepository.CITY_CORE
        val group = jenavi.city.CityBuildingParts.GROUP
        model.createResource("https://example.org/indoor/lab/features").addProperty(RDF.type, model.createResource(ig + "IndoorFeatures"))
        model.createResource(city).addProperty(RDF.type, model.createResource(core + "CityModel"))
            .addProperty(model.createProperty(core + "CityModel.cityObjectMember"), model.createResource("urn:group"))
        model.createResource("urn:group").addProperty(model.createProperty(group + "CityObjectGroup.groupMember"), model.createResource("urn:role"))
        model.createResource("urn:role").addProperty(model.createProperty(group + "Role.groupMember"), model.createResource("urn:building"))
        val building = model.createResource("urn:building").addProperty(RDF.type, model.createResource(bldg + "Building"))
        building.addProperty(model.createProperty(bldg + "AbstractBuilding.consistsOfBuildingPart"), model.createResource("urn:part"))
        model.createResource("urn:part").addProperty(model.createProperty(bldg + "AbstractBuilding.boundedBy"), model.createResource("urn:wall"))
        geometry(model, "urn:wall", "WallSurface", "LINESTRING (10 0, 10 20)")
        val result = service.nearby(ProximityRequest(coordinates = listOf(0.0, 0.0), crs = "EPSG:5186", targetType = "building"))
        assertEquals(city, result.items.single().id)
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
        assertThrows(ResponseStatusException::class.java) {
            service.nearby(ProximityRequest(originId = "urn:x", originIds = listOf("urn:y"), targetType = "room"))
        }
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

        val outside = "https://example.org/other_pre#window"
        val inside = "https://example.org/demo_pre#window"
        val explicit = service.nearby(ProximityRequest(coordinates = listOf(0.0, 0.0), crs = "EPSG:5186",
            targetIds = listOf(outside, inside, outside), building = "demo"))
        assertEquals(inside, explicit.items.single().id)
        assertEquals(1, explicit.candidateCount)
        assertEquals(0, explicit.excludedCount)
        assertEquals(listOf("targetIds[0]", "targetIds[2]"), explicit.skipped.map { it.field })
        assertTrue(explicit.skipped.all { it.id == outside && it.reason == "Target is outside the requested building scope." })
    }

    @Test fun `empty proximity distinguishes missing origin geometry from unavailable targets`() = fixture { model, service ->
        model.createResource("urn:floor").addProperty(RDF.type, model.createResource(bldg + "BuildingPart"))
        geometry(model, "urn:window", "Window", "LINESTRING (200001 500000, 200002 500000)")
        val missingOrigin = service.nearby(ProximityRequest(originId = "urn:floor", targetType = "window"))
        assertEquals("no_results", missingOrigin.status)
        assertEquals(1, missingOrigin.candidateCount)
        assertEquals(0, missingOrigin.excludedCount)
        assertEquals("No origin has usable geometry for the requested dimensions.", missingOrigin.warnings.last())

        val origin = ProximityRequest(coordinates = listOf(200000.0, 500000.0), crs = "EPSG:5186")
        val noCandidates = service.nearby(origin.copy(targetType = "door"))
        assertEquals("no_results", noCandidates.status)
        assertEquals(0, noCandidates.candidateCount)
        assertEquals("No target candidates matched the requested scope.", noCandidates.warnings.last())

        model.createResource("urn:door").addProperty(RDF.type, model.createResource(bldg + "Door"))
        val missingTarget = service.nearby(origin.copy(targetType = "door"))
        assertEquals("no_results", missingTarget.status)
        assertEquals(1, missingTarget.excludedCount)
        assertEquals("No eligible target candidate has usable geometry for the requested CRS/dimensions.",
            missingTarget.warnings.last())
    }
}
