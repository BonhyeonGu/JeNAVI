package jenavi.mcp

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.databind.node.TextNode
import jenavi.spatial.ProximityRequest
import jenavi.spatial.ProximityService
import jenavi.spatial.emptyReason
import jenavi.spatial.SurfaceRequest
import jenavi.spatial.SurfaceService
import jenavi.sta.StaObservationService
import jenavi.sta.taskingCapabilityId
import jenavi.v1.EntityService
import jenavi.v1.ObservationRequest
import jenavi.v1.ObservationService
import jenavi.v1.RouteController
import jenavi.v1.RouteRequest
import jenavi.v1.TaskRequest
import jenavi.v1.TaskService
import org.apache.jena.query.QuerySolutionMap
import org.apache.jena.rdf.model.ResourceFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.net.URI

@Component
class McpTools(
    private val mapper: ObjectMapper,
    entities: EntityService,
    private val observations: ObservationService,
    routes: RouteController,
    private val tasks: TaskService,
    sta: StaObservationService,
    inspector: McpEntityInspector,
    proximity: ProximityService,
    surfaces: SurfaceService,
    @Value("\${JENAVI_MCP_ENABLE_SPARQL:false}") enableSparql: Boolean = false
) {
    private companion object {
        const val REFERENCE_STATUS = " Unresolved references return status unresolved with up to three canonical suggestions, prioritizing matching room, device or building names; empty means valid inputs with no matching data. Room and device names are suggestion text, not identifiers."
    }

    private class Tool(
        val name: String, val description: String, val schema: JsonNode, readOnly: Boolean,
        val run: (JsonNode) -> Any
    ) {
        val definition = mapOf(
            "name" to name, "description" to description, "inputSchema" to schema,
            "annotations" to if (readOnly) mapOf("readOnlyHint" to true, "openWorldHint" to false)
                else mapOf("readOnlyHint" to false, "destructiveHint" to true, "idempotentHint" to false, "openWorldHint" to true)
        )
    }

    private val references = McpReferences(entities, sta, mapper, observations)
    private val summaries = McpEntitySummary(sta, entities, mapper)

    private val scope = mapOf(
        "building" to string("Canonical building dataset ID, name, CityGML model ID or IndoorGML ID (case-insensitive)"),
        "floor" to string("Floor ID from find_entities (floor.id)"),
        "space" to string("Room CityGML ID or any IndoorGML cell alias from find_entities; both resolve to the canonical CityGML room ID. Room names do not resolve as identifiers")
    )
    private val fieldFilters = scope + mapOf(
        "metric" to string("Metric name or ID from find_entities, for example CO₂"),
        "thing" to string("Device ID from find_entities"),
        "limit" to integer(1, 100, 50)
    )
    private val interval = mapOf(
        "from" to string("Interval start, ISO 8601 with offset"),
        "to" to string("Interval end, ISO 8601 with offset; defaults to now"),
        "lookbackSeconds" to integer(1, Long.MAX_VALUE).plus("description" to "Interval in seconds ending now on the server, instead of from and to")
    )
    private val freshnessLimit = integer(1, 86400, 300).plus("description" to
        "Age in seconds after which a field's latest value counts as stale")

    private val tools = listOf(
        tool("find_entities", "Find buildings, rooms, doors, windows, sensors, actuators and metrics by name or ID. " +
            "Room names are Korean (모니터룸1). Building, device and metric names are English (SMARTCITYLAB_LIGHT1, CO2, Temperature). " +
            "Translate search words into the matching language before searching. An empty text search suggests available names and metrics. " +
            "With a space ID, type=door and type=window match only openings linked to that room in IndoorGML. " +
            "With a building, doors and windows include every opening in its CityGML model, including openings without room links, " +
            "using the same candidates and names as find_nearby before geometry filtering and result limits. " +
            "Returns short RDF identifiers such as citygml:…, sta:… and indoorgml:…, plus links to related entities. " +
            "Room CityGML IDs and their IndoorGML cell aliases are interchangeable in room-reference fields. Responses use the canonical CityGML room ID. " +
            "Pass each identifier unchanged to Jenavi tools. Use a result's describe call for additional properties.",
            scope + mapOf(
                "q" to string("Text matched against normalized names, IDs and aliases in exact, prefix and substring order; doors and windows also match their GML local names"),
                "type" to choice("building", "space", "device", "sensor", "actuator", "metric", "door", "window"),
                "id" to string("Exact entity ID"),
                "limit" to integer(1, 100, 50),
                "offset" to integer(0, 100000, 0)
            )
        ) { args ->
            val page = entities.search(args["q"]?.textValue(), args["type"]?.textValue(), args["id"]?.textValue(),
                args["building"]?.textValue(), args["floor"]?.textValue(), args["space"]?.textValue(),
                args.path("limit").asInt(50), args.path("offset").asInt(0))
            mapper.valueToTree<ObjectNode>(page).apply {
                val type = args.path("type").asText()
                if (page.items.isEmpty() && page.total > 0) {
                    put("reason", "The offset is past the last item (total=${page.total}).")
                } else if (page.total == 0 && args.has("space") && (type == "door" || type == "window")) {
                    val room = McpAliases.compact(args.path("space").asText())
                    val coverage = page.openingCoverage?.let {
                        "${it.linked} of ${it.total} ${type}s in this room's building have an IndoorGML room link."
                    } ?: "The room's building could not be determined."
                    put("hint", "Only ${type}s linked to this room in IndoorGML match. $coverage " +
                        "Use find_nearby with originId=$room and targetType=$type to find nearby ${type}s.")
                }
                path("items").forEach { item ->
                    (item as ObjectNode).putObject("describe").put("tool", "describe_entity")
                        .putObject("arguments").put("id", item.path("id").asText())
                }
            }
        },
        tool("describe_entity", "Inspect an RDF entity by MCP identifier or RDF IRI. The default view=summary includes CityGML generic attributes for any entity that has them, with units when stored. It also returns compact names, " +
            "room device counts, doors, and authoritative device Location coordinates where stored. Installed space and observed space are reported separately. " +
            "Door and window summaries use the same display names as find_entities and find_nearby. " +
            "Use view=details for every relation, or view=properties for property names, datatypes and units only. " +
            "Details and properties have a limit per section; increase it when the needed section is truncated. " +
            "Supplying attributeName without a view selects details. Check units in the returned data.",
            mapOf("id" to string("Identifier from find_entities or a linked entity; IndoorGML room cell aliases inspect the canonical CityGML room"),
                "view" to (choice("summary", "details", "properties") + ("default" to "summary")),
                "limit" to integer(1, 100, 30).plus("description" to "Rows per section for details and properties; summary includes every generic attribute"),
                "includeIris" to boolean("Return full RDF IRIs"),
                "attributeName" to string("Exact CityGML generic attribute name. Filters details, is ignored in properties and is incompatible with summary.")), listOf("id")
        ) { args ->
            when (args.path("view").asText("summary")) {
                "summary" -> summaries.summarize(args.path("id").textValue(), args.path("includeIris").asBoolean(false))
                "properties" -> inspector.properties(args.path("id").textValue(), args.path("limit").asInt(30))
                else -> inspector.describe(args.path("id").textValue(), args.path("limit").asInt(30), args["attributeName"]?.textValue())
            }
        },
        tool("query_sparql", "Run read-only SPARQL SELECT or ASK against the combined Jenavi RDF dataset. " +
            "Use bindings to bind MCP identifiers to query variables such as ?room. Use predicates from describe_entity. " +
            "The default graph joins live ontology and archived data. " +
            "Named graphs urn:jenavi:ontology and urn:jenavi:archive can be queried explicitly. " +
            "Use ORDER BY with LIMIT and OFFSET to page results, and check truncation before using returned values.",
            mapOf("query" to string("SPARQL SELECT or ASK on the local RDF dataset"),
                "bindings" to mapOf("type" to "array", "maxItems" to 32, "items" to objectSchema(mapOf(
                    "variable" to string("SPARQL variable name, with or without a leading ?"),
                    "id" to string("MCP identifier or full RDF IRI")), listOf("variable", "id"))),
                "includeIris" to boolean("Return full RDF IRIs"),
                "maxRows" to integer(1, 200, 50), "maxValueChars" to integer(256, 32000, 4096)), listOf("query")
        ) { args ->
            val bindings = args.get("bindings")?.let(::sparqlBindings)
            sta.readCombinedDataset { dataset -> querySparql(dataset, args.path("query").textValue(),
                args.path("maxRows").asInt(50), args.path("maxValueChars").asInt(4096), bindings) }
        },
        observationTool("get_latest_observations", "latest",
            "Read the latest received value of each matching sensor field. Filter by metric, thing or scope. " +
            "Each item gives value, unit, time, ageSeconds and freshness (fresh, stale or missing). Keep freshness and units in the answer.",
            fieldFilters + mapOf("maxAgeSeconds" to freshnessLimit)),
        observationTool("rank_observations", "ranking",
            "Rank sensor fields of one metric by their latest value within the last lookbackSeconds. " +
            "For questions such as which room is hottest, use groupBy=space. The groups report the room mean with min/max; limit caps groups. " +
            "Grouping uses observed space first. basis.installed counts fields grouped by installed space when observed space is missing. " +
            "sensorCount counts distinct devices and sensors lists distinct device names. unplaced lists names with neither space. " +
            "Different normalized units cause an error within a space when grouped, or across all ranked fields when ungrouped. " +
            "Only fresh numeric values with known units are ranked; excludedFromRanking counts the others. Keep freshness and units in the answer.",
            fieldFilters + mapOf(
                "groupBy" to choice("space").plus("description" to "Return space groups ranked by mean; without this, rank individual sensor fields"),
                "lookbackSeconds" to integer(1, 86400).plus("description" to "Window in seconds ending now on the server"),
                "order" to (choice("asc", "desc") + ("default" to "desc"))),
            listOf("metric", "lookbackSeconds")),
        observationTool("get_observation_series", "series",
            "Read archived samples of matching sensor fields over an interval: from and to, or lookbackSeconds. Without either, the last 30 minutes. " +
            "Each item's value and time give its latest sample in the interval. A long interval is paged; continue with reuseHint.nextArguments. " +
            "With threshold, assessment.exceedingSamples counts the samples meeting it; samples are omitted, the response is not paged, " +
            "and assessment.status stays unknown unless the latest sample is within maxAgeSeconds of now. Keep units, historyCoverage and truncation in the answer.",
            fieldFilters + interval + mapOf(
                "maxAgeSeconds" to freshnessLimit,
                "pageFrom" to string("nextFrom of the previous page, sent with that response's from and to"),
                "expectedIntervalSeconds" to integer(1, 3600).plus("description" to "Expected reporting interval, used to count gaps"),
                "threshold" to objectSchema(mapOf(
                    "operator" to choice("gt", "gte", "lt", "lte"),
                    "value" to mapOf("type" to "number"),
                    "unit" to string("Threshold unit compatible with the reported metric"),
                    "source" to string("Name or reference of the supplied threshold policy")
                ), listOf("operator", "value", "unit", "source")))),
        observationTool("aggregate_observations", "aggregate",
            "Average one metric over groups of sensors in common UTC time buckets. Interval: from (inclusive) and to (exclusive), or lookbackSeconds. Without either, the last 30 minutes. " +
            "A bucket counts only when every selected field reported in it. Each group averages its fields per bucket, then averages those bucket means. " +
            "Each group selects sensors by space or by explicit things; without groups, all matching sensors form one group. Keep the coverage status in the answer.",
            scope + interval + mapOf(
                "metric" to fieldFilters.getValue("metric"),
                "bucketSeconds" to integer(1, 86400, 60),
                "groups" to mapOf("type" to "array", "maxItems" to 100, "items" to objectSchema(mapOf(
                    "space" to scope.getValue("space"),
                    "things" to ids("Explicit Thing IDs selecting sensor fields") + ("maxItems" to 100)), emptyList()))),
            listOf("metric")),
        tool("find_nearby", "Find nearby windows, doors, rooms, sensors or buildings by straight-line distance in metres. " +
            "Distance measures the nearest parts of the two geometries. " +
            "Ties are ordered by the distance between representative centres (centerDistance in metres), then by ID. " +
            "Supply exactly one of originId, originIds or coordinates with their CRS. " +
            "Compare many origins, for example every light against windows, in one call with originIds. Each origin returns its nearest target. " +
            "Supply exactly one of targetType or targetIds; use targetIds for a specific target such as one door. " +
            "The skipped list includes origins and explicit targets found to lack usable geometry, plus explicit targets outside the building scope. Use building to narrow the search. " +
            "Results include distance, coordinate reference system, geometry provenance, and excluded or truncated results. Use plan_route for IndoorGML passage routes.",
            mapOf(
                "originId" to string("Entity ID whose geometry is used for minimum distance. Room CityGML IDs and IndoorGML cell aliases resolve to the same room."),
                "originIds" to ids("One nearest target per origin, sorted by geometry distance, centre distance, origin ID, then target ID. Room cell aliases resolve to canonical CityGML IDs.") + mapOf("minItems" to 1, "maxItems" to 50),
                "targetIds" to ids("Explicit target entity IDs, such as one door; room cell aliases resolve to canonical CityGML IDs") + mapOf("minItems" to 1, "maxItems" to 50),
                "coordinates" to mapOf("type" to "array", "minItems" to 2, "maxItems" to 3,
                    "items" to mapOf("type" to "number"), "description" to "Origin coordinates in the given CRS; order is x, y, optional z"),
                "crs" to choice("EPSG:5186", "OGC:CRS84").plus("description" to
                    "EPSG:5186 uses easting, northing in metres in Jenavi; OGC:CRS84 uses longitude, latitude in degrees. Z, when supplied, must use metres and the same vertical datum as the dataset."),
                "targetType" to choice("window", "door", "room", "sensor", "building").plus("description" to
                    "Type of object to return. Door and window candidates share find_entities building scope; results require usable geometry and are limited."),
                "building" to scope.getValue("building"),
                "dimensions" to mapOf("type" to "integer", "minimum" to 2, "maximum" to 3,
                    "description" to "2 for exact horizontal geometry distance. 3 requires a point origin and stored heights. Defaults to the coordinate count or 2 for entity origins."),
                "limit" to (integer(1, 50) + ("description" to "Maximum total rows; defaults to the number of originIds, or 5 for one origin"))
            )
        ) { args ->
            val response = proximity.nearby(decode(args, ProximityRequest::class.java))
            mapper.valueToTree<ObjectNode>(response).apply {
                remove("origins")
                if (response.status == "no_results") put("status", "empty").put("reason", response.emptyReason())
            }
        },
        tool("list_surfaces", "Page through MultiSurface geometry in mode=list (default). Pass exactly one of entityId (direct geometry of any RDF entity, such as a room, wall or window) " +
            "or building (building and its exterior boundary surfaces). Use IDs from find_entities or describe_entity. " +
            "Without geometryId, returns surface IDs. Pass one returned ID as geometryId to page its complete polygon rings, including holes. " +
            "When asked for the next page, pass nextCursor as cursor with the same entityId or building and geometryId. A null nextCursor marks the end. " +
            "Use mode=measure to compare measurements for multiple entities in one call. " +
            "Pass entityIds for a batch: CityModel IDs use building exterior surfaces; other IDs use direct geometry. " +
            "Area is the total surface area in square metres, summed over all polygons of the selected geometry with holes subtracted and Z used where present. It does not measure floor area. Volume is in cubic metres and null unless the geometry forms a consistently oriented closed shell. " +
            "Stored Dimensions.Area and Dimensions.Volume attributes are labelled stored values; missing stored units remain unknown. " +
            "Measure mode returns all selected entities and does not paginate.",
            mapOf("building" to string("Canonical building dataset ID, name, CityGML model ID or IndoorGML ID (case-insensitive)"),
                "entityId" to string("RDF entity ID, such as a room, wall or window ID. Use instead of building."),
                "entityIds" to (ids("Measure 1-50 entity IDs; use instead of entityId or building") + mapOf("minItems" to 1, "maxItems" to 50)),
                "mode" to (choice("list", "measure") + ("default" to "list")),
                "sortBy" to (choice("area", "volume") + ("default" to "area")),
                "order" to (choice("asc", "desc") + ("default" to "desc")),
                "geometryId" to string("Optional MultiSurface ID from this tool"),
                "cursor" to string("Opaque nextCursor from the preceding page with the same selection"),
                "limit" to integer(1, 20, 5))
        ) { args -> surfaces.list(decode(args, SurfaceRequest::class.java)) },
        tool("plan_route", "Find IndoorGML route candidates with fewest transitions. " +
            "Provide either to or destination. Candidates do not verify live passage or evacuation safety.",
            mapOf(
                "building" to scope.getValue("building"),
                "from" to scope.getValue("space"),
                "to" to scope.getValue("space"),
                "destination" to choice("outside"),
                "blockedSpaces" to ids("Known blocked room CityGML IDs or IndoorGML cell aliases"),
                "blockedTransitions" to ids("Known blocked IndoorGML transition IDs"),
                "limit" to integer(1, 3, 3)
            ), listOf("building", "from")
        ) { args -> routes.plan(decode(args, RouteRequest::class.java)) },
        tool("list_room_actuators", "Find actuators installed in a room and their latest FROST command, including the latest " +
            "completed command when available. Use get_task_status with a returned task ID to read its run log.",
            mapOf("space" to scope.getValue("space")), listOf("space")
        ) { args ->
            val space = args.path("space").textValue()
            require(space.isNotBlank() && space.length <= 2048) { "space must contain 1 to 2048 characters" }
            val room = sta.roomReadings(space)
            mapOf("space" to space, "collectionStatus" to room.status,
                "actuators" to room.devices.filter { it.capabilities.isNotEmpty() }.map {
                    mapOf("id" to it.uri, "name" to it.name, "capabilities" to it.capabilities,
                        "lastTask" to it.lastTask, "lastCompletedTask" to it.lastCompletedTask)
                })
        },
        tool("get_task_status", "Read a known FROST Task by ID, including command parameters, processing status and run log. " +
            "The processing status does not verify the physical state of the device.",
            mapOf("id" to integer(0, Long.MAX_VALUE)), listOf("id")
        ) { args -> tasks.task(args.path("id").longValue()) },
        Tool("submit_task", "Send one command to a physical device only when the user explicitly requests that action. " +
            "Use find_entities with type=actuator and the intended device and space to identify it. Pass its capabilities[].id unchanged " +
            "and use that capability's parameter definition. Ask which device to use if the request is ambiguous. " +
            "Returns a Task ID and command status. Use get_task_status after collection to check processing. " +
            "If the outcome is unknown, check Task history before submitting again." + REFERENCE_STATUS,
            mapper.valueToTree(objectSchema(mapOf(
                "capability" to string("Tasking capability ID from find_entities capabilities[].id"),
                "parameters" to mapOf("type" to "object", "additionalProperties" to true,
                    "description" to "Command parameters declared by the selected capability")
            ), listOf("capability", "parameters"))), readOnly = false
        ) { args ->
            // McpController lists and routes submit_task only for command-token holders, or everyone when commands are open.
            val id = McpAliases.expand(args.path("capability").asText())
            val capabilityId = requireNotNull(taskingCapabilityId(id)) { "Use a TaskingCapability ID from find_entities" }
            tasks.submit(TaskRequest(capabilityId, args.path("parameters")))
        }
    ).filter { enableSparql || it.name != "query_sparql" }.associateBy { it.name }

    fun definitions(commander: Boolean) = tools.values.filter { commander || it.name != "submit_task" }.map { it.definition }

    fun contains(name: String, commander: Boolean) = name in tools && (commander || name != "submit_task")

    fun isCommandToken(supplied: String) = tasks.isCommandToken(supplied)

    fun commandsOpen() = tasks.commandsOpen

    fun call(name: String, arguments: JsonNode): Any {
        val tool = tools.getValue(name)
        validate(arguments, tool.schema, "arguments")
        val expanded = expandArguments(name, arguments as ObjectNode)
        references.validate(name, arguments, expanded)
        val result = markEmpty(name, mapper.valueToTree<ObjectNode>(tool.run(expanded)))
        if (arguments.path("includeIris").asBoolean(false)) return result
        return McpAliases.compactResponse(mapper.valueToTree<JsonNode>(result))
    }

    private fun expandArguments(name: String, arguments: ObjectNode): ObjectNode {
        val fields = when (name) {
            "find_entities" -> listOf("id", "q", "building", "floor", "space")
            "describe_entity" -> listOf("id")
            "get_latest_observations", "rank_observations", "get_observation_series", "aggregate_observations" ->
                listOf("thing", "metric", "building", "floor", "space")
            "plan_route" -> listOf("building", "from", "to", "blockedSpaces", "blockedTransitions")
            "find_nearby" -> listOf("originId", "originIds", "targetIds", "building")
            "list_surfaces" -> listOf("geometryId", "building", "entityId", "entityIds")
            "list_room_actuators" -> listOf("space")
            else -> return arguments
        }
        return arguments.deepCopy().apply {
            if (name == "aggregate_observations" && has("groups")) set<JsonNode>("groups", expandedGroups(arguments))
            fields.forEach { field ->
                when (val node = get(field)) {
                    is TextNode -> put(field, McpAliases.expand(node.asText()))
                    is ArrayNode -> node.forEachIndexed { index, id -> node.set(index, TextNode.valueOf(McpAliases.expand(id.asText()))) }
                    else -> Unit
                }
            }
        }
    }

    private fun expandedGroups(arguments: ObjectNode): JsonNode = arguments.path("groups").deepCopy<JsonNode>().apply {
        forEach { group ->
            (group as ObjectNode).get("space")?.let { group.put("space", McpAliases.expand(it.asText())) }
            (group.get("things") as? ArrayNode)?.let { things ->
                things.forEachIndexed { index, thing -> things.set(index, TextNode.valueOf(McpAliases.expand(thing.asText()))) }
            }
        }
    }

    private fun sparqlBindings(entries: JsonNode): QuerySolutionMap = QuerySolutionMap().apply {
        entries.forEach { entry ->
            val variable = entry.path("variable").asText().removePrefix("?")
            require(Regex("[A-Za-z_][A-Za-z0-9_]*").matches(variable)) { "Invalid SPARQL binding variable" }
            require(!contains(variable)) { "Duplicate SPARQL binding variable: $variable" }
            val id = McpAliases.expand(entry.path("id").asText())
            require(runCatching { URI(id).isAbsolute }.getOrDefault(false)) { "SPARQL binding id must be an absolute RDF identifier" }
            add(variable, ResourceFactory.createResource(id))
        }
    }

    private fun tool(name: String, description: String, properties: Map<String, Any>,
                     required: List<String> = emptyList(), run: (JsonNode) -> Any) =
        Tool(name, description + if (name == "query_sparql") "" else REFERENCE_STATUS, mapper.valueToTree(objectSchema(properties, required)), readOnly = true, run)

    /** One MCP tool per observation mode; all share ObservationService and the REST contract. */
    private fun observationTool(name: String, mode: String, description: String, properties: Map<String, Any>,
                                required: List<String> = emptyList()) = tool(name, description, properties, required) { args ->
        val body = args.deepCopy<ObjectNode>().put("mode", if (mode == "series" && args.has("threshold")) "assessment" else mode)
        if (mode == "aggregate") {
            val aggregation = body.putObject("aggregation")
            body.remove("bucketSeconds")?.let { aggregation.set<JsonNode>("bucketSeconds", it) }
            body.remove("groups")?.let { aggregation.set<JsonNode>("groups", it) }
        }
        val response = observations.query(decode(body, ObservationRequest::class.java))
        val replay = args.deepCopy<ObjectNode>()
        if (args.has("from")) replay.put("from", response.from)
        if (args.has("to")) replay.put("to", response.to)
        val hint = mapper.createObjectNode().put("tool", name)
        hint.set<ObjectNode>("arguments", replay)
        response.nextFrom?.let { next ->
            val nextArguments = replay.deepCopy().put("from", response.from).put("to", response.to).put("pageFrom", next)
            nextArguments.remove("lookbackSeconds")
            hint.set<ObjectNode>("nextArguments", nextArguments)
        }
        if (response.from != null) {
            hint.put("time", "For a repeated fixed interval keep the same bounds. Reusing lookbackSeconds recomputes the interval on the server. " +
                "Use nextArguments to continue the original interval.")
        }
        mapper.valueToTree<ObjectNode>(response).set<ObjectNode>("reuseHint", hint)
    }

    private fun objectSchema(properties: Map<String, Any>, required: List<String>) = mapOf(
        "type" to "object", "properties" to properties, "required" to required, "additionalProperties" to false
    )

    private fun string(description: String) = mapOf("type" to "string", "description" to description)
    private fun boolean(description: String) = mapOf("type" to "boolean", "description" to description)
    private fun choice(vararg values: String) = mapOf("type" to "string", "enum" to values.toList())
    private fun integer(min: Long, max: Long, default: Long? = null) =
        mapOf("type" to "integer", "minimum" to min, "maximum" to max) +
            (default?.let { mapOf("default" to it) } ?: emptyMap())

    private fun ids(description: String) = mapOf(
        "type" to "array", "items" to mapOf("type" to "string"), "maxItems" to 200, "description" to description
    )

    private fun <T> decode(arguments: JsonNode, type: Class<T>): T = try {
        mapper.treeToValue(arguments, type)
    } catch (_: JsonProcessingException) {
        throw IllegalArgumentException("Invalid tool arguments")
    }

    private fun validate(value: JsonNode, schema: JsonNode, path: String) {
        val type = schema.path("type").asText()
        require(when (type) {
            "object" -> value.isObject
            "array" -> value.isArray
            "string" -> value.isTextual
            "boolean" -> value.isBoolean
            "integer" -> value.isIntegralNumber && value.canConvertToLong()
            "number" -> value.isNumber && value.doubleValue().isFinite()
            else -> error("Unsupported tool schema type")
        }) { "$path must be $type" }
        when (type) {
            "object" -> {
                val properties = schema.path("properties")
                for (required in schema.path("required")) {
                    require(value.has(required.asText())) { "$path.${required.asText()} is required" }
                }
                value.fields().forEachRemaining { (key, field) ->
                    val fieldSchema = properties.get(key)
                    if (fieldSchema != null) validate(field, fieldSchema, "$path.$key")
                    else require(schema.path("additionalProperties").asBoolean()) { "Unknown field: $path.$key" }
                }
            }
            "array" -> {
                require(value.size() <= schema.path("maxItems").asInt(Int.MAX_VALUE)) { "$path has too many entries" }
                value.forEachIndexed { index, element -> validate(element, schema.path("items"), "$path[$index]") }
            }
            "integer" -> require(value.longValue() in schema.path("minimum").asLong(Long.MIN_VALUE)..schema.path("maximum").asLong(Long.MAX_VALUE)) {
                "$path is outside its allowed range"
            }
            "string" -> schema.get("enum")?.let { choices ->
                require(value in choices) { "$path must be one of ${choices.joinToString { it.asText() }}" }
            }
        }
    }
}
