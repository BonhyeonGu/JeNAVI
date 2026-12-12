package jenavi.v1

import jenavi.Ontology
import jenavi.city.CityBuildingParts
import jenavi.city.CityRepository
import jenavi.city.CityService
import org.apache.jena.ontology.OntModelSpec
import org.apache.jena.rdf.model.ModelFactory
import org.apache.jena.vocabulary.RDF
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders

class EntityTests {
    private val sta = "https://paper.9bon.org/ontologies/sensorthings/2.0#"
    private val link = "https://paper.9bon.org/ontologies/citylink/1.0#"

    @Test
    fun `search normalizes compatibility characters and ranks exact prefix and substring matches`() {
        val model = ModelFactory.createOntologyModel(OntModelSpec.OWL_MEM)
        try {
            val names = listOf("A CO2", "CO2 report", "CO2", "CO2 alert", "B CO2")
            names.forEachIndexed { index, name ->
                model.createResource("urn:metric:$index")
                    .addProperty(RDF.type, model.createResource(sta + "ObservedProperty"))
                    .addProperty(model.createProperty(sta + "name"), name)
            }
            val ontology = Ontology(model)
            val service = EntityService(ontology, CityService(CityRepository(ontology)))
            val expected = listOf("CO2", "CO2 alert", "CO2 report", "A CO2", "B CO2")
            for (query in listOf("CO₂", "co2", "ＣＯ\u2003₂")) {
                val page = service.search(q = query, type = "metric")
                assertEquals(expected, page.items.map { it.name })
                assertNull(page.hints)
            }
            assertNull(service.search(q = "CO₂", type = "metric", offset = names.size).hints)
        } finally { model.close() }
    }

    @Test
    fun `empty search hints rank closest names independently of the result page`() {
        val model = ModelFactory.createOntologyModel(OntModelSpec.OWL_MEM)
        try {
            val metrics = listOf("CO2", "CO2 concentration") + (1..14).map { "Temperature $it" }
            metrics.forEachIndexed { index, name ->
                model.createResource("urn:metric:$index")
                    .addProperty(RDF.type, model.createResource(sta + "ObservedProperty"))
                    .addProperty(model.createProperty(sta + "name"), name)
            }
            val ontology = Ontology(model)
            val service = EntityService(ontology, CityService(CityRepository(ontology)))
            val typed = requireNotNull(service.search(q = "ＣＯ₂ｘ", type = "metric", limit = 1).hints)
            assertEquals(16, typed.available.size)
            assertEquals("CO2", typed.available.first())
            assertEquals(metrics.sorted(), typed.metrics)
            assertEquals(16, service.search(q = "ＣＯ₂ｘ").hints?.available?.size)
        } finally { model.close() }
    }

    @Test
    fun `empty search hints keep all twelve lights together with and without an actuator filter`() {
        val model = ModelFactory.createOntologyModel(OntModelSpec.OWL_MEM)
        try {
            val lights = (1..12).map { "SMARTCITYLAB_LIGHT$it" }
            val actuators = lights + (1..8).map { "LAB_BLIND$it" }
            val sensors = (1..40).map { "ROOM${it}_IEQ" }
            (actuators + sensors).forEachIndexed { index, name ->
                val thing = model.createResource("urn:thing:$index")
                    .addProperty(RDF.type, model.createResource(sta + "Thing"))
                    .addProperty(model.createProperty(sta + "name"), name)
                if (name in actuators) {
                    model.createResource("urn:capability:$index")
                        .addProperty(RDF.type, model.createResource(sta + "TaskingCapability"))
                        .addProperty(model.createProperty(sta + "thing"), thing)
                }
            }
            val ontology = Ontology(model)
            val service = EntityService(ontology, CityService(CityRepository(ontology)))
            for (type in listOf(null, "actuator")) {
                val result = service.search(q = "조명", type = type)
                assertEquals(0, result.total)
                val names = requireNotNull(result.hints).available
                val firstLight = names.indexOf(lights.sorted().first())
                assertTrue(firstLight >= 0)
                assertEquals(lights.sorted(), names.drop(firstLight).take(lights.size))
                assertTrue(names.size <= 50)
            }
        } finally { model.close() }
    }

    @Test
    fun `untyped empty search suggests every device before closer door and window names`() {
        val model = ModelFactory.createOntologyModel(OntModelSpec.OWL_MEM)
        try {
            val lights = (1..12).map { "SMARTCITYLAB_LIGHT$it" }
            val devices = lights + "ROOM1_IEQ"
            devices.forEachIndexed { index, name ->
                val thing = model.createResource("urn:thing:$index")
                    .addProperty(RDF.type, model.createResource(sta + "Thing"))
                    .addProperty(model.createProperty(sta + "name"), name)
                val kind = if (name in lights) "TaskingCapability" else "Datastream"
                model.createResource("urn:$kind:$index")
                    .addProperty(RDF.type, model.createResource(sta + kind))
                    .addProperty(model.createProperty(sta + "thing"), thing)
            }
            val label = model.createProperty("http://www.w3.org/2004/02/skos/core#altLabel")
            for (i in 1..40) {
                for ((kind, suffix) in mapOf("Door" to "문", "Window" to "창")) {
                    model.createResource("https://example.org/lab_pre#$kind$i")
                        .addProperty(RDF.type, model.createResource(CityBuildingParts.BLDG + kind))
                        .addProperty(label, "${i}층 공조실 $suffix")
                }
            }
            val ontology = Ontology(model)
            val service = EntityService(ontology, CityService(CityRepository(ontology)))
            val result = service.search(q = "조명")
            assertEquals(0, result.total)
            val names = requireNotNull(result.hints).available
            assertEquals(50, names.size)
            assertEquals(devices.toSet(), names.take(devices.size).toSet())
            assertTrue(names.drop(devices.size).all { "공조실" in it })
        } finally { model.close() }
    }

    @Test
    fun `space search returns canonical city identity with building context`() {
        val model = ModelFactory.createOntologyModel(OntModelSpec.OWL_MEM)
        try {
            val indoor = CityRepository.IGML
            val roomUri = "https://example.org/101dong_pre#room"
            fun r(id: String) = model.createResource("https://example.org/indoor/101dong/$id")
            fun p(name: String) = model.createProperty(indoor + name)
            r("features").addProperty(RDF.type, model.createResource(indoor + "IndoorFeatures"))
                .addProperty(p("name"), "101dong").addProperty(p("primalSpaceFeatures"), r("primal"))
            r("primal").addProperty(p("cellSpaceMember"), r("room"))
                .addProperty(p("cellSpaceMember"), r("derived"))
            r("room").addProperty(RDF.type, model.createResource(indoor + "GeneralSpace"))
                .addProperty(p("name"), "회의실").addProperty(p("externalReference"), r("reference"))
            r("reference").addProperty(p("uri"), roomUri)
            r("derived").addProperty(RDF.type, model.createResource(indoor + "TransitionSpace"))
                .addProperty(p("name"), "[derived 15m2]")
            model.createResource(roomUri).addProperty(RDF.type, model.createResource(
                "https://dataset-dl.liris.cnrs.fr/rdf-owl-urban-data-ontologies/Ontologies/CityGML/2.0/building#Room"))
            val ontology = Ontology(model)
            val service = EntityService(ontology, CityService(CityRepository(ontology)))
            val found = service.search(type = "space", q = "회의실", building = "101dong")
            assertEquals(1, found.total)
            assertEquals(roomUri, found.items.single().id)
            assertEquals("101dong", found.items.single().building?.id)
            assertEquals(roomUri, service.search(id = r("room").uri).items.single().id)
            assertEquals(1, service.search(type = "space").total)
            val unresolved = assertThrows(UnresolvedReferencesException::class.java) {
                service.search(type = "space", building = "102dong")
            }
            assertEquals(listOf(UnresolvedReference("building", "102dong", listOf("101dong"))), unresolved.unresolved)
        } finally { model.close() }
    }

    @Test
    fun `device preserves installation and observed target and supports both roles`() {
        val model = ModelFactory.createOntologyModel(OntModelSpec.OWL_MEM)
        try {
            fun r(id: String) = model.createResource("urn:$id")
            fun p(name: String) = model.createProperty(sta + name)
            r("device").addProperty(RDF.type, model.createResource(sta + "Thing"))
                .addProperty(p("name"), "Multi sensor")
                .addProperty(model.createProperty(link + "locatedInCityObject"), r("installation"))
            r("metric").addProperty(RDF.type, model.createResource(sta + "ObservedProperty"))
                .addProperty(p("name"), "Temperature")
            r("stream").addProperty(RDF.type, model.createResource(sta + "Datastream"))
                .addProperty(p("thing"), r("device")).addProperty(p("observedProperty"), r("metric"))
                .addProperty(p("proximateFeatureOfInterest"), r("feature"))
            r("feature").addProperty(model.createProperty(link + "representsCityObject"), r("observed"))
            r("capability").addProperty(RDF.type, model.createResource(sta + "TaskingCapability"))
                .addProperty(p("thing"), r("device")).addProperty(p("actuator"), r("actuator"))
                .addProperty(p("name"), "Power").addProperty(p("taskingParameters"), "{\"type\":\"DataRecord\"}")
            val ontology = Ontology(model)
            val repository = CityRepository(ontology)
            val service = EntityService(ontology, CityService(repository))
            val item = service.search(type = "sensor").items.single()
            assertEquals(listOf("device", "sensor", "actuator"), item.kinds)
            assertEquals("urn:installation", item.installedSpaces.single().id)
            assertEquals("urn:observed", item.observedTargets.single().id)
            assertEquals("urn:metric", item.streams.single().metrics.single().id)
            assertEquals("urn:actuator", item.capabilities.single().actuator?.id)
            assertTrue(item.missing.isEmpty())
            assertEquals(item.id, service.search(type = "actuator").items.single().id)
            assertEquals(item.id, service.search(type = "actuator", space = "urn:installation").items.single().id)
            assertTrue(service.search(type = "actuator", space = "urn:observed").items.isEmpty())
            assertEquals("urn:metric", service.search(q = "temperature", type = "metric").items.single().id)
            assertEquals("urn:device", service.search(q = "MULTI SENSOR").items.single().id)
            val http = MockMvcBuilders.standaloneSetup(EntityController(service))
                .setControllerAdvice(UnresolvedReferenceAdvice()).build()
            http.perform(get("/api/v1/entities").param("building", "unknown"))
                .andExpect(status().isNotFound)
                .andExpect(jsonPath("$.message").value("Unresolved reference: building = unknown"))
            http.perform(get("/api/v1/entities").param("id", "urn:device"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.items[0].installedSpaces[0].id").value("urn:installation"))
                .andExpect(jsonPath("$.items[0].observedTargets[0].id").value("urn:observed"))
        } finally { model.close() }
    }

    @Test
    fun `unlinked sensors remain discoverable and pagination and bad inputs are explicit`() {
        val model = ModelFactory.createOntologyModel(OntModelSpec.OWL_MEM)
        try {
            repeat(3) { i ->
                val thing = model.createResource("urn:device:$i")
                    .addProperty(RDF.type, model.createResource(sta + "Thing"))
                    .addProperty(model.createProperty(sta + "name"), "Same name")
                model.createResource("urn:stream:$i").addProperty(RDF.type, model.createResource(sta + "Datastream"))
                    .addProperty(model.createProperty(sta + "thing"), thing)
            }
            val ontology = Ontology(model)
            val repository = CityRepository(ontology)
            val service = EntityService(ontology, CityService(repository))
            val result = service.search(type = "sensor", q = "Same name", limit = 1, offset = 1)
            assertEquals(3, result.total)
            assertTrue(result.truncated)
            assertEquals("urn:device:1", result.items.single().id)
            assertEquals(listOf("installation_space", "observed_target_space"), result.items.single().missing)
            assertTrue(service.search(id = "urn:unknown").items.isEmpty())
            val http = MockMvcBuilders.standaloneSetup(EntityController(service)).build()
            for ((name, value) in listOf("type" to "anything", "limit" to "0", "limit" to "101", "offset" to "-1", "q" to " ")) {
                http.perform(get("/api/v1/entities").param(name, value)).andExpect(status().isBadRequest)
            }
        } finally { model.close() }
    }
}
