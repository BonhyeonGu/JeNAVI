package jenavi.sta

import com.fasterxml.jackson.databind.ObjectMapper
import jenavi.Ontology
import org.apache.jena.query.DatasetFactory
import org.apache.jena.rdf.model.ModelFactory
import org.apache.jena.system.Txn
import org.apache.jena.vocabulary.RDF
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant

class StaActuationArchiveTest {
    @Test
    fun `task refresh replaces status and preserves the durable cursor`() {
        val ontology = Ontology.createForStartup(false)
        val store = DatasetFactory.createTxnMem()
        val mapper = ObjectMapper()
        val base = "https://example.test/v2.0"
        val sta = StaObservationRdf.NS
        val archive = StaActuationArchive(ontology, mapper, base, Instant.parse("2026-11-18T15:00:00Z"))
        fun save(status: String, cursor: Long? = null) {
            val row = mapper.readTree("""{"id":42,"status":"$status","taskingParameters":{"power":"on"},
                "creationTime":{"start":"2026-11-19T00:00:00Z"},"TaskingCapability":{"id":7}}""")
            val model = StaActuationRdf.task(row, base)
            try { archive.persist(store, model, cursor) } finally { model.close() }
        }
        try {
            save("Running", 42L)
            assertEquals(listOf(42L), archive.pendingTasks(store))
            save("Completed")
            assertEquals(42L, archive.cursor(store))
            assertTrue(archive.pendingTasks(store).isEmpty())
            ontology.readTx {
                val task = it.getResource("$base/Tasks(42)")
                val status = it.createProperty(sta + "status")
                assertTrue(task.hasProperty(status, it.createResource(sta + "completed")))
                assertFalse(task.hasProperty(status, it.createResource(sta + "running")))
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun `reported state history stores changes and separates report time from collection time`() {
        val ontology = Ontology.createForStartup(false)
        val store = DatasetFactory.createTxnMem()
        val mapper = ObjectMapper()
        val from = Instant.parse("2026-11-18T15:00:00Z")
        val archive = StaActuationArchive(ontology, mapper, "https://example.test/v2.0", from)
        val report = StaReportedStateSnapshot(7, mapper.readTree("""{"level":30}"""),
            "https://console.example.test/api/actuators")
        val collected = from.plusSeconds(20)
        try {
            archive.states(store, listOf(report), collected)
            archive.states(store, listOf(report), collected.plusSeconds(5))
            val update = report.copy(state = mapper.readTree("""{"level":40}"""), reportedAt = collected.plusSeconds(8))
            archive.states(store, listOf(update), collected.plusSeconds(10))
            val model = ModelFactory.createDefaultModel()
            try {
                Txn.executeRead(store) { archive.copyStored(store, model) }
                val latest = model.getResource("urn:jenavi:sta2:reported-state:7")
                assertEquals("""{"level":40}""", latest.getProperty(RDF.value).string)
                assertEquals(collected.plusSeconds(10).toString(),
                    latest.getProperty(model.createProperty("http://purl.org/dc/terms/created")).string)
                assertEquals(collected.plusSeconds(8).toString(),
                    latest.getProperty(model.createProperty("http://purl.org/dc/terms/date")).string)
                val reports = model.listResourcesWithProperty(model.createProperty("http://purl.org/dc/terms/isVersionOf"), latest)
                try { assertEquals(2, reports.toList().size) } finally { reports.close() }
            } finally {
                model.close()
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun `room sensor payload includes stored light capability definitions and command IDs`() {
        val ontology = Ontology.createForStartup(false)
        val mapper = ObjectMapper()
        val sta = StaObservationRdf.NS
        val room = "urn:room:capability-display"
        val thing = "$STA_TASK_BASE/Things(8)"
        val definitions = mapper.readTree("""
            {"type":"DataRecord","label":"UNIQON_LIGHT_CONTROLLER_LIGHT2","fields":[
              {"name":"power","type":"Category","label":"power","constraint":{"values":["on","off"]},
               "description":"Turn the power on or off"},
              {"name":"level","type":"Quantity","label":"level","uom":{"code":"%","symbol":"%"},
               "description":"Level(Brightness), 0 to 100%"}
            ]}
        """.trimIndent())
        val imported = StaActuationRdf.definitions(listOf(mapper.readTree("""
            {"id":7,"name":"Power and brightness","taskingParameters":$definitions,
             "Actuator":{"id":7},"Thing":{"id":8,"name":"SMARTCITYLAB_LIGHT2"}}
        """.trimIndent())), STA_TASK_BASE)
        try {
            ontology.writeTx { model ->
                model.add(imported)
                model.getResource(thing).addProperty(
                    model.createProperty("https://paper.9bon.org/ontologies/citylink/1.0#locatedInCityObject"),
                    model.createResource(room))
                model.createResource("$STA_TASK_BASE/TaskingCapabilities(9)")
                    .addProperty(RDF.type, model.createResource(sta + "TaskingCapability"))
                    .addProperty(model.createProperty(sta + "thing"), model.createResource(thing))
                    .addProperty(model.createProperty(sta + "name"), "Without a definition")
            }
        } finally {
            imported.close()
        }
        val collector = StaObservationService(ontology, mapper, STA_TASK_BASE, "", "", false, 15, "unused",
            startOnBoot = false)
        try {
            val payload = mapper.writeValueAsString(StaRoomReadingsController(collector).sensors(room))
            val device = mapper.readTree(payload).path("devices").single()
            assertEquals(mapper.readTree("""["Power and brightness","Without a definition"]"""), device.path("capabilities"))
            assertEquals(mapper.readTree("""
                [{"id":7,"name":"Power and brightness","parameters":$definitions},
                 {"id":9,"name":"Without a definition","parameters":null}]
            """.trimIndent()), device.path("capabilityDetails"))
        } finally {
            collector.stop()
        }
    }

    @Test
    fun `room readings keep last request separate from last completed settings`() {
        val ontology = Ontology.createForStartup(false)
        val mapper = ObjectMapper()
        val sta = StaObservationRdf.NS
        val room = "urn:room:task-display"
        val capability = "$STA_TASK_BASE/TaskingCapabilities(7)"
        val thing = "$STA_TASK_BASE/Things(8)"
        ontology.writeTx { model ->
            model.createResource(thing).addProperty(RDF.type, model.createResource(sta + "Thing"))
                .addProperty(model.createProperty(sta + "name"), "Room blind")
                .addProperty(model.createProperty("https://paper.9bon.org/ontologies/citylink/1.0#locatedInCityObject"),
                    model.createResource(room))
            model.createResource(capability).addProperty(RDF.type, model.createResource(sta + "TaskingCapability"))
                .addProperty(model.createProperty(sta + "thing"), model.createResource(thing))
                .addProperty(model.createProperty(sta + "name"), "Move blind")
            listOf(Triple(1, "Completed", "open"), Triple(2, "Failed", "close")).forEach { (id, status, action) ->
                val task = StaActuationRdf.task(mapper.readTree("""{"id":$id,"status":"$status",
                    "creationTime":"2026-11-19T03:00:0${id}Z","taskingParameters":{"motor":"$action"},
                    "runLog":{"ok":false},"TaskingCapability":{"id":7}}"""), STA_TASK_BASE)
                try { model.add(task) } finally { task.close() }
            }
        }
        val collector = StaObservationService(ontology, mapper, STA_TASK_BASE, "", "", false, 15, "unused",
            startOnBoot = false)
        try {
            val device = collector.roomReadings(room).devices.single()
            assertEquals(2L, device.lastTask?.id)
            assertEquals("failed", device.lastTask?.status)
            assertEquals("open", device.lastCompletedTask?.parameters?.path("motor")?.asText())
            assertEquals(1L, device.lastCompletedTask?.id)
            ontology.readTx { model ->
                val task = readTaskInModel(model, 2L, mapper)
                assertEquals(7L, task?.capabilityId)
                assertEquals(false, task?.runLog?.path("ok")?.asBoolean())
            }
        } finally {
            collector.stop()
        }
    }
}
