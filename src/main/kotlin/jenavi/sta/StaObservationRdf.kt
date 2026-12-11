package jenavi.sta

import com.fasterxml.jackson.databind.JsonNode
import org.apache.jena.datatypes.TypeMapper
import org.apache.jena.datatypes.xsd.XSDDatatype
import org.apache.jena.rdf.model.Model
import org.apache.jena.rdf.model.ModelFactory
import org.apache.jena.rdf.model.Resource
import org.apache.jena.vocabulary.RDF
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Instant

data class MappedObservation(
    val uri: String,
    val model: Model,
    val result: JsonNode,
    val time: String,
    val timestamp: Instant,
)

object StaObservationRdf {
    const val NS = "https://paper.9bon.org/ontologies/sensorthings/2.0#"
    private val jsonDatatype = TypeMapper.getInstance().getSafeTypeByName(RDF.uri + "JSON")
    private val collections = setOf("Observations", "Datastreams", "Features")

    fun entityUri(base: String, collection: String, id: JsonNode): String {
        val root = URI(base)
        require(root.scheme in setOf("http", "https") && root.host != null && root.userInfo == null &&
            root.rawQuery == null && root.rawFragment == null) { "Invalid STA base URI" }
        require(collection in collections) { "Unsupported STA collection" }
        require(id.isIntegralNumber || id.isTextual) { "STA entity ID must be an integer or string" }
        val key = if (id.isIntegralNumber) {
            id.asText()
        } else {
            require(id.textValue().isNotBlank() && id.textValue().none { it.isISOControl() }) { "Invalid STA string ID" }
            val escaped = id.textValue().replace("'", "''")
            "'" + URLEncoder.encode(escaped, StandardCharsets.UTF_8).replace("+", "%20") + "'"
        }
        return base.trimEnd('/') + "/$collection($key)"
    }

    internal fun timestamp(observation: JsonNode): Instant {
        val phenomenon = parseTime(observation.get("phenomenonTime"))
        return phenomenon.end ?: phenomenon.start
    }

    fun parse(streamUri: String, observation: JsonNode): MappedObservation {
        require(observation.isObject && observation.has("result")) { "Observation result is required" }
        val separator = streamUri.lastIndexOf("/Datastreams(")
        require(separator > 0 && streamUri.endsWith(')')) { "Expected a canonical Datastream URI" }
        val base = streamUri.substring(0, separator)
        val id = observation.get("id") ?: observation.get("@iot.id")
        require(id != null) { "Observation ID is required" }
        val uri = entityUri(base, "Observations", id)
        val phenomenon = parseTime(observation.get("phenomenonTime"))
        val resultTime = observation.get("resultTime")?.takeUnless { it.isNull }?.let(::parseTime)
        require(resultTime?.end == null) { "resultTime must be an instant" }
        val validTime = observation.get("validTime")?.takeUnless { it.isNull }?.let(::parseTime)
        require(validTime == null || validTime.end != null) { "validTime must be a period" }
        val properties = observation.get("properties")?.takeUnless { it.isNull }
        require(properties == null || properties.isObject) { "Observation properties must be an object" }
        val feature = observation.get("ProximateFeatureOfInterest")?.takeUnless { it.isNull }
        val featureUri = feature?.let {
            val featureId = it.get("id") ?: it.get("@iot.id")
            require(featureId != null) { "Expanded Feature requires an ID" }
            entityUri(base, "Features", featureId)
        }
        val model = ModelFactory.createDefaultModel()
        try {
            val subject = model.createResource(uri)
                .addProperty(RDF.type, model.createResource(NS + "Observation"))
                .addProperty(model.createProperty(NS + "datastream"), model.createResource(streamUri))
                .addProperty(model.createProperty(NS + "result"), model.createTypedLiteral(observation["result"].toString(), jsonDatatype))
            val idLiteral = if (id.isIntegralNumber) model.createTypedLiteral(id.asText(), XSDDatatype.XSDinteger)
                else model.createLiteral(id.textValue())
            subject.addProperty(model.createProperty(NS + "id"), idLiteral)
            addTime(model, subject, "phenomenonTime", phenomenon)
            resultTime?.let { addTime(model, subject, "resultTime", it) }
            validTime?.let { addTime(model, subject, "validTime", it) }
            properties?.let { subject.addProperty(model.createProperty(NS + "properties"), it.toString()) }
            featureUri?.let {
                subject.addProperty(model.createProperty(NS + "proximateFeatureOfInterest"), model.createResource(it))
            }
            val latest = phenomenon.end ?: phenomenon.start
            return MappedObservation(uri, model, observation["result"].deepCopy(), latest.toString(), latest)
        } catch (error: Exception) {
            model.close()
            throw error
        }
    }

    private data class TimeValue(val start: Instant, val end: Instant?)

    private fun parseTime(value: JsonNode?): TimeValue {
        require(value != null && (value.isTextual || value.isObject)) { "Observation time is required" }
        val parts = if (value.isTextual) value.textValue().split('/') else {
            require(value.path("start").isTextual) { "Time start is required" }
            val end = value.get("end")?.takeUnless { it.isNull }
            require(end == null || end.isTextual) { "Time end must be a timestamp" }
            listOfNotNull(value["start"].textValue(), end?.textValue())
        }
        require(parts.size in 1..2) { "Invalid time interval" }
        val start = Instant.parse(parts[0])
        val end = parts.getOrNull(1)?.let(Instant::parse)
        require(end == null || end >= start) { "Time interval ends before it starts" }
        return TimeValue(start, end)
    }

    private fun addTime(model: Model, observation: Resource, predicate: String, value: TimeValue) {
        val node = model.createResource(observation.uri + "/" + predicate)
        observation.addProperty(model.createProperty(NS + predicate), node)
        if (value.end == null) {
            node.addProperty(RDF.type, model.createResource(NS + "TimeInstant"))
            node.addProperty(model.createProperty(NS + "inXSDDateTime"), model.createTypedLiteral(value.start.toString(), XSDDatatype.XSDdateTime))
        } else {
            node.addProperty(RDF.type, model.createResource(NS + "TimePeriod"))
            node.addProperty(model.createProperty(NS + "start"), model.createTypedLiteral(value.start.toString(), XSDDatatype.XSDdateTime))
            node.addProperty(model.createProperty(NS + "end"), model.createTypedLiteral(value.end.toString(), XSDDatatype.XSDdateTime))
        }
    }
}
