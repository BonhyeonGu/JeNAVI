package jenavi.mcp

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.databind.node.TextNode

internal fun filterLegacyCoordinates(value: JsonNode, mapper: ObjectMapper): JsonNode {
    when (value) {
        is ObjectNode -> value.fields().forEach { (key, child) -> value.set<JsonNode>(key, filterLegacyCoordinates(child, mapper)) }
        is ArrayNode -> value.forEachIndexed { index, child -> value.set(index, filterLegacyCoordinates(child, mapper)) }
        is TextNode -> {
            if (!value.textValue().trimStart().startsWith('{')) return value
            val objectValue = runCatching {
                mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(value.textValue())
            }.getOrNull() as? ObjectNode ?: return value
            // Legacy epsg5186 coordinates are not device positions; the Location is authoritative.
            if (objectValue.has("epsg5186")) {
                objectValue.remove("epsg5186")
                return TextNode.valueOf(mapper.writeValueAsString(objectValue))
            }
        }
    }
    return value
}
