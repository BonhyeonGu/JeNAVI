package jenavi.sta

import com.fasterxml.jackson.databind.JsonNode
import org.apache.jena.datatypes.xsd.XSDDatatype
import org.apache.jena.rdf.model.Model
import org.apache.jena.rdf.model.ModelFactory
import org.apache.jena.rdf.model.Resource
import org.apache.jena.vocabulary.RDF
import java.net.URI
import java.time.Instant
import java.util.Locale

/** Maps only STA tasking fields; arbitrary device properties may contain connection secrets. */
object StaActuationRdf {
    const val NS = StaObservationRdf.NS
    private val statuses = setOf("created", "running", "completed", "rejected", "failed")

    fun definitions(rows: List<JsonNode>, base: String): Model = model { model ->
        for (row in rows) {
            val capability = entity(model, base, "TaskingCapabilities", "TaskingCapability", row)
            namedFields(capability, row)
            parameters(capability, row)
            val actuatorRow = row.get("Actuator")
            require(actuatorRow != null && actuatorRow.isObject) { "Capability requires an expanded Actuator" }
            val actuator = entity(model, base, "Actuators", "Actuator", actuatorRow)
            namedFields(actuator, actuatorRow)
            text(actuator, actuatorRow, "encodingType")
            capability.addProperty(model.createProperty(NS + "actuator"), actuator)
            val thingRow = row.get("Thing")
            require(thingRow != null && thingRow.isObject) { "Capability requires an expanded Thing" }
            val thing = entity(model, base, "Things", "Thing", thingRow)
            text(thing, thingRow, "name")
            capability.addProperty(model.createProperty(NS + "thing"), thing)
            row.get("ActuatableProperties")?.takeUnless { it.isNull }?.let { properties ->
                require(properties.isArray) { "ActuatableProperties must be an array" }
                for (propertyRow in properties) {
                    val property = entity(model, base, "ObservedProperties", "ObservedProperty", propertyRow)
                    namedFields(property, propertyRow)
                    capability.addProperty(model.createProperty(NS + "actuatableProperty"), property)
                }
            }
        }
    }

    fun task(row: JsonNode, base: String): Model = model { model ->
        val task = entity(model, base, "Tasks", "Task", row)
        parameters(task, row)
        val capability = row.get("TaskingCapability")
        require(capability != null && capability.isObject) { "Task requires an expanded TaskingCapability" }
        task.addProperty(model.createProperty(NS + "taskingCapability"),
            model.createResource(uri(base, "TaskingCapabilities", capability)))
        row.get("status")?.takeUnless { it.isNull }?.let {
            require(it.isTextual && it.textValue().lowercase(Locale.ROOT) in statuses) { "Unknown STA task status" }
            task.addProperty(model.createProperty(NS + "status"), model.createResource(NS + it.textValue().lowercase(Locale.ROOT)))
        }
        row.get("creationTime")?.takeUnless { it.isNull }?.let { time(task, "creationTime", it, instantOnly = true) }
        row.get("runTime")?.takeUnless { it.isNull }?.let { time(task, "runTime", it) }
        row.get("runLog")?.takeUnless { it.isNull }?.let {
            task.addProperty(model.createProperty(NS + "runLog"), if (it.isTextual) it.textValue() else it.toString())
        }
    }

    private fun model(block: (Model) -> Unit): Model {
        val result = ModelFactory.createDefaultModel()
        try { block(result); return result } catch (error: Exception) { result.close(); throw error }
    }

    private fun uri(base: String, collection: String, row: JsonNode): String {
        val root = URI(base)
        require(root.scheme in setOf("http", "https") && root.host != null && root.userInfo == null &&
            root.rawQuery == null && root.rawFragment == null) { "Invalid STA base URI" }
        val id = (row.get("id") ?: row.get("@iot.id"))?.asText()?.toLongOrNull()
        require(id != null && id >= 0) { "STA tasking ID must be a nonnegative integer" }
        return "${base.trimEnd('/')}/$collection($id)"
    }

    private fun entity(model: Model, base: String, collection: String, type: String, row: JsonNode): Resource {
        val resource = model.createResource(uri(base, collection, row))
        resource.addProperty(RDF.type, model.createResource(NS + type))
        val id = (row.get("id") ?: row.get("@iot.id")).asText().toLong()
        resource.addProperty(model.createProperty(NS + "id"), model.createTypedLiteral(id.toString(), XSDDatatype.XSDinteger))
        return resource
    }

    private fun namedFields(resource: Resource, row: JsonNode) {
        text(resource, row, "name")
        text(resource, row, "description")
    }

    private fun text(resource: Resource, row: JsonNode, field: String) {
        row.get(field)?.takeUnless { it.isNull }?.let {
            require(it.isTextual) { "STA $field must be text" }
            resource.addProperty(resource.model.createProperty(NS + field), it.textValue())
        }
    }

    private fun parameters(resource: Resource, row: JsonNode) {
        val value = row.get("taskingParameters")
        require(value != null && (value.isObject || value.isTextual)) { "Tasking parameters are required" }
        resource.addProperty(resource.model.createProperty(NS + "taskingParameters"),
            if (value.isTextual) value.textValue() else value.toString())
    }

    private fun time(subject: Resource, field: String, value: JsonNode, instantOnly: Boolean = false) {
        require(value.isTextual || value.isObject) { "Task time must be an instant or interval" }
        val parts = if (value.isTextual) value.textValue().split('/') else {
            require(value.path("start").isTextual) { "Task time start is required" }
            val end = value.get("end")?.takeUnless { it.isNull }
            require(end == null || end.isTextual) { "Task time end must be text" }
            listOfNotNull(value["start"].textValue(), end?.textValue())
        }
        require(parts.size in 1..2 && (!instantOnly || parts.size == 1)) { "Invalid task time interval" }
        val start = Instant.parse(parts[0])
        val end = parts.getOrNull(1)?.let(Instant::parse)
        require(end == null || end >= start) { "Task time interval ends before it starts" }
        val model = subject.model
        val node = model.createResource(subject.uri + "/" + field)
        subject.addProperty(model.createProperty(NS + field), node)
        node.addProperty(RDF.type, model.createResource(NS + if (end == null) "TimeInstant" else "TimePeriod"))
        node.addProperty(model.createProperty(NS + if (end == null) "inXSDDateTime" else "start"),
            model.createTypedLiteral(start.toString(), XSDDatatype.XSDdateTime))
        end?.let { node.addProperty(model.createProperty(NS + "end"), model.createTypedLiteral(it.toString(), XSDDatatype.XSDdateTime)) }
    }
}
