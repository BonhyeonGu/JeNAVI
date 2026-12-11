package jenavi.sta

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.apache.jena.rdf.model.Model
import org.apache.jena.rdf.model.Resource
import org.apache.jena.vocabulary.RDF
import java.time.Instant

data class StaTaskReading(
    val id: Long,
    val capabilityId: Long,
    val status: String,
    val parameters: JsonNode?,
    val creationTime: String?,
    val runLog: JsonNode?
)

internal const val STA_TASK_BASE = "http://aidtlab.com:49711/FROST-Server/v2.0"
private val sta = StaObservationRdf.NS
private val capabilityUri = Regex("""${Regex.escape(STA_TASK_BASE)}/TaskingCapabilities\(([0-9]+)\)""")

internal fun taskingCapabilityId(uri: String): Long? =
    capabilityUri.matchEntire(uri)?.groupValues?.get(1)?.toLongOrNull()

internal fun readTaskInModel(model: Model, id: Long, mapper: ObjectMapper): StaTaskReading? =
    readTaskResource(model.getResource("$STA_TASK_BASE/Tasks($id)"), mapper)

internal fun readTaskResource(task: Resource, mapper: ObjectMapper, includeLog: Boolean = true): StaTaskReading? {
    val model = task.model
    fun field(name: String) = model.createProperty(sta + name)
    fun text(name: String): String? = task.getProperty(field(name))?.`object`?.takeIf { it.isLiteral }?.asLiteral()?.string
    fun json(text: String): JsonNode = runCatching { mapper.readTree(text) }.getOrNull() ?: mapper.nodeFactory.textNode(text)
    if (!task.hasProperty(RDF.type, model.createResource(sta + "Task"))) return null
    val id = text("id")?.toLongOrNull() ?: return null
    val capability = task.getPropertyResourceValue(field("taskingCapability"))?.uri ?: return null
    val capId = taskingCapabilityId(capability) ?: return null
    val status = task.getPropertyResourceValue(field("status"))?.localName ?: "created"
    val created = task.getPropertyResourceValue(field("creationTime"))?.getProperty(field("inXSDDateTime"))
        ?.`object`?.takeIf { it.isLiteral }?.asLiteral()?.string?.let { runCatching { Instant.parse(it).toString() }.getOrNull() }
    return StaTaskReading(id, capId, status, text("taskingParameters")?.let(::json)?.takeIf { it.isObject },
        created, if (includeLog) text("runLog")?.let(::json) else null)
}
