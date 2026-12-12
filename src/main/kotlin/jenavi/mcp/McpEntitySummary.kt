package jenavi.mcp

import com.fasterxml.jackson.databind.ObjectMapper
import jenavi.readSparql
import jenavi.spatial.SpatialGeometry
import jenavi.sta.StaObservationRdf
import jenavi.sta.StaObservationService
import jenavi.v1.EntityReference
import jenavi.v1.EntityService
import jenavi.v1.EntitySpace
import org.apache.jena.query.Dataset
import org.apache.jena.query.ParameterizedSparqlString
import org.apache.jena.rdf.model.RDFNode
import org.apache.jena.rdf.model.Resource
import org.apache.jena.vocabulary.RDF
import org.apache.jena.vocabulary.RDFS

internal class McpEntitySummary(
    private val sta: StaObservationService,
    private val entities: EntityService,
    private val mapper: ObjectMapper,
) {
    fun summarize(id: String, includeIris: Boolean = false): Map<String, Any> {
        val buildings = entities.referenceCities.details()
        val catalog = entities.catalogItems(buildings)
        val building = buildings.firstOrNull { id == it.cityModelUri || id == it.indoorUri }
        val floorBuilding = buildings.firstOrNull { it.levels.any { level -> level.id == id } }
        val floor = floorBuilding?.levels?.firstOrNull { it.id == id }
        val item = catalog.firstOrNull { it.id == id }
            ?: catalog.firstOrNull { id in it.aliases || building != null && it.building?.id == building.id && "building" in it.kinds }

        return sta.readCombinedDataset { dataset ->
            val resource = dataset.defaultModel.getResource(id)
            val kinds = when {
                floor != null -> listOf("floor")
                item != null -> item.kinds
                else -> resources(resource, RDF.type.uri).map { it.localName.orEmpty() }
                    .filter(String::isNotEmpty).distinct().sorted()
            }
            val spaces = item?.let { it.installedSpaces + it.relatedSpaces }.orEmpty()
            val buildingRef = item?.building ?: floorBuilding?.let { EntityReference(it.id, it.name) }
                ?: spaces.mapNotNull { it.building }.distinct().singleOrNull()
            val floorRef = item?.floor ?: floor?.let { EntityReference(it.id, it.label) }
                ?: spaces.mapNotNull { it.floor }.distinct().singleOrNull()
            val name = item?.name ?: floor?.label ?: label(resource)
            buildMap {
                put("id", id)
                put("name", name)
                put("kinds", kinds)
                buildingRef?.let { put("building", it) }
                floorRef?.let { put("floor", it) }
                val description = item?.description ?: literal(resource, STA + "description") ?: literal(resource, RDFS.comment.uri)
                description?.let { put("description", it) }

                val isRoom = "space" in kinds || "Room" in kinds
                val entityId = if (isRoom) item?.id ?: id else id
                val attributes = attributes(dataset, entityId, includeIris)
                if (isRoom || attributes.isNotEmpty()) put("attributes", attributes)
                if (isRoom) {
                    val roomId = entityId
                    val roomIds = item?.aliases.orEmpty().toSet() + roomId
                    val devices = catalog.filter { device ->
                        "device" in device.kinds && device.installedSpaces.any { it.id in roomIds }
                    }
                    put("devices", mapOf(
                        "counts" to listOf("device", "sensor", "actuator").associateWith { kind ->
                            devices.count { kind in it.kinds }
                        },
                        "names" to devices.map { it.name }.distinct().sorted().take(30),
                    ))
                    put("indoorIds", item?.aliases.orEmpty())
                    put("openingNote", "Only doors linked to this room in IndoorGML are listed. Use find_nearby for windows and unlinked doors.")
                    put("doors", catalog.filter { door ->
                        "door" in door.kinds && door.relatedSpaces.any { it.id == roomId }
                    }.sortedBy { it.name }.map { EntityReference(it.id, it.name) })
                }
                if (item != null && "device" in kinds) {
                    spaceReference(item.installedSpaces)?.let { put("installedSpace", it) }
                    location(resource)?.let { put("location", it) }
                    put("datastreams", item.streams.map { stream ->
                        buildMap {
                            put("id", stream.id)
                            put("metrics", stream.metrics.map { it.name }.distinct().sorted())
                            spaceReference(stream.observedTargets)?.let { put("observedSpace", it) }
                        }
                    })
                    put("capabilityCount", item.capabilities.size)
                }
                if ("metric" in kinds) put("datastreamCount", item?.streams?.size ?: 0)
                building?.let {
                    put("spaceCount", it.spaceCount)
                    put("floorCount", it.levels.size)
                    put("transitionCount", it.transitionCount)
                }
                floor?.let {
                    put("spaceCount", it.spaceCount)
                    it.elevation?.let { elevation -> put("elevation", elevation) }
                }
                put("more", "Use view=details to list every relation.")
            }
        }
    }

    private fun attributes(dataset: Dataset, id: String, includeIris: Boolean): Map<String, Any> {
        val query = ParameterizedSparqlString(cityAttributeValuesQuery()).apply { setIri("entity", id) }
        return readSparql(query.toString(), dataset) { _, execution ->
            val rows = execution.execSelect()
            val attributes = linkedMapOf<String, MutableSet<Any>>()
            while (rows.hasNext()) {
                val row = rows.nextSolution()
                val name = row.get("name")?.takeIf(RDFNode::isLiteral)?.asLiteral()?.string
                    ?: row.getResource("attribute").localName
                    ?: row.getResource("valuePredicate").localName
                val value = plainValue(row.get("value"), includeIris)
                val unit = row.get("unit")?.let { plainValue(it, includeIris) }
                attributes.getOrPut(name) { linkedSetOf() }.add(if (unit == null) value else mapOf("value" to value, "unit" to unit))
            }
            attributes.mapValues { (_, values) -> if (values.size == 1) values.first() else values.toList() }
        }
    }

    private fun plainValue(node: RDFNode, includeIris: Boolean): Any {
        if (node.isURIResource) {
            val iri = node.asResource().uri
            return if (includeIris) iri else McpAliases.compact(iri)
        }
        if (!node.isLiteral) return node.toString()
        val literal = node.asLiteral()
        return when (val value = runCatching { literal.value }.getOrNull()) {
            is Number, is Boolean -> value
            else -> literal.lexicalForm
        }
    }

    private fun location(thing: Resource): Map<String, Any>? =
        resources(thing, STA + "hasLocation").sortedBy { it.uri }.firstNotNullOfOrNull { source ->
            val json = literal(source, STA + "location") ?: return@firstNotNullOfOrNull null
            val point = runCatching { mapper.readTree(json) }.getOrNull() ?: return@firstNotNullOfOrNull null
            val coordinates = point.path("coordinates")
            if (point.path("type").asText() != "Point" || !coordinates.isArray || coordinates.any { !it.isNumber }) {
                return@firstNotNullOfOrNull null
            }
            val position = SpatialGeometry.point(coordinates.map { it.asDouble() }, "OGC:CRS84")
                ?: return@firstNotNullOfOrNull null
            val projected = if (position.z.isNaN()) listOf(position.x, position.y) else listOf(position.x, position.y, position.z)
            mapOf("crs" to "EPSG:5186", "coordinates" to projected, "source" to source.uri)
        }

    private fun spaceReference(spaces: List<EntitySpace>): Any? {
        val references = spaces.map { EntityReference(it.id, it.name) }
        return if (references.size <= 1) references.firstOrNull() else references
    }

    private fun label(resource: Resource): String =
        literal(resource, STA + "name") ?: literal(resource, SKOS + "prefLabel")
            ?: literal(resource, SKOS + "altLabel") ?: literal(resource, RDFS.label.uri)
            ?: resource.localName ?: resource.uri

    private fun literal(resource: Resource, predicate: String): String? =
        resource.getProperty(resource.model.getProperty(predicate))?.`object`?.takeIf { it.isLiteral }?.asLiteral()?.string

    private fun resources(resource: Resource, predicate: String): List<Resource> {
        val statements = resource.listProperties(resource.model.getProperty(predicate))
        return try {
            statements.toList().map { it.`object` }.filter(RDFNode::isURIResource).map(RDFNode::asResource)
        } finally { statements.close() }
    }

    private companion object {
        const val STA = StaObservationRdf.NS
        const val SKOS = "http://www.w3.org/2004/02/skos/core#"
    }
}
