package jenavi.mcp

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import jenavi.spatial.SpatialGeometry
import jenavi.spatial.SurfaceRequest
import jenavi.spatial.SurfaceService
import jenavi.sta.StaObservationRdf
import jenavi.sta.StaObservationService
import jenavi.v1.EntityService
import jenavi.v1.ObservationRequest
import jenavi.v1.ObservationService
import jenavi.v1.SpaceReferences
import jenavi.v1.UnresolvedReference
import jenavi.v1.UnresolvedReferencesException
import jenavi.v1.closestCanonicalValues
import jenavi.v1.normalizeSearchText
import jenavi.v1.routeSpaceIds
import org.apache.jena.rdf.model.Model
import org.apache.jena.rdf.model.RDFNode
import org.apache.jena.vocabulary.RDF
import java.net.URI

/** Resolves references independently of the filters that may leave a result empty. */
class McpReferences(
    private val entities: EntityService,
    private val sta: StaObservationService,
    private val mapper: ObjectMapper,
    private val observations: ObservationService,
) {
    private data class Reference(val field: String, val original: String, val expanded: String)

    fun validate(name: String, original: ObjectNode, expanded: ObjectNode) {
        if (name in observationModes) validateObservation(name, expanded)
        validateSpatialArguments(name, expanded)
        val refs = buildList {
            fun fields(before: ObjectNode, after: ObjectNode, names: List<String>, prefix: String = "") {
                for (field in names) {
                    val input = before.get(field) ?: continue
                    val value = after.path(field)
                    if (input.isArray) input.forEachIndexed { index, item ->
                        add(Reference("$prefix$field[$index]", item.asText(), value[index].asText()))
                    } else add(Reference("$prefix$field", input.asText(), value.asText()))
                }
            }
            fields(original, expanded, when (name) {
                "find_entities" -> listOf("id", "building", "floor", "space")
                "describe_entity" -> listOf("id")
                in observationModes -> listOf("thing", "metric", "building", "floor", "space", "datastream")
                "plan_route" -> listOf("building", "from", "to", "blockedSpaces", "blockedTransitions")
                "find_nearby" -> listOf("originId", "originIds", "targetIds", "building")
                "list_surfaces" -> listOf("geometryId", "building", "entityId", "entityIds")
                "list_room_actuators" -> listOf("space")
                else -> emptyList()
            })
            if (name == "aggregate_observations") original.path("groups").forEachIndexed { index, group ->
                fields(group as ObjectNode, expanded.path("groups")[index] as ObjectNode, listOf("space", "things"), "groups[$index].")
            }
        }
        if (refs.isEmpty()) return
        refs.forEach { ref ->
            require(ref.original.isNotBlank() && ref.original.length <= 2048) { "${ref.field} must contain 1 to 2048 characters" }
        }
        val city = entities.referenceCities
        val buildings by lazy { city.details() }
        val spaceReferences by lazy { SpaceReferences(buildings) }
        val catalogSpaces by lazy { buildings.flatMap { it.spaces }.flatMap { listOfNotNull(it.cityUri, it.uri) }.distinct() }
        val unresolved = mutableListOf<UnresolvedReference>()
        val localRouteBuilding by lazy {
            expanded.get("building")?.asText()?.takeIf { unresolved.none { it.field == "building" } }
                ?.let { city.resolveBuilding(it) }
        }
        val localRouteSpaces by lazy { localRouteBuilding?.let(::routeSpaceIds).orEmpty() }
        val localTransitions by lazy { localRouteBuilding?.transitions?.mapTo(mutableSetOf()) { it.uri }.orEmpty() }
        val routeSpaces by lazy { buildings.flatMap(::routeSpaceIds).toSet() }
        val transitions by lazy { buildings.flatMap { it.transitions }.map { it.uri }.distinct() }
        val floors by lazy { buildings.flatMap { it.levels }.distinctBy { it.id } }
        val graphRefs = mutableListOf<Reference>()
        for (ref in refs) {
            when (kind(ref.field)) {
                "building" -> city.buildingReference(ref.expanded)?.let { unresolved += it.copy(value = ref.original) }
                "floor" -> if (floors.none { it.id.equals(ref.expanded, true) || it.label.equals(ref.expanded, true) }) {
                    unresolved += unresolved(ref, floors.map { it.id })
                }
                "from", "to", "blockedSpaces" -> if (ref.expanded !in localRouteSpaces && ref.expanded !in routeSpaces) {
                    unresolved += unresolved(ref, routeSpaces.map(spaceReferences::canonicalId), spaceReferences.names)
                }
                "blockedTransitions" -> if (ref.expanded !in localTransitions && ref.expanded !in transitions) {
                    unresolved += unresolved(ref, transitions)
                }
                else -> graphRefs += ref
            }
        }
        val entitySearch = name == "find_entities"
        val buildingIds = if (entitySearch && graphRefs.any { it.field == "id" }) buildings.map { it.id } else emptyList()
        val spaceIds = if (graphRefs.any { kind(it.field) == "space" }) catalogSpaces else emptyList()
        if (graphRefs.isNotEmpty()) sta.readCombinedDataset { dataset ->
            val all = dataset.defaultModel
            val live = if (dataset.containsNamedModel("urn:jenavi:ontology")) dataset.getNamedModel("urn:jenavi:ontology") else all
            val thingType = StaObservationRdf.NS + "Thing"
            val streamType = StaObservationRdf.NS + "Datastream"
            val metricType = StaObservationRdf.NS + "ObservedProperty"
            val things by lazy { typed(live, thingType) }
            val thingNames by lazy {
                val nameProperty = live.getProperty(StaObservationRdf.NS + "name")
                things.associateWith { id ->
                    val statements = live.getResource(id).listProperties(nameProperty)
                    try {
                        statements.toList().mapNotNull { it.`object`.takeIf(RDFNode::isLiteral)?.asLiteral()?.string }
                    } finally {
                        statements.close()
                    }
                }
            }
            val streams by lazy { typed(live, streamType) }
            val metrics by lazy { metricNames(live, streams) }
            val spaces by lazy {
                val cityLink = "https://paper.9bon.org/ontologies/citylink/1.0#"
                spaceIds + typed(live, "https://dataset-dl.liris.cnrs.fr/rdf-owl-urban-data-ontologies/Ontologies/CityGML/2.0/building#Room") +
                    objects(live, cityLink + "locatedInCityObject") + objects(live, cityLink + "representsCityObject")
            }
            val geometryType = "http://www.opengis.net/ont/gml#MultiSurface"
            val geometry by lazy { typed(live, geometryType) }
            for (ref in graphRefs) {
                val value = ref.expanded
                fun isType(type: String) = live.contains(live.getResource(value), RDF.type, live.getResource(type))
                val candidates = when (kind(ref.field)) {
                    "space" -> spaces.takeUnless { value in it }
                    "thing", "things" -> if (isType(thingType)) null else things
                    "datastream" -> if (isType(streamType)) null else streams
                    "metric" -> if (isType(metricType)) null else metrics.keys.takeUnless { keys -> value in keys || metrics.values.any { names -> names.any {
                        normalizeSearchText(it) == normalizeSearchText(value)
                    } } }
                    "geometryId" -> if (isType(geometryType)) null else geometry
                    else -> if ((entitySearch && value in buildingIds) || all.containsResource(all.getResource(value))) null
                    else entityCandidates(live, value, kind(ref.field) in setOf("originId", "originIds", "targetIds"))
                }
                if (candidates != null) {
                    unresolved += when (kind(ref.field)) {
                        "space" -> unresolved(ref, candidates.map(spaceReferences::canonicalId), spaceReferences.names)
                        "thing", "things" -> unresolved(ref, candidates, thingNames)
                        else -> unresolved(ref, candidates)
                    }
                }
            }
        }
        if (unresolved.isNotEmpty()) throw UnresolvedReferencesException(unresolved)
        canonicalizeSpaceArguments(name, expanded) { spaceReferences }
    }

    private fun validateSpatialArguments(name: String, args: ObjectNode) {
        fun iri(field: String) {
            args.get(field)?.asText()?.let { value ->
                require(runCatching { URI(value).isAbsolute }.getOrDefault(false)) { "$field must be an absolute RDF IRI" }
            }
        }
        when (name) {
            "describe_entity" -> {
                iri("id")
                require(!args.has("attributeName") || args.path("view").asText("summary") == "details") {
                    "Use the details view with attributeName to read its value"
                }
                args.get("attributeName")?.asText()?.let { value ->
                    require(value.isNotBlank() && value.length <= 256) { "attributeName must contain 1 to 256 characters" }
                }
            }
            "plan_route" -> {
                require(args.has("to") xor args.has("destination")) { "Provide either to or destination" }
                require(args.path("building").asText().length <= 256) { "building is required" }
            }
            "list_surfaces" -> SurfaceService.validateArguments(mapper.treeToValue(args, SurfaceRequest::class.java))
            "find_nearby" -> {
                iri("originId")
                require(listOf("originId", "originIds", "coordinates").count { args.has(it) } == 1) {
                    "Supply exactly one of originId, originIds or coordinates"
                }
                require(args.has("targetType") xor args.has("targetIds")) { "Supply exactly one of targetType or targetIds" }
                for (field in listOf("originIds", "targetIds")) args.get(field)?.let { ids ->
                    require(ids.size() in 1..50) { "$field must contain 1 to 50 entity IDs" }
                    ids.forEach { id -> require(runCatching { URI(id.asText()).isAbsolute }.getOrDefault(false)) {
                        "$field must contain absolute RDF IRIs"
                    } }
                }
                require(args.has("crs") == args.has("coordinates")) { "crs is required and applies only to coordinate origins" }
                args.get("coordinates")?.let { values ->
                    require(args.path("dimensions").asInt(2) <= values.size() &&
                        SpatialGeometry.point(values.map { it.asDouble() }, args.path("crs").asText()) != null) {
                        "Unsupported CRS or invalid coordinates for the requested dimensions"
                    }
                }
            }
        }
    }

    private fun entityCandidates(model: Model, value: String, withGeometry: Boolean): List<String> {
        val predicates = if (withGeometry) listOf("http://www.opengis.net/ont/geosparql#hasGeometry",
            StaObservationRdf.NS + "hasLocation", "https://paper.9bon.org/ontologies/indoorgml/1.1#cellSpaceGeometry")
        else listOf(RDF.type.uri, "http://www.opengis.net/ont/geosparql#hasGeometry")
        val namespace = value.substringBeforeLast('#').substringBeforeLast('/')
        return predicates.flatMap { predicate ->
            val resources = model.listResourcesWithProperty(model.getProperty(predicate))
            try { resources.toList().filter { it.isURIResource }.map { it.uri } } finally { resources.close() }
        }.let { candidates ->
            candidates.filter { it.startsWith(namespace) }.ifEmpty { candidates }
        }
    }

    private fun validateObservation(name: String, expanded: ObjectNode) {
        val mode = observationModes.getValue(name)
        val body = expanded.deepCopy().put("mode", if (mode == "series" && expanded.has("threshold")) "assessment" else mode)
        if (mode == "aggregate") {
            val aggregation = body.putObject("aggregation")
            body.remove("bucketSeconds")?.let { aggregation.set<com.fasterxml.jackson.databind.JsonNode>("bucketSeconds", it) }
            body.remove("groups")?.let { aggregation.set<com.fasterxml.jackson.databind.JsonNode>("groups", it) }
        }
        observations.validateArguments(mapper.treeToValue(body, ObservationRequest::class.java))
    }

    private fun metricNames(model: Model, streams: List<String>): Map<String, Set<String>> {
        val ns = StaObservationRdf.NS
        val names = typed(model, ns + "ObservedProperty").associateWith { id ->
            model.getResource(id).getProperty(model.getProperty(ns + "name"))?.`object`
                ?.takeIf(RDFNode::isLiteral)?.asLiteral()?.string?.let { mutableSetOf(it) } ?: mutableSetOf()
        }.toMutableMap()
        for (id in streams) {
            val stream = model.getResource(id)
            val resultType = stream.getProperty(model.getProperty(ns + "resultType"))?.`object`
                ?.takeIf(RDFNode::isLiteral)?.asLiteral()?.string ?: continue
            val definition = runCatching { mapper.readTree(resultType) }.getOrNull() ?: continue
            val fields = definition.path("fields").takeIf { it.isArray }?.toList() ?: listOf(definition)
            val links = stream.listProperties(model.getProperty(ns + "observedProperty"))
            val properties = try { links.toList().map { it.`object` }.filter(RDFNode::isURIResource).map { it.asResource().uri } }
                finally { links.close() }
            for (field in fields) {
                val metric = field.path("definition").textValue()?.takeIf { it in properties }
                    ?: properties.singleOrNull()?.takeUnless { definition.path("fields").isArray } ?: continue
                val aliases = names.getOrPut(metric) { mutableSetOf() }
                aliases += field.path("name").asText(if (definition.path("fields").isArray) "" else "result")
            }
        }
        return names
    }

    private fun typed(model: Model, type: String): List<String> {
        val resources = model.listResourcesWithProperty(RDF.type, model.getResource(type))
        return try { resources.toList().filter { it.isURIResource }.map { it.uri } } finally { resources.close() }
    }

    private fun objects(model: Model, property: String): List<String> {
        val nodes = model.listObjectsOfProperty(model.getProperty(property))
        return try { nodes.toList().filter(RDFNode::isURIResource).map { it.asResource().uri } } finally { nodes.close() }
    }

    private fun unresolved(
        ref: Reference,
        candidates: Iterable<String>,
        names: Map<String, Iterable<String>>? = null,
    ): UnresolvedReference = UnresolvedReference(ref.field, ref.original, closestCanonicalValues(
        McpAliases.compact(ref.expanded), candidates.map(McpAliases::compact), names?.mapKeys { McpAliases.compact(it.key) }
    ))

    private fun kind(field: String) = field.substringAfterLast('.').substringBefore('[')

    private companion object {
        val observationModes = mapOf("get_latest_observations" to "latest", "rank_observations" to "ranking",
            "get_observation_series" to "series", "aggregate_observations" to "aggregate")
    }
}

internal fun markEmpty(name: String, result: ObjectNode): ObjectNode {
    val reason = when (name) {
        "find_entities" -> "No entities matched the search".takeIf { result.path("items").isEmpty }
        "describe_entity" -> "No attributes matched the request".takeIf {
            result.has("genericAttributes") && !result.has("outgoing") && !result.has("predicates") && result.at("/genericAttributes/items").isEmpty
        }
        "list_surfaces" -> "No surfaces matched the requested scope".takeIf { result.path("items").isEmpty }
        "find_nearby" -> "No usable target geometry matched the requested scope".takeIf { result.path("status").asText() == "no_results" }
        "plan_route" -> "No route matched the request".takeIf { result.path("candidates").isEmpty }
        "list_room_actuators" -> "No actuators are installed in this space".takeIf { result.path("actuators").isEmpty }
        "get_latest_observations" -> "No latest observations matched the scope".takeIf { result.path("items").none { it.hasNonNull("time") } }
        "rank_observations" -> if (result.path("groupBy").asText() == "space") {
            "No rankable observations have an observed or installed space".takeIf { result.path("groups").isEmpty }
        } else "No rankable observations in the requested interval".takeIf { result.path("items").isEmpty }
        "get_observation_series" -> "No observations in the returned interval".takeIf {
            !result.path("truncated").asBoolean() && result.path("items").none { it.hasNonNull("time") }
        }
        "aggregate_observations" -> "No common observation buckets in the requested interval".takeIf {
            result.at("/aggregation/status").asText() == "no_common_buckets"
        }
        else -> null
    }
    if (reason != null) result.put("status", "empty").put("reason", reason)
    return result
}
