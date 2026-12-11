package jenavi.v1

import jenavi.city.BuildingDetail
import jenavi.city.CityService
import jenavi.city.CitySpace
import jenavi.city.CityTransition
import jenavi.mcp.McpAliases
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException

data class RouteRequest(
    val building: String,
    val from: String,
    val to: String? = null,
    val destination: String? = null,
    val blockedSpaces: List<String> = emptyList(),
    val blockedTransitions: List<String> = emptyList(),
    val limit: Int = 3
)

data class RoutePlace(val id: String, val name: String, val indoorId: String, val stateId: String?, val cityId: String?)
data class RouteStep(val transitionId: String, val kind: String?, val from: RoutePlace, val to: RoutePlace)
data class RouteCandidate(
    val from: RoutePlace,
    val to: RoutePlace,
    val transitionCount: Int,
    val steps: List<RouteStep>,
    val confirmed: Boolean = false,
    val missingEvidence: List<String>,
    val provenance: List<String>
)
data class RouteResponse(
    val status: String,
    val building: String,
    val optimization: String = "fewest_transitions",
    val candidates: List<RouteCandidate>,
    val missingEvidence: List<String>,
    val blockedSpaces: List<String>,
    val blockedTransitions: List<String>
)

@RestController
class RouteController(private val cities: CityService) {
    @PostMapping("/api/v1/routes/plan", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun plan(@RequestBody body: RouteRequest): RouteResponse {
        val request = body.copy(building = McpAliases.expand(body.building), from = McpAliases.expand(body.from),
            to = body.to?.let(McpAliases::expand), blockedSpaces = body.blockedSpaces.map(McpAliases::expand),
            blockedTransitions = body.blockedTransitions.map(McpAliases::expand))
        validate(request)
        val building = cities.resolveBuilding(request.building, body.building)
        val localSpaces = routeSpaceIds(building)
        val localTransitions = building.transitions.mapTo(mutableSetOf()) { it.uri }
        val spaceInputs = buildList {
            add(Triple("from", body.from, request.from))
            request.to?.let { add(Triple("to", body.to!!, it)) }
            request.blockedSpaces.forEachIndexed { index, id -> add(Triple("blockedSpaces[$index]", body.blockedSpaces[index], id)) }
        }
        val missingSpaces = spaceInputs.filter { it.third !in localSpaces }
        val missingTransitions = request.blockedTransitions.withIndex().filter { it.value !in localTransitions }
        if (missingSpaces.isNotEmpty() || missingTransitions.isNotEmpty()) {
            val otherBuildings = cities.details().filter { it.id != building.id }
            val otherSpaces = otherBuildings.flatMap(::routeSpaceIds).toSet()
            val otherTransitions = otherBuildings.flatMap { it.transitions }.mapTo(mutableSetOf()) { it.uri }
            val unresolved = missingSpaces.filter { it.third !in otherSpaces }.map { (field, value, _) ->
                UnresolvedReference(field, value, closestCanonicalValues(McpAliases.expand(value), localSpaces + otherSpaces))
            } + missingTransitions.filter { it.value !in otherTransitions }.map { (index, id) ->
                UnresolvedReference("blockedTransitions[$index]", body.blockedTransitions[index],
                    closestCanonicalValues(id, localTransitions + otherTransitions))
            }
            if (unresolved.isNotEmpty()) throw UnresolvedReferencesException(unresolved)
            throw EmptyMatchException(RouteResponse("no_route", building.id, candidates = emptyList(),
                missingEvidence = listOf("requested_references_outside_building"),
                blockedSpaces = request.blockedSpaces, blockedTransitions = request.blockedTransitions),
                "The requested route references are outside the selected building", HttpStatus.BAD_REQUEST)
        }
        return planRoutes(building, request)
    }

    private fun validate(request: RouteRequest) {
        requireRequest(request.building.isNotBlank() && request.building.length <= 256, "building is required")
        requireRequest(request.from.isNotBlank() && request.from.length <= 2048, "from is required")
        requireRequest((request.to == null) != (request.destination == null), "Provide either to or destination")
        requireRequest(request.to == null || (request.to.isNotBlank() && request.to.length <= 2048), "to must be an existing space ID")
        requireRequest(request.destination == null || request.destination == "outside", "Unknown destination")
        requireRequest(request.limit in 1..3, "limit must be between 1 and 3")
        requireRequest(request.blockedSpaces.size <= 200 && request.blockedTransitions.size <= 200, "At most 200 blocked spaces or transitions are allowed")
        requireRequest((request.blockedSpaces + request.blockedTransitions).all { it.isNotBlank() && it.length <= 2048 }, "Blocked IDs must be nonempty and at most 2048 characters")
    }
}

internal fun routeSpaceIds(building: BuildingDetail): Set<String> = buildSet {
    building.spaces.forEach { addAll(listOfNotNull(it.uri, it.cityUri, it.stateUri)) }
    building.transitions.forEach { add(it.source); add(it.target) }
}

private fun requireRequest(valid: Boolean, message: String) {
    if (!valid) throw ResponseStatusException(HttpStatus.BAD_REQUEST, message)
}

/** The current graph has no verified traversal widths or live doorway state. */
internal fun planRoutes(building: BuildingDetail, request: RouteRequest): RouteResponse {
    val spaces = building.spaces.associateBy { it.uri }
    val externalNames = mutableMapOf<String, String>()
    building.transitions.forEach { edge ->
        if (edge.source !in spaces) externalNames[edge.source] = edge.sourceStateName ?: edge.source
        if (edge.target !in spaces) externalNames[edge.target] = edge.targetStateName ?: edge.target
    }
    val outside = externalNames.filterValues { it.equals("outside", ignoreCase = true) }.keys
    val allNodes = spaces.keys + externalNames.keys
    fun resolve(id: String): Set<String> {
        val matches = building.spaces.filter { id == it.uri || id == it.cityUri || id == it.stateUri }.map { it.uri }.toSet()
        return matches + allNodes.filter { it == id }
    }
    fun knownSpace(id: String): Set<String> = resolve(id).also {
        requireRequest(it.isNotEmpty(), "Unknown space ID: $id")
    }
    val origins = knownSpace(request.from)
    val blocked = request.blockedSpaces.flatMap(::knownSpace).toSet()
    val transitions = building.transitions.associateBy { it.uri }
    request.blockedTransitions.forEach { requireRequest(it in transitions, "Unknown transition ID: $it") }
    val targets = if (request.destination == "outside") outside else knownSpace(request.to!!)
    val missing = buildList {
        add("live_passage_status")
        if (request.destination == "outside" || targets.any { it in outside }) add("verified_emergency_exit")
    }
    val allowed = building.transitions.filter { edge ->
        edge.source !in blocked && edge.target !in blocked &&
            edge.uri !in request.blockedTransitions &&
            !edge.kind.orEmpty().contains("window", true)
    }.sortedBy { it.uri }
    val neighbors = mutableMapOf<String, MutableList<CityTransition>>()
    allowed.forEach { edge ->
        neighbors.getOrPut(edge.source) { mutableListOf() }.add(edge)
        neighbors.getOrPut(edge.target) { mutableListOf() }.add(edge)
    }
    val previous = mutableMapOf<String, Pair<String, CityTransition>>()
    val distance = mutableMapOf<String, Int>()
    val queue = ArrayDeque<String>()
    origins.filter { it !in blocked }.sorted().forEach { distance[it] = 0; queue.addLast(it) }
    while (queue.isNotEmpty()) {
        val current = queue.removeFirst()
        // Outside has no modeled outdoor path connecting its incoming doors.
        if (current in outside && current !in origins) continue
        neighbors[current].orEmpty().forEach { edge ->
            val next = if (edge.source == current) edge.target else edge.source
            if (next !in distance) {
                distance[next] = distance.getValue(current) + 1
                previous[next] = current to edge
                queue.addLast(next)
            }
        }
    }
    fun place(id: String): RoutePlace {
        val space: CitySpace? = spaces[id]
        return RoutePlace(
            space?.cityUri ?: id,
            space?.cityRoomName ?: space?.name ?: if (id in outside) "외부" else externalNames.getValue(id),
            id, space?.stateUri ?: id.takeIf { space == null }, space?.cityUri
        )
    }
    val endpoints = if (request.destination == "outside") {
        allowed.mapNotNull { edge ->
            val indoor = when {
                edge.source in outside && edge.target !in outside -> edge.target
                edge.target in outside && edge.source !in outside -> edge.source
                else -> null
            }
            indoor?.takeIf { it in distance }?.let { it to edge }
        } + origins.filter { it in outside && it !in blocked }.map { it to null }
    } else {
        targets.filter { it in distance && it !in blocked }.map { it to null }
    }
    val candidates = endpoints
        .sortedWith(compareBy<Pair<String, CityTransition?>> {
            distance.getValue(it.first) + if (it.second == null) 0 else 1
        }.thenBy { it.second?.uri ?: it.first })
        .map { (end, finalEdge) ->
            val reverse = mutableListOf<RouteStep>()
            var cursor = end
            while (cursor in previous) {
                val (parent, edge) = previous.getValue(cursor)
                reverse += RouteStep(edge.uri, edge.kind, place(parent), place(cursor))
                cursor = parent
            }
            val steps = reverse.asReversed().toMutableList()
            val target = if (finalEdge == null) end else {
                val outsideId = if (finalEdge.source == end) finalEdge.target else finalEdge.source
                steps += RouteStep(finalEdge.uri, finalEdge.kind, place(end), place(outsideId))
                outsideId
            }
            RouteCandidate(
                place(cursor), place(target), steps.size, steps,
                missingEvidence = missing,
                provenance = (listOf(building.indoorUri) + steps.map { it.transitionId } +
                    (listOf(place(cursor)) + steps.map { it.to }).flatMap { listOfNotNull(it.indoorId, it.stateId, it.cityId) }).distinct()
            )
        }.distinctBy {
            if (request.destination == "outside") it.steps.lastOrNull()?.transitionId ?: it.to.id else it.to.id
        }.take(request.limit)
    val status = when {
        targets.isEmpty() -> "insufficient_data"
        candidates.isEmpty() -> "no_route"
        else -> "candidate"
    }
    return RouteResponse(
        status, building.id, candidates = candidates,
        missingEvidence = if (targets.isEmpty()) missing + "destination_not_identified" else missing,
        blockedSpaces = request.blockedSpaces, blockedTransitions = request.blockedTransitions
    )
}
