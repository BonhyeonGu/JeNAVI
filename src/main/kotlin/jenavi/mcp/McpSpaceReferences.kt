package jenavi.mcp

import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.databind.node.TextNode
import jenavi.v1.SpaceReferences

/** Canonicalize room references once before tools apply their own scope and geometry filters. */
internal fun canonicalizeSpaceArguments(name: String, args: ObjectNode, spaces: () -> SpaceReferences) {
    val resolver by lazy(spaces)
    fun resolve(node: ObjectNode, field: String) {
        when (val value = node.get(field)) {
            is TextNode -> node.put(field, resolver.canonicalId(value.asText()))
            is ArrayNode -> value.forEachIndexed { index, id ->
                value.set(index, TextNode.valueOf(resolver.canonicalId(id.asText())))
            }
            else -> Unit
        }
    }
    val fields = when (name) {
        "find_entities" -> listOf("id", "space")
        "describe_entity" -> listOf("id")
        "get_latest_observations", "rank_observations", "get_observation_series", "aggregate_observations",
        "list_room_actuators" -> listOf("space")
        "plan_route" -> listOf("from", "to", "blockedSpaces")
        "find_nearby" -> listOf("originId", "originIds", "targetIds")
        "list_surfaces" -> listOf("entityId", "entityIds")
        else -> emptyList()
    }
    fields.forEach { resolve(args, it) }
    if (name == "aggregate_observations") args.path("groups").forEach { resolve(it as ObjectNode, "space") }
}
