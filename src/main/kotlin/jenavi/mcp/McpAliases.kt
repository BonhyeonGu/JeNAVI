package jenavi.mcp

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.databind.node.TextNode
import jenavi.sta.FROST_CANONICAL_BASE

/** MCP identifiers retain the complete namespace suffix, independent of room or dataset names. */
internal object McpAliases {
    private const val CITY = "https://dataset-dl.liris.cnrs.fr/rdf-owl-urban-data-ontologies/Ontologies/CityGML/2.0/"
    // Vocabulary namespaces are shortened too: agents tried to fetch any https:// IRI they saw.
    private val namespaces = linkedMapOf(
        "citygml:" to "https://github.com/BonhyeonGu/resources/",
        "indoorgml:" to "https://paper.9bon.org/data/indoorgml/",
        "sta:" to "$FROST_CANONICAL_BASE/",
        "igml:" to "https://paper.9bon.org/ontologies/indoorgml/1.1#",
        "citylink:" to "https://paper.9bon.org/ontologies/citylink/1.0#",
        "sensorthings:" to "https://paper.9bon.org/ontologies/sensorthings/2.0#",
        "bridge:" to "https://paper.9bon.org/ontologies/indoor-citygml/1.0#",
        "core:" to "${CITY}core#",
        "bldg:" to "${CITY}building#",
        "gen:" to "${CITY}generics#",
        "grp:" to "${CITY}cityobjectgroup#",
        "app:" to "${CITY}appearance#",
        "tran:" to "${CITY}transportation#"
    )
    private val entityPrefixes = setOf("citygml:", "indoorgml:", "sta:")

    /**
     * PREFIX declarations for vocabulary names only. Entity IDs go through bindings: their `#` would
     * start a SPARQL comment, and the ontology files use `sta:` for the vocabulary, not FROST entities.
     */
    val sparqlPrologue = namespaces.filterKeys { it !in entityPrefixes }.entries
        .joinToString("\n", postfix = "\n") { (prefix, iri) -> "PREFIX $prefix <$iri>" }
    private val identifiers = setOf(
        "id", "uri", "cityId", "indoorId", "stateId", "transitionId", "originId", "geometryId", "entityId",
        "thing", "things", "datastream", "metric", "observation", "space", "building", "floor",
        "aliases", "sources", "source", "sourceId", "sourceIds", "geometrySourceIds", "provenance", "indoorIds", "blockedSpaces", "blockedTransitions", "capabilities"
    )
    private val rdfSections = setOf("bindings", "outgoing", "incoming", "genericAttributes")
    private val payloads = setOf("result", "parameters", "runLog", "taskingParameters", "properties", "payload")

    fun compact(iri: String): String {
        val namespace = namespaces.entries.firstOrNull { iri.startsWith(it.value) } ?: return iri
        return namespace.key + iri.removePrefix(namespace.value)
    }

    fun expand(id: String): String {
        val namespace = namespaces.entries.firstOrNull { id.startsWith(it.key) } ?: return id
        return namespace.value + id.removePrefix(namespace.key)
    }

    fun compactResponse(value: JsonNode): JsonNode {
        compactNode(value, false)
        return value
    }

    private fun compactNode(node: JsonNode, rdfTerms: Boolean) {
        when (node) {
            is ArrayNode -> node.forEach { compactNode(it, rdfTerms) }
            is ObjectNode -> {
                if (node.path("type").asText() in setOf("uri", "literal", "bnode", "triple") && node.has("value")) {
                    if (node.path("type").asText() == "uri" && !node.path("truncated").asBoolean(false)) {
                        node.get("value").takeIf { it.isTextual }?.let { node.put("value", compact(it.textValue())) }
                    }
                    return
                }
                node.fields().forEach { (name, child) ->
                    when {
                        name in payloads || name == "value" && !rdfTerms -> Unit
                        name in identifiers && child.isTextual -> node.put(name, compact(child.textValue()))
                        name in identifiers && child is ArrayNode -> child.forEachIndexed { index, item ->
                            if (item.isTextual) child.set(index, TextNode.valueOf(compact(item.textValue())))
                            else compactNode(item, rdfTerms)
                        }
                        else -> compactNode(child, rdfTerms || name in rdfSections)
                    }
                }
            }
        }
    }
}
