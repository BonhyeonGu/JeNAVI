package jenavi.city

import jenavi.Ontology
import org.apache.jena.ontology.OntModelSpec
import org.apache.jena.rdf.model.ModelFactory
import org.apache.jena.vocabulary.RDF
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders

class CityTests {
    @Test
    fun `resource inspector bounds high fanout in both directions`() {
        val model = ModelFactory.createOntologyModel(OntModelSpec.OWL_MEM)
        try {
            val namedIndividual = model.createResource("http://www.w3.org/2002/07/owl#NamedIndividual")
            val outgoing = model.createResource("urn:many-properties")
            repeat(250) { index ->
                model.createResource("urn:subject:$index").addProperty(RDF.type, namedIndividual)
                outgoing.addProperty(model.createProperty("urn:property:$index"), "value $index")
            }
            val service = CityService(CityRepository(Ontology(model)))
            val incoming = service.resource(namedIndividual.uri)
            assertEquals(100, incoming.limit)
            assertEquals(100, incoming.incoming.size)
            assertTrue(incoming.incomingTruncated)
            assertFalse(incoming.outgoingTruncated)
            assertTrue(incoming.incoming.all { it.property == RDF.type.uri && it.value.startsWith("urn:subject:") && it.link == it.value })
            val detail = service.resource(outgoing.uri)
            assertEquals(100, detail.outgoing.size)
            assertTrue(detail.outgoingTruncated)
            assertFalse(detail.incomingTruncated)
            assertEquals(detail.outgoing.sortedBy { it.property }, detail.outgoing)
        } finally { model.close() }
    }

    @Test
    fun `resource inspector preserves links and datatype while clipping long literals`() {
        val model = ModelFactory.createOntologyModel(OntModelSpec.OWL_MEM)
        try {
            val subject = model.createResource("urn:target")
            val predicate = model.createProperty("urn:geometry")
            subject.addProperty(predicate, model.createTypedLiteral("x".repeat(2300), "urn:datatype:wkt"))
            subject.addProperty(model.createProperty("urn:linked"), model.createResource("https://example.org/room"))
            model.createResource().addProperty(predicate, subject)
            val service = CityService(CityRepository(Ontology(model)))
            val result = service.resource(subject.uri)
            val literal = result.outgoing.first { it.property == predicate.uri }
            assertEquals(2000, literal.value.length)
            assertEquals("urn:datatype:wkt", literal.datatype)
            assertTrue(literal.truncated)
            assertNull(literal.link)
            assertEquals("https://example.org/room", result.outgoing.first { it.property == "urn:linked" }.link)
            assertTrue(result.incoming.single().value.startsWith("_:"))
            assertNull(result.incoming.single().link)
            assertFalse(result.outgoingTruncated)
            assertFalse(result.incomingTruncated)
            val http = MockMvcBuilders.standaloneSetup(CityResourceController(service)).build()
            http.perform(get("/api/city/resource").param("uri", subject.uri))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.limit").value(100))
                .andExpect(jsonPath("$.outgoing.length()").value(2))
        } finally { model.close() }
    }

    @Test
    fun `resource inspector rejects malformed and relative IRIs without dereferencing valid ones`() {
        val model = ModelFactory.createOntologyModel(OntModelSpec.OWL_MEM)
        try {
            val service = CityService(CityRepository(Ontology(model)))
            val http = MockMvcBuilders.standaloneSetup(CityResourceController(service)).build()
            for (uri in listOf("relative", "https:broken", "https://example.org/a b", "ftp://example.org/a", "file:relative")) {
                http.perform(get("/api/city/resource").param("uri", uri)).andExpect(status().isBadRequest)
            }
            for (uri in listOf("https://example.invalid/a", "http://example.invalid/a", "urn:resource:a", "file:///unavailable/data.rdf")) {
                val result = service.resource(uri)
                assertEquals(uri, result.uri)
                assertTrue(result.outgoing.isEmpty())
                assertTrue(result.incoming.isEmpty())
            }
        } finally { model.close() }
    }

    @Test
    fun `lowest horizontal outer face is selected without treating a hole as a footprint`() {
        val shape = CityGeometry.parse("<urn:crs> POLYHEDRALSURFACE Z (((0 0 8, 4 0 8, 4 4 8, 0 0 8)), ((0 0 2, 4 0 2, 4 4 2, 0 0 2), (1 1 0, 2 1 0, 2 2 0, 1 1 0)))")
        assertEquals(2.0, shape.elevation)
        assertEquals(listOf(4.0, 4.0), shape.polygon[2])
    }

    @Test
    fun `unsupported malformed and vertical geometries do not invent polygons`() {
        for (wkt in listOf(null, "LINESTRING Z (0 0 1, 1 1 1)",
            "POLYGON Z ((0 0 0, 0 0 3, 0 4 3, 0 0 0))", "POLYGON Z ((0 0 1,broken))")) {
            assertTrue(CityGeometry.parse(wkt).polygon.isEmpty())
        }
        assertEquals(3.0, CityGeometry.parse("POINT Z (1 2 3)").elevation)
        assertNull(CityGeometry.parse("POINT Z (NaN 2 3)").elevation)
    }

    @Test
    fun `transition line keeps source vertices and rejects incomplete coordinates`() {
        assertEquals(listOf(listOf(1.0, 2.0, 3.0), listOf(4.0, 7.0, 3.0), listOf(8.0, 9.0, 4.0)),
            CityGeometry.transitionLine("<urn:crs> LINESTRING Z (1 2 3, 4 7 3, 8 9 4)"))
        assertEquals(listOf(listOf(1.0, 2.0), listOf(3.0, 4.0)), CityGeometry.transitionLine("LINESTRING (1 2, 3 4)"))
        assertTrue(CityGeometry.transitionLine("LINESTRING Z (1 2 3, 4 5)").isEmpty())
        assertTrue(CityGeometry.transitionLine("LINESTRING (1 2)").isEmpty())
    }

    @Test
    fun `membership includes specialized and missing geometry spaces and resolves real city references`() {
        val model = ModelFactory.createOntologyModel(OntModelSpec.OWL_MEM)
        try {
            val ns = "https://example.org/indoor/101dong/"
            fun r(id: String) = model.createResource(ns + id)
            fun p(id: String) = model.createProperty(CityRepository.IGML + id)
            val building = r("IF_1").addProperty(RDF.type, model.createResource(CityRepository.IGML + "IndoorFeatures"))
                .addProperty(p("name"), "101dong").addProperty(p("primalSpaceFeatures"), r("psf"))
            r("psf").addProperty(p("cellSpaceMember"), r("room")).addProperty(p("cellSpaceMember"), r("corridor"))
            r("room").addProperty(RDF.type, model.createResource(CityRepository.IGML + "GeneralSpace"))
                .addProperty(p("cellSpaceGeometry"), "POLYGON Z ((0 0 29.7, 4 0 29.7, 4 4 29.7, 0 0 29.7))")
                .addProperty(p("duality"), r("s1")).addProperty(p("externalReference"), r("external"))
            r("corridor").addProperty(RDF.type, model.createResource(CityRepository.IGML + "TransitionSpace"))
                .addProperty(p("duality"), r("s2"))
            r("external").addProperty(p("uri"), "https://example.org/101dong_pre#room")
            model.createResource("https://example.org/101dong_pre#room")
                .addProperty(RDF.type, model.createResource(CityBuildingParts.BLDG + "Room"))
                .addProperty(model.createProperty(CityRepository.CITY_CORE + "AbstractCityObject.abstractGenericAttribute"), r("roomName"))
            r("roomName").addProperty(model.createProperty("http://www.w3.org/2004/02/skos/core#altLabel"), "Identity_Data.Name")
                .addProperty(model.createProperty(CityRepository.CITY_GENERICS + "StringAttribute.value"), "CityGML room name")
            for (state in listOf("s1", "s2")) r(state).addProperty(p("connects"), r("door"))
            r("door").addProperty(p("connects"), r("s1")).addProperty(p("connects"), r("s2"))
                .addProperty(p("weight"), "4.2").addProperty(p("name"), "door")
            building.addProperty(p("multiLayeredGraph"), r("graph"))
            r("graph").addProperty(p("spaceLayers"), r("layers"))
            r("layers").addProperty(p("spaceLayerMember"), r("layer"))
            r("layer").addProperty(p("nodes"), r("nodes")).addProperty(p("edges"), r("edges"))
            r("nodes").addProperty(p("stateMember"), r("outside"))
            r("outside").addProperty(p("name"), "outside")
            r("edges").addProperty(p("transitionMember"), r("entrance")).addProperty(p("transitionMember"), r("foreign"))
            r("entrance").addProperty(p("connects"), r("s2")).addProperty(p("connects"), r("outside"))
                .addProperty(p("name"), "entrance").addProperty(p("description"), "entrance via window:4")
                .addProperty(p("geometry"), "LINESTRING Z (0 0 29.7, 2 3 30, 5 4 29.7)")
            r("foreign").addProperty(p("connects"), r("s2")).addProperty(p("connects"), r("unrelated"))
            model.createResource("https://example.org/101dong_pre#city")
                .addProperty(RDF.type, model.createResource(CityRepository.CITY_CORE + "CityModel"))
            val service = CityService(CityRepository(Ontology(model)))
            val detail = service.building("101dong")!!
            assertEquals(building.uri, detail.indoorUri)
            assertEquals(2, detail.spaceCount)
            assertEquals(2, detail.transitionCount)
            assertEquals("https://example.org/101dong_pre#city", detail.cityModelUri)
            val room = detail.spaces.single { it.kind == "GeneralSpace" }
            assertEquals("https://example.org/101dong_pre#room", room.cityUri)
            assertEquals("CityGML room name", room.cityRoomName)
            assertNull(detail.spaces.first { it.kind == "TransitionSpace" }.cityRoomName)
            assertEquals(29.7, room.faces.single().first()[2])
            assertTrue(detail.spaces.first { it.kind == "TransitionSpace" }.polygon.isEmpty())
            assertEquals(setOf(r("room").uri, r("corridor").uri), setOf(detail.transitions[0].source, detail.transitions[0].target))
            assertEquals("door", detail.transitions[0].kind)
            val entrance = detail.transitions.single { it.uri == r("entrance").uri }
            assertEquals(r("corridor").uri, entrance.source)
            assertEquals(r("outside").uri, entrance.target)
            assertEquals("outside", entrance.targetStateName)
            assertEquals("window", entrance.kind)
            assertEquals(listOf(2.0, 3.0, 30.0), entrance.coordinates[1])
            assertTrue(detail.levels.isEmpty())
            assertTrue(detail.spaces.all { it.levelId == null })
            assertEquals(detail.summary(), service.catalog().buildings.single())
            val exception = assertThrows(ResponseStatusException::class.java) { CityController(service).building("missing") }
            assertEquals(HttpStatus.NOT_FOUND, exception.statusCode)
            val http = MockMvcBuilders.standaloneSetup(CityController(service)).build()
            http.perform(get("/api/city/buildings/101dong"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.spaceCount").value(2))
                .andExpect(jsonPath("$.spaces.length()").value(2))
                .andExpect(jsonPath("$.spaces[1].faces[0][0][2]").value(29.7))
                .andExpect(jsonPath("$.preview.length()").value(1))
            http.perform(get("/api/city/buildings/missing")).andExpect(status().isNotFound)
        } finally { model.close() }
    }

    @Test
    fun `actual building parts determine membership independently of height`() {
        val model = ModelFactory.createDefaultModel()
        try {
            fun r(id: String) = model.createResource("urn:$id")
            fun link(a: String, predicate: String, b: String) = r(a).addProperty(model.createProperty(predicate), r(b))
            link("city", CityRepository.CITY_CORE + "CityModel.cityObjectMember", "group")
            link("group", CityBuildingParts.GROUP + "CityObjectGroup.groupMember", "role")
            link("role", CityBuildingParts.GROUP + "Role.groupMember", "building")
            for ((id, label) in listOf("part1" to "1층", "part2" to "2층", "roof" to "지붕", "unnamed" to null)) {
                link("building", CityBuildingParts.BLDG + "AbstractBuilding.consistsOfBuildingPart", id)
                r(id).addProperty(RDF.type, model.createResource(CityBuildingParts.BLDG + "BuildingPart"))
                if (label != null) r(id).addProperty(model.createProperty("http://www.w3.org/2004/02/skos/core#altLabel"), label)
            }
            link("part1", CityBuildingParts.BLDG + "AbstractBuilding.interiorRoom", "room1")
            link("part2", CityBuildingParts.BLDG + "AbstractBuilding.interiorRoom", "room2")
            link("part1", CityBuildingParts.BLDG + "AbstractBuilding.interiorRoom", "ambiguous")
            link("part2", CityBuildingParts.BLDG + "AbstractBuilding.interiorRoom", "ambiguous")
            val spaces = listOf("room1", "room2", "derived", "ambiguous").map {
                CitySpace("urn:cell:$it", it, "CellSpace", null, 30.0, emptyList(), "urn:$it", null)
            }
            val result = CityBuildingParts.read(r("city"), spaces)
            assertEquals(4, result.levels.size)
            assertEquals("urn:part1", result.spaces[0].levelId)
            assertEquals("urn:part2", result.spaces[1].levelId)
            assertNull(result.spaces[2].levelId)
            assertNull(result.spaces[3].levelId)
            assertEquals("지붕", result.levels.first { it.id == "urn:roof" }.label)
            assertNull(result.levels.first { it.id == "urn:roof" }.elevation)
            assertEquals(0, result.levels.first { it.id == "urn:roof" }.spaceCount)
            assertEquals("unnamed", result.levels.first { it.id == "urn:unnamed" }.label)
            assertEquals("urn:part1", result.levels.first { it.label == "1층" }.uri)
        } finally { model.close() }
    }

    @Test
    fun `preview faces preserve real vertical surfaces and exclude holes and nonfinite coordinates`() {
        val shape = CityGeometry.parse("POLYHEDRALSURFACE Z (((0 0 2, 4 0 2, 4 4 2, 0 0 2)), ((0 0 2, 4 0 2, 4 0 8, 0 0 2)), ((0 0 8, 4 0 8, 4 4 8, 0 0 8), (1 1 8, 2 1 8, 2 2 8, 1 1 8)))")
        assertEquals(3, shape.faces.size)
        assertEquals(setOf(2.0, 8.0), shape.faces.flatten().map { it[2] }.toSet())
        assertEquals(listOf(4.0, 0.0, 8.0), shape.faces[1][2])
        assertTrue(CityGeometry.parse("POLYGON Z ((0 0 0, NaN 0 0, 4 4 0, 0 0 0))").faces.isEmpty())
        val large = (0..128).map { "$it 0 0" } + "0 0 0"
        assertTrue(CityGeometry.parse("POLYGON Z ((${large.joinToString(",")}))").faces.isEmpty())
    }
}
