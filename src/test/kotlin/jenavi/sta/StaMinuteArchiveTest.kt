package jenavi.sta

import com.fasterxml.jackson.databind.ObjectMapper
import org.apache.jena.query.DatasetFactory
import org.apache.jena.rdf.model.Model
import org.apache.jena.system.Txn
import org.apache.jena.vocabulary.RDF
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant

class StaMinuteArchiveTest {
    private val mapper = ObjectMapper()
    private val base = "https://example.test/v2.0"
    private val sta = StaObservationRdf.NS

    @Test
    fun `latest sample replaces an earlier page and removes its time resources`() {
        val dataset = DatasetFactory.createTxnMem()
        try {
            save(dataset, 19, 100, "2026-11-22T03:00:02Z")
            val replacement = save(dataset, 19, 101, "2026-11-22T03:00:59Z")
            assertNotNull(replacement)
            assertEquals("$base/Observations(100)", replacement?.replaced?.uri)
            assertEquals(Instant.parse("2026-11-22T03:00:02Z"), replacement?.replaced?.timestamp)
            Txn.executeRead(dataset) {
                val model = dataset.defaultModel
                assertEquals(setOf(101L), observationIds(model))
                for (suffix in listOf("", "/phenomenonTime", "/resultTime", "/validTime")) {
                    assertFalse(model.contains(model.createResource("$base/Observations(100)$suffix"), null))
                }
                assertTrue(model.contains(model.createResource("$base/Observations(101)/resultTime"), RDF.type))
            }
        } finally {
            dataset.close()
        }
    }

    @Test
    fun `timestamp wins before ID and equal times use the higher ID across sampler instances`() {
        val dataset = DatasetFactory.createTxnMem()
        try {
            save(dataset, 19, 100, "2026-11-22T03:00:50Z")
            assertNull(save(dataset, 19, 200, "2026-11-22T03:00:20Z"))
            assertNull(save(dataset, 19, 99, "2026-11-22T03:00:50Z"))
            assertNull(save(dataset, 19, 100, "2026-11-22T03:00:50Z"))
            assertNotNull(save(dataset, 19, 101, "2026-11-22T03:00:50Z"))
            Txn.executeRead(dataset) {
                assertEquals(setOf(101L), observationIds(dataset.defaultModel))
            }
        } finally {
            dataset.close()
        }
    }

    @Test
    fun `adjacent minute and different stream retain separate observations`() {
        val dataset = DatasetFactory.createTxnMem()
        try {
            save(dataset, 19, 100, "2026-11-22T03:00:59.999Z")
            save(dataset, 19, 101, "2026-11-22T03:01:00Z")
            save(dataset, 20, 102, "2026-11-22T03:00:59.999Z")
            Txn.executeRead(dataset) {
                assertEquals(setOf(100L, 101L, 102L), observationIds(dataset.defaultModel))
            }
            val sampler = StaMinuteArchive(60)
            assertEquals(sampler.bucket(Instant.parse("2026-11-22T03:00:00Z")),
                sampler.bucket(Instant.parse("2026-11-22T03:00:59.999Z")))
            assertEquals(sampler.bucket(Instant.parse("2026-11-22T03:00:00Z")) + 1,
                sampler.bucket(Instant.parse("2026-11-22T03:01:00Z")))
        } finally {
            dataset.close()
        }
    }

    private fun save(dataset: org.apache.jena.query.Dataset, stream: Long, id: Long, time: String): StaMinuteArchive.Write? {
        val row = mapper.readTree("""{"id":$id,"phenomenonTime":"$time","resultTime":"$time",
            "validTime":"2026-11-22T03:00:00Z/2026-11-22T03:05:00Z","result":{"co2":$id}}""")
        val observation = StaObservationRdf.parse("$base/Datastreams($stream)", row)
        try {
            return Txn.calculateWrite(dataset) {
                StaMinuteArchive(60).store(dataset.defaultModel, stream, id, observation)
            }
        } finally {
            observation.model.close()
        }
    }

    private fun observationIds(model: Model): Set<Long> {
        val observations = model.listResourcesWithProperty(RDF.type, model.createResource(sta + "Observation"))
        try {
            return observations.toList().map { it.getProperty(model.createProperty(sta + "id")).long }.toSet()
        } finally {
            observations.close()
        }
    }
}
