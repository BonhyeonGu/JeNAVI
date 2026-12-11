package jenavi.sta

import com.fasterxml.jackson.databind.ObjectMapper
import jenavi.Ontology
import org.apache.jena.datatypes.TypeMapper
import org.apache.jena.datatypes.xsd.XSDDatatype
import org.apache.jena.query.Dataset
import org.apache.jena.rdf.model.Model
import org.apache.jena.rdf.model.ModelFactory
import org.apache.jena.rdf.model.RDFNode
import org.apache.jena.system.Txn
import org.apache.jena.vocabulary.RDF
import java.time.Instant

internal class StaActuationArchive(
    private val ontology: Ontology,
    private val mapper: ObjectMapper,
    private val base: String,
    private val from: Instant
) {
    private val sta = StaObservationRdf.NS
    private val cursorGraph = "urn:jenavi:sta2:task-cursor:$from"

    // Called inside the observation archive's restore transaction.
    fun copyStored(store: Dataset, target: Model) {
        target.add(store.getNamedModel(GRAPH))
    }

    fun overlay(live: Model, incoming: Model) {
        val rows = incoming.listStatements()
        try {
            rows.toList().filter { it.predicate != RDF.type }
                .map { it.subject to it.predicate }.distinct().forEach { (subject, property) ->
                live.removeAll(subject, property, null)
            }
        } finally {
            rows.close()
        }
        live.add(incoming)
    }

    fun cursor(store: Dataset): Long? = Txn.calculateRead(store) {
        val graph = store.getNamedModel(cursorGraph)
        graph.getResource(CURSOR).getProperty(graph.createProperty(HAS_ID))?.long
    }

    fun pendingTasks(store: Dataset): List<Long> = Txn.calculateRead(store) {
        val graph = store.getNamedModel(GRAPH)
        val status = graph.createProperty(sta + "status")
        val id = graph.createProperty(sta + "id")
        val tasks = graph.listResourcesWithProperty(RDF.type, graph.createResource(sta + "Task"))
        try {
            tasks.toList().filter {
                it.getProperty(status)?.resource?.uri in setOf(null, sta + "created", sta + "running")
            }.mapNotNull { it.getProperty(id)?.long }.sorted()
        } finally {
            tasks.close()
        }
    }

    fun persist(store: Dataset, incoming: Model, taskCursor: Long? = null) {
        if (incoming.isEmpty) return
        val previous = ModelFactory.createDefaultModel()
        try {
            val changed = Txn.calculateWrite(store) {
                val graph = store.getNamedModel(GRAPH)
                val subjects = incoming.listSubjects()
                try {
                    subjects.toList().forEach { subject ->
                        val rows = graph.listStatements(subject, null, null as RDFNode?)
                        try {
                            previous.add(rows)
                        } finally {
                            rows.close()
                        }
                    }
                } finally {
                    subjects.close()
                }
                val changed = !previous.isIsomorphicWith(incoming)
                if (changed) graph.remove(previous).add(incoming)
                taskCursor?.let { id ->
                    val checkpoint = store.getNamedModel(cursorGraph)
                    val property = checkpoint.createProperty(HAS_ID)
                    checkpoint.getResource(CURSOR).removeAll(property).addLiteral(property, id)
                }
                changed
            }
            if (changed) ontology.writeTx { model ->
                model.baseModel.remove(previous)
                overlay(model.baseModel, incoming)
            }
        } finally {
            previous.close()
        }
    }

    fun states(store: Dataset, snapshots: List<StaReportedStateSnapshot>, collectedAt: Instant) {
        val incoming = ModelFactory.createDefaultModel()
        try {
            Txn.executeRead(store) {
                val graph = store.getNamedModel(GRAPH)
                val json = TypeMapper.getInstance().getSafeTypeByName(RDF.uri + "JSON")
                for (snapshot in snapshots) {
                    val time = snapshot.reportedAt
                    if (time != null && time < from) continue
                    val latestUri = "urn:jenavi:sta2:reported-state:${snapshot.capabilityId}"
                    val previous = graph.getResource(latestUri).getProperty(RDF.value)?.string
                    val previousTime = graph.getResource(latestUri).getProperty(graph.createProperty(DCT + "date"))?.string
                    if (previousTime != null && time != null && time < Instant.parse(previousTime)) continue
                    if (previous != null && mapper.readTree(previous) == snapshot.state && previousTime == time?.toString()) continue
                    val capability = incoming.createResource("$base/TaskingCapabilities(${snapshot.capabilityId})")
                    val value = incoming.createTypedLiteral(snapshot.state.toString(), json)
                    val observed = incoming.createTypedLiteral(collectedAt.toString(), XSDDatatype.XSDdateTime)
                    for (uri in listOf(latestUri, "$latestUri:$collectedAt")) {
                        val record = incoming.createResource(uri)
                            .addProperty(incoming.createProperty(DCT + "subject"), capability)
                            .addProperty(incoming.createProperty(DCT + "source"), incoming.createResource(snapshot.source))
                            .addProperty(incoming.createProperty(DCT + "created"), observed)
                            .addProperty(RDF.value, value)
                        if (time != null) record.addProperty(incoming.createProperty(DCT + "date"),
                            incoming.createTypedLiteral(time.toString(), XSDDatatype.XSDdateTime))
                        if (uri != latestUri) record.addProperty(incoming.createProperty(DCT + "isVersionOf"), incoming.createResource(latestUri))
                    }
                }
            }
            persist(store, incoming)
        } finally {
            incoming.close()
        }
    }

    private companion object {
        const val GRAPH = "urn:jenavi:sta2:actuation"
        const val CURSOR = "urn:jenavi:sta2:task-cursor"
        const val HAS_ID = "urn:jenavi:sta2:task-cursor:id"
        const val DCT = "http://purl.org/dc/terms/"
    }
}
