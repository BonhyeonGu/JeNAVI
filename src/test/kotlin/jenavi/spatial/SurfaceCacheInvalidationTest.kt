package jenavi.spatial

import jenavi.OntQuery
import jenavi.Ontology
import jenavi.OntologyLoadSummary
import jenavi.WebController
import jenavi.city.CityRepository
import jenavi.city.CityService
import jenavi.contracts.IngestRequest
import jenavi.sta.StaObservationRdf
import jenavi.sta.StaObservationService
import org.apache.jena.ontology.OntModelSpec
import org.apache.jena.query.DatasetFactory
import org.apache.jena.rdf.model.ModelFactory
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito
import org.springframework.mock.web.MockMultipartFile
import java.io.StringReader
import java.nio.file.Files
import java.nio.file.Path

class SurfaceCacheInvalidationTest {
    @Test
    fun `ingest upload and SPARQL writes refresh cached window area`(@TempDir directory: Path) {
        val model = ModelFactory.createOntologyModel(OntModelSpec.OWL_MEM)
        try {
            val ontology = Mockito.spy(Ontology(model))
            val noImports = OntologyLoadSummary(0, 0, 0, emptyList(), emptyList(), 0)
            Mockito.doReturn(noImports).`when`(ontology).loadDefaultOntologies(false)
            Mockito.doReturn(noImports).`when`(ontology).loadOntologiesFrom(emptyList(), true, true)
            val controller = WebController(ontology, Mockito.mock(StaObservationService::class.java))
            val measure = measurement(ontology)
            model.read(StringReader(panel(1)), null, "TURTLE")
            assertEquals(6.0, measure().area)

            val ingest = IngestRequest(directory.toString(), "TURTLE", deleteAfter = true)
            val source = directory.resolve("window-surface.ttl")
            Files.writeString(source, panel(2))
            assertEquals(1, controller.ingestUpdates(ingest).body!!.data["successCount"])
            assertEquals(12.0, measure().area)

            Files.writeString(source, panel(3))
            assertEquals(1, controller.ingestDefinitions(ingest).body!!.data["successCount"])
            assertEquals(18.0, measure().area)

            Files.writeString(source, panel(4))
            assertEquals(1, controller.ingestFromDir(directory.toString(), true, "TURTLE").body!!.data["successCount"])
            assertEquals(24.0, measure().area)

            val upload = MockMultipartFile("files", "window-surface.ttl", "text/turtle", panel(5).toByteArray())
            assertEquals(1, controller.uploadRdf(listOf(upload), "TURTLE").body!!.data["successCount"])
            assertEquals(30.0, measure().area)

            OntQuery(ontology, cache = true).runSparql("INSERT DATA { ${panel(6)} }")
            val cached = measure()
            assertEquals(36.0, cached.area)
            ontology.writeTx {
                it.createResource("urn:test:observation").addProperty(
                    it.createProperty(StaObservationRdf.NS + "result"), "20.0")
            }
            assertSame(cached, measure())
        } finally {
            model.close()
        }
    }

    @Test
    fun `a dataset update refreshes measurements and a rolled back write preserves geometry`() {
        val dataset = DatasetFactory.createTxnMem()
        val model = ModelFactory.createOntologyModel(OntModelSpec.OWL_MEM)
        try {
            val ontology = Ontology(model).also { it.attachDataset(dataset) }
            val measure = measurement(ontology)
            ontology.writeTx { it.read(StringReader(panel(1)), null, "TURTLE") }
            assertEquals(6.0, measure().area)

            ontology.writeRdf(dataset) { dataset.defaultModel.read(StringReader(panel(2)), null, "TURTLE") }
            assertEquals(12.0, measure().area)

            assertThrows(IllegalStateException::class.java) {
                ontology.writeRdf(dataset) {
                    dataset.defaultModel.read(StringReader(panel(3)), null, "TURTLE")
                    error("Abort the RDF batch")
                }
            }
            assertEquals(12.0, measure().area)
        } finally {
            model.close()
            dataset.close()
        }
    }

    private fun measurement(ontology: Ontology): () -> EntityMeasurement {
        val service = SurfaceService(ontology, CityService(CityRepository(ontology)))
        val request = SurfaceRequest(mode = "measure", entityId = WINDOW)
        return { service.list(request).items.single() as EntityMeasurement }
    }

    private fun panel(number: Int): String = """
        <$WINDOW> a <https://dataset-dl.liris.cnrs.fr/rdf-owl-urban-data-ontologies/Ontologies/CityGML/2.0/building#Window> ;
            <${GEO}hasGeometry> <urn:test:panel:$number> .
        <urn:test:panel:$number> a <http://www.opengis.net/ont/gml#MultiSurface> ;
            <${GEO}asWKT> "<http://www.opengis.net/def/crs/EPSG/0/5186> MULTIPOLYGON Z (((200000 500000 10, 200003 500000 10, 200003 500000 12, 200000 500000 12, 200000 500000 10)))" .
    """.trimIndent()

    private companion object {
        const val WINDOW = "https://example.org/lab_pre#GML_window"
        const val GEO = "http://www.opengis.net/ont/geosparql#"
    }
}
