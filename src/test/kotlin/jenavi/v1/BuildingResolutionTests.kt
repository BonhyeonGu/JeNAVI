package jenavi.v1

import jenavi.Ontology
import jenavi.city.CityRepository
import jenavi.city.CityService
import org.apache.jena.ontology.OntModelSpec
import org.apache.jena.rdf.model.ModelFactory
import org.apache.jena.vocabulary.RDF
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders

class BuildingResolutionTests {
    @Test
    fun `v1 building filters resolve canonical identifiers and describe unresolved references`() {
        val model = ModelFactory.createOntologyModel(OntModelSpec.OWL_MEM)
        try {
            val dataset = "lab-campus"
            val indoorUri = "https://example.org/$dataset/indoor"
            val cityUri = "https://example.org/${dataset}_pre#model"
            model.createResource(indoorUri)
                .addProperty(RDF.type, model.createResource(CityRepository.IGML + "IndoorFeatures"))
                .addProperty(model.createProperty(CityRepository.IGML + "name"), "Lab_Campus_Building")
            model.createResource(cityUri)
                .addProperty(RDF.type, model.createResource(CityRepository.CITY_CORE + "CityModel"))
            val ontology = Ontology(model)
            val service = EntityService(ontology, CityService(CityRepository(ontology)))
            val http = MockMvcBuilders.standaloneSetup(EntityController(service))
                .setControllerAdvice(UnresolvedReferenceAdvice()).build()
            for (form in listOf(dataset, "Lab Campus Building", cityUri, indoorUri)) {
                http.perform(get("/api/v1/entities").param("building", form.uppercase()).param("type", "building"))
                    .andExpect(status().isOk)
                    .andExpect(jsonPath("$.items[0].building.id").value(dataset))
            }
            http.perform(get("/api/v1/entities").param("building", "lab"))
                .andExpect(status().isNotFound)
                .andExpect(jsonPath("$.message").value("Unresolved reference: building = lab"))
        } finally {
            model.close()
        }
    }

    @Test
    fun `canonical suggestions prioritize containment and then edit distance`() {
        val candidates = listOf("lab-camp", "not-close", "lab-campud", "lab-campus")
        assertEquals(listOf("lab-campus", "lab-camp", "lab-campud"),
            closestCanonicalValues("citygml:LAB_CAMPUS", candidates))
    }

    @Test
    fun `named suggestions rank exact names then partial names then closest IDs up to three`() {
        val names = mapOf(
            "lab-campuz" to listOf("Engineering"),
            "lab-campus-very-long-identifier" to listOf("Warehouse"),
            "zone-c" to listOf("North Lab Campus Annex"),
            "other-dataset" to listOf("Ｌａｂ　Ｃａｍｐｕｓ"),
        )
        assertEquals(listOf("other-dataset", "zone-c", "lab-campuz"),
            closestCanonicalValues("lab campus", names.keys, names))
    }
}
