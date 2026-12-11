package jenavi.spatial

import jenavi.Ontology
import jenavi.city.CityBuildingParts
import jenavi.city.CityRepository
import jenavi.city.CityService
import org.apache.jena.ontology.OntModel
import org.apache.jena.ontology.OntModelSpec
import org.apache.jena.rdf.model.Model
import org.apache.jena.rdf.model.ModelFactory
import org.apache.jena.vocabulary.RDF
import org.apache.jena.vocabulary.RDFS
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import java.nio.file.Files
import java.nio.file.Path

class SurfaceServiceTest {
    private val geo = "http://www.opengis.net/ont/geosparql#"
    private val gml = "http://www.opengis.net/ont/gml#"
    private val bldg = CityBuildingParts.BLDG
    private val simple = "MULTIPOLYGON Z (((0 0 1, 4 0 1, 4 4 1, 0 0 1)))"

    private fun fixture(block: (OntModel, SurfaceService) -> Unit) {
        val model = ModelFactory.createOntologyModel(OntModelSpec.OWL_MEM)
        try {
            val ontology = Ontology(model)
            block(model, SurfaceService(ontology, CityService(CityRepository(ontology))))
        } finally { model.close() }
    }

    private fun building(model: Model, id: String = "urn:building") =
        model.createResource(id).addProperty(RDF.type, model.createResource(bldg + "Building"))

    private fun cityModel(model: Model, dataset: String) =
        model.createResource("https://example.org/${dataset}_pre#model").addProperty(RDF.type,
            model.createResource(CityRepository.CITY_CORE + "CityModel")).also {
            model.createResource("https://example.org/$dataset/indoor").addProperty(RDF.type,
                model.createResource(CityRepository.IGML + "IndoorFeatures"))
        }

    private fun dataset(model: Model, dataset: String = "building") {
        cityModel(model, dataset).addProperty(model.createProperty(CityRepository.CITY_CORE + "CityModel.cityObjectMember"),
            building(model, "urn:$dataset"))
    }

    private fun surface(model: Model, owner: String, id: String, wkt: String = simple) {
        model.createResource(owner).addProperty(model.createProperty(geo + "hasGeometry"), model.createResource(id))
        model.createResource(id).addProperty(RDF.type, model.createResource(gml + "MultiSurface"))
            .addProperty(model.createProperty(geo + "asWKT"), "<http://www.opengis.net/def/crs/EPSG/0/5186> $wkt")
    }

    @Test fun `surface continuation is ordered repeatable and ends without a cursor`() = fixture { model, service ->
        dataset(model)
        listOf("urn:surface-c", "urn:surface-a", "urn:surface-b").forEach { surface(model, "urn:building", it) }
        val first = service.list(SurfaceRequest("building", limit = 1))
        assertEquals(listOf("urn:surface-a"), first.items.map { (it as SurfaceReference).id })
        assertNotNull(first.nextCursor)
        val nextRequest = SurfaceRequest("building", cursor = first.nextCursor, limit = 1)
        val second = service.list(nextRequest)
        assertEquals(second, service.list(nextRequest))
        assertEquals(listOf("urn:surface-b"), second.items.map { (it as SurfaceReference).id })
        val last = service.list(nextRequest.copy(cursor = second.nextCursor))
        assertEquals(listOf("urn:surface-c"), last.items.map { (it as SurfaceReference).id })
        assertNull(last.nextCursor)
    }

    @Test fun `cursor rejects another building or a different geometry request`() = fixture { model, service ->
        dataset(model)
        dataset(model, "other")
        surface(model, "urn:building", "urn:surface-a")
        surface(model, "urn:building", "urn:surface-b")
        val cursor = service.list(SurfaceRequest("building", limit = 1)).nextCursor
        assertNotNull(cursor)
        for (request in listOf(
            SurfaceRequest("other", cursor = cursor),
            SurfaceRequest("building", geometryId = "urn:surface-a", cursor = cursor)
        )) {
            assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ResponseStatusException::class.java) { service.list(request) }.statusCode)
        }
    }

    @Test fun `CityModel group roles include exterior part surfaces and exclude room geometry`() = fixture { model, service ->
        val cityModel = cityModel(model, "building")
        cityModel.addProperty(model.createProperty(CityRepository.CITY_CORE + "CityModel.cityObjectMember"), model.createResource("urn:group"))
        model.createResource("urn:group").addProperty(model.createProperty(CityBuildingParts.GROUP + "CityObjectGroup.groupMember"), model.createResource("urn:role"))
        model.createResource("urn:role").addProperty(model.createProperty(CityBuildingParts.GROUP + "Role.groupMember"), building(model))
        val part = model.createResource("urn:part").addProperty(RDF.type, model.createResource(bldg + "BuildingPart"))
        building(model).addProperty(model.createProperty(bldg + "AbstractBuilding.consistsOfBuildingPart"), part)
        val wall = model.createResource("urn:wall").addProperty(RDF.type, model.createResource(bldg + "WallSurface"))
        part.addProperty(model.createProperty(bldg + "AbstractBuilding.boundedBy"), wall)
        surface(model, "urn:wall", "urn:exterior")
        val room = model.createResource("urn:room").addProperty(RDF.type, model.createResource(bldg + "Room"))
        part.addProperty(model.createProperty(bldg + "AbstractBuilding.interiorRoom"), room)
        surface(model, "urn:room", "urn:interior")
        val page = service.list(SurfaceRequest(cityModel.uri))
        assertEquals(listOf(SurfaceReference("urn:exterior", "urn:wall")), page.items)
        assertNull(page.nextCursor)
        assertEquals(HttpStatus.NOT_FOUND, assertThrows(ResponseStatusException::class.java) {
            service.list(SurfaceRequest(cityModel.uri, geometryId = "urn:interior"))
        }.statusCode)
    }

    @Test fun `polygon pages preserve complete exterior and hole rings with elevation`() = fixture { model, service ->
        dataset(model)
        surface(model, "urn:building", "urn:surface", """MULTIPOLYGON Z (
            ((0 0 3, 10 0 3, 10 10 3, 0 10 3, 0 0 3),
             (2 2 3, 2 4 3, 4 4 3, 4 2 3, 2 2 3)),
            ((20 0 5, 24 0 5, 24 4 5, 20 0 5)))""".trimIndent())
        val request = SurfaceRequest("building", geometryId = "urn:surface", limit = 1)
        val first = service.list(request)
        val polygon = first.items.single() as SurfacePolygon
        assertEquals(0, polygon.index)
        assertEquals(2, polygon.rings.size)
        assertEquals(listOf(5, 5), polygon.rings.map { it.size })
        assertTrue(polygon.rings.all { it.first() == it.last() })
        assertEquals(listOf(2.0, 2.0, 3.0), polygon.rings[1].first())
        assertEquals("EPSG:5186", first.crs)
        assertNotNull(first.nextCursor)
        val last = service.list(request.copy(cursor = first.nextCursor))
        assertEquals(1, (last.items.single() as SurfacePolygon).index)
        assertNull(last.nextCursor)
    }

    @Test fun `entity scope pages direct MultiSurfaces regardless of entity type`() = fixture { model, service ->
        val room = "urn:room"
        val objectId = "urn:untyped-object"
        model.createResource(room).addProperty(RDF.type, model.createResource(bldg + "Room"))
        surface(model, room, "urn:surface-b")
        surface(model, room, "urn:surface-a")
        surface(model, objectId, "urn:other-surface")
        val selection = SurfaceRequest(entityId = room, limit = 1)
        val first = service.list(selection)
        assertNull(first.building)
        assertEquals(room, first.entityId)
        assertEquals(listOf(SurfaceReference("urn:surface-a", room)), first.items)
        assertNotNull(first.nextCursor)
        val next = service.list(selection.copy(cursor = first.nextCursor))
        assertEquals(listOf(SurfaceReference("urn:surface-b", room)), next.items)
        assertNull(next.nextCursor)
        val polygons = service.list(SurfaceRequest(entityId = objectId, geometryId = "urn:other-surface"))
        assertEquals(objectId, polygons.entityId)
        assertEquals(listOf(0.0, 0.0, 1.0), (polygons.items.single() as SurfacePolygon).rings.single().first())
        assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException::class.java) {
            service.list(selection.copy(entityId = objectId, cursor = first.nextCursor))
        }.statusCode)
        assertEquals(HttpStatus.NOT_FOUND, assertThrows(ResponseStatusException::class.java) {
            service.list(selection.copy(geometryId = "urn:other-surface"))
        }.statusCode)
    }

    @Test fun `invalid cursor and excessive limit fail before returning a page`() = fixture { model, service ->
        dataset(model)
        for (request in listOf(SurfaceRequest("building", cursor = "%%%"), SurfaceRequest("building", limit = 21),
                SurfaceRequest(), SurfaceRequest("building", entityId = "urn:room"), SurfaceRequest(entityId = "room"))) {
            assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException::class.java) {
                service.list(request)
            }.statusCode)
        }
    }

    @Test fun `volume sorting keeps open entities last in either order`() = fixture { model, service ->
        surface(model, "urn:a-open", "urn:open-geometry")
        surface(model, "urn:small", "urn:small-geometry", cube(1))
        surface(model, "urn:large", "urn:large-geometry", cube(2))
        val request = SurfaceRequest(mode = "measure", entityIds = listOf("urn:a-open", "urn:small", "urn:large"),
            sortBy = "volume")
        val descending = service.list(request).items.map { it as EntityMeasurement }
        assertEquals(listOf("urn:large", "urn:small", "urn:a-open"), descending.map { it.id })
        assertEquals(listOf(8.0, 1.0, null), descending.map { it.volume })
        assertEquals(listOf(true, true, false), descending.map { it.closed })
        assertEquals(listOf("urn:small", "urn:large", "urn:a-open"),
            service.list(request.copy(order = "asc")).items.map { (it as EntityMeasurement).id })
    }

    @Test fun `building measurement includes exterior surfaces and entity measurement uses direct geometry`() = fixture { model, service ->
        dataset(model)
        val cityModelId = "https://example.org/building_pre#model"
        val root = building(model)
        val wall = model.createResource("urn:exterior").addProperty(RDF.type, model.createResource(bldg + "WallSurface"))
        root.addProperty(model.createProperty(bldg + "AbstractBuilding.boundedBy"), wall)
        root.addProperty(model.createProperty(bldg + "AbstractBuilding.interiorRoom"), model.getResource("urn:room"))
        surface(model, root.uri, "urn:building-geometry")
        surface(model, "urn:exterior", "urn:exterior-geometry")
        surface(model, "urn:room", "urn:room-geometry")
        surface(model, cityModelId, "urn:model-geometry")

        val exterior = service.list(SurfaceRequest(building = "building", mode = "measure")).items.single() as EntityMeasurement
        val direct = service.list(SurfaceRequest(entityId = cityModelId, mode = "measure")).items.single() as EntityMeasurement
        val batch = service.list(SurfaceRequest(entityIds = listOf(cityModelId, root.uri), mode = "measure"))
            .items.map { it as EntityMeasurement }
        assertEquals(16.0, exterior.area)
        assertEquals(8.0, direct.area)
        assertEquals(mapOf(cityModelId to 16.0, root.uri to 8.0), batch.associate { it.id to it.area })
    }

    @Test fun `stored dimensions retain their values and units separately from geometry`() = fixture { model, service ->
        val id = "urn:window"
        val window = model.createResource(id).addProperty(RDFS.label, "South window")
        surface(model, id, "urn:window-geometry")
        val generic = CityRepository.CITY_CORE.substringBeforeLast('/') + "/generics#"
        val attribute = model.createProperty(CityRepository.CITY_CORE + "AbstractCityObject.abstractGenericAttribute")
        window.addProperty(attribute, model.createResource()
            .addProperty(RDFS.label, "Dimensions.Area")
            .addProperty(model.createProperty(generic + "MeasureAttribute.value"), "12.5")
            .addProperty(model.createProperty(generic + "MeasureAttribute.uom"), "ft²"))
        window.addProperty(attribute, model.createResource()
            .addProperty(RDFS.label, "Dimensions.Volume")
            .addProperty(model.createProperty(generic + "DoubleAttribute.value"), "0.4"))
        window.addProperty(attribute, model.createResource()
            .addProperty(RDFS.label, "Dimensions.Length")
            .addProperty(model.createProperty(generic + "DoubleAttribute.value"), "10"))

        val row = service.list(SurfaceRequest(entityId = id, mode = "measure")).items.single() as EntityMeasurement
        assertEquals("South window", row.name)
        assertEquals(8.0, row.area)
        assertNull(row.volume)
        assertEquals(listOf(StoredMeasurementAttribute("Dimensions.Area", "12.5", "ft²", "stored"),
            StoredMeasurementAttribute("Dimensions.Volume", "0.4", null, "stored")), row.attributes)
    }

    @Test fun `RDF loading invalidates cached measurements`(@TempDir temp: Path) {
        val model = ModelFactory.createOntologyModel(OntModelSpec.OWL_MEM)
        try {
            val ontology = Ontology(model)
            val service = SurfaceService(ontology, CityService(CityRepository(ontology)))
            val entity = "urn:building"
            surface(model, entity, "urn:initial-geometry")
            val request = SurfaceRequest(entityId = entity, mode = "measure")
            fun measure() = service.list(request).items.single() as EntityMeasurement
            fun addSurface(name: String): Path = Files.writeString(temp.resolve("$name.ttl"), """
                <$entity> <${geo}hasGeometry> <urn:$name> .
                <urn:$name> a <${gml}MultiSurface> ;
                    <${geo}asWKT> "<http://www.opengis.net/def/crs/EPSG/0/5186> $simple" .
            """.trimIndent())

            val initial = measure()
            assertEquals(8.0, initial.area)
            assertSame(initial, measure())
            assertEquals(1, ontology.readRDF(addSurface("loaded-geometry").toString()))
            assertEquals(16.0, measure().area)
            val loaded = ontology.loadOntologiesFrom(listOf(addSurface("imported-geometry").toString()), followImports = false)
            assertEquals(0, loaded.failed)
            assertEquals(24.0, measure().area)
        } finally { model.close() }
    }

    @Test fun `measure requires one selection with bounded IDs and no paging arguments`() = fixture { _, service ->
        val request = SurfaceRequest(mode = "measure", entityIds = listOf("urn:building"))
        for (invalid in listOf(
            request.copy(entityIds = null),
            request.copy(entityIds = emptyList()),
            request.copy(entityIds = List(51) { "urn:building:$it" }),
            request.copy(entityIds = listOf("relative")),
            request.copy(building = "building"),
            request.copy(entityId = "urn:building"),
            request.copy(mode = "list"),
            request.copy(geometryId = "urn:surface"),
            request.copy(cursor = "cursor"),
            request.copy(sortBy = "name"),
            request.copy(order = "oldest")
        )) {
            assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException::class.java) {
                service.list(invalid)
            }.statusCode)
        }
    }

    private fun cube(s: Int): String = """MULTIPOLYGON Z (
        ((0 0 0,0 $s 0,$s $s 0,$s 0 0,0 0 0)),
        ((0 0 $s,$s 0 $s,$s $s $s,0 $s $s,0 0 $s)),
        ((0 0 0,$s 0 0,$s 0 $s,0 0 $s,0 0 0)),
        (($s 0 0,$s $s 0,$s $s $s,$s 0 $s,$s 0 0)),
        (($s $s 0,0 $s 0,0 $s $s,$s $s $s,$s $s 0)),
        ((0 $s 0,0 0 0,0 0 $s,0 $s $s,0 $s 0))
    )""".trimIndent()
}
