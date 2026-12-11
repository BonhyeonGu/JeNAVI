package jenavi.mcp

import com.fasterxml.jackson.databind.ObjectMapper
import jenavi.sta.FROST_CANONICAL_BASE
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class McpAliasesTest {
    private val mapper = ObjectMapper()
    private val city = "https://github.com/BonhyeonGu/resources/"
    private val indoor = "https://paper.9bon.org/data/indoorgml/"
    private val sta = "$FROST_CANONICAL_BASE/"

    @Test
    fun `aliases preserve entire suffix and accept canonical identifiers`() {
        val pairs = mapOf(
            "${city}datasetA#room" to "citygml:datasetA#room",
            "${city}datasetB#room" to "citygml:datasetB#room",
            "${indoor}dataset/C_room_10_29.7" to "indoorgml:dataset/C_room_10_29.7",
            "${sta}Things(97)" to "sta:Things(97)",
            "${sta}TaskingCapabilities(12)" to "sta:TaskingCapabilities(12)"
        )
        pairs.forEach { (iri, alias) ->
            assertEquals(alias, McpAliases.compact(iri))
            assertEquals(iri, McpAliases.expand(alias))
            assertEquals(iri, McpAliases.expand(iri))
            assertEquals(alias, McpAliases.compact(alias))
        }
        listOf("urn:room", "https://example.org/room", "Room 1", "unknown:room").forEach {
            assertEquals(it, McpAliases.compact(it))
            assertEquals(it, McpAliases.expand(it))
        }
    }

    @Test
    fun `compacts nested references and identifier arrays without changing display text`() {
        val response = mapper.readTree("""{
            "items": [{"id":"${city}lab#room", "name":"${city}lab#room",
                "describe":{"arguments":{"id":"${city}lab#room"}},
                "indoorIds":["${indoor}lab/cell"], "aliases":["${indoor}lab/cell"],
                "sources":["${sta}Things(1)"],
                "capabilities":[{"id":"${sta}TaskingCapabilities(2)"}]}],
            "space":"${city}lab#room", "capabilities":["${sta}TaskingCapabilities(2)"],
            "blockedTransitions":["${indoor}lab/door"],
            "candidates":[{"provenance":["${indoor}lab/door"], "steps":[{
                "transitionId":"${indoor}lab/door", "from":{"cityId":"${city}lab#room",
                "indoorId":"${indoor}lab/cell", "stateId":"${indoor}lab/state"}}]}]
        }""")
        McpAliases.compactResponse(response)
        assertEquals("citygml:lab#room", response.at("/items/0/id").asText())
        assertEquals("${city}lab#room", response.at("/items/0/name").asText())
        assertEquals("citygml:lab#room", response.at("/items/0/describe/arguments/id").asText())
        assertEquals("indoorgml:lab/cell", response.at("/items/0/indoorIds/0").asText())
        assertEquals("sta:Things(1)", response.at("/items/0/sources/0").asText())
        assertEquals("sta:TaskingCapabilities(2)", response.at("/items/0/capabilities/0/id").asText())
        assertEquals("sta:TaskingCapabilities(2)", response.at("/capabilities/0").asText())
        assertEquals("indoorgml:lab/door", response.at("/blockedTransitions/0").asText())
        assertEquals("indoorgml:lab/door", response.at("/candidates/0/provenance/0").asText())
        assertEquals("indoorgml:lab/state", response.at("/candidates/0/steps/0/from/stateId").asText())
    }

    @Test
    fun `RDF URI terms compact but literals and truncated terms stay exact`() {
        val term = mapper.readTree("""{"type":"uri","value":"${city}lab#room"}""")
        assertEquals("citygml:lab#room", McpAliases.compactResponse(term).path("value").asText())
        val response = mapper.readTree("""{
            "bindings":[{"resource":{"type":"uri","value":"${city}lab#room"},
                "label":{"type":"literal","value":"${city}lab#room","language":"ko"},
                "partial":{"type":"uri","value":"${city}lab#roo","truncated":true}}],
            "genericAttributes":{"items":[{"value":{"type":"uri","value":"${sta}Things(1)"}}]}
        }""")
        val literal = response.at("/bindings/0/label").deepCopy<com.fasterxml.jackson.databind.JsonNode>()
        val partial = response.at("/bindings/0/partial").deepCopy<com.fasterxml.jackson.databind.JsonNode>()
        McpAliases.compactResponse(response)
        assertEquals("citygml:lab#room", response.at("/bindings/0/resource/value").asText())
        assertEquals(literal, response.at("/bindings/0/label"))
        assertEquals(partial, response.at("/bindings/0/partial"))
        assertEquals("sta:Things(1)", response.at("/genericAttributes/items/0/value/value").asText())
    }

    @Test
    fun `observation values and arbitrary task payloads retain identifier shaped data`() {
        val response = mapper.readTree("""{
            "thing":"${sta}Things(1)", "observation":"${sta}Observations(4)",
            "value":{"id":"${city}lab#room", "bindings":[{"type":"uri","value":"${sta}Things(1)"}]},
            "samples":[{"observation":"${sta}Observations(4)","value":"${city}lab#room"}],
            "result":{"uri":"${city}lab#room"},
            "lastTask":{"id":4,"parameters":{"id":"${city}lab#room"},
                "runLog":[{"uri":"${sta}Tasks(4)"}]}
        }""")
        val original = response.deepCopy<com.fasterxml.jackson.databind.JsonNode>()
        McpAliases.compactResponse(response)
        assertEquals("sta:Things(1)", response.path("thing").asText())
        assertEquals("sta:Observations(4)", response.at("/samples/0/observation").asText())
        listOf("/value", "/samples/0/value", "/result", "/lastTask").forEach {
            assertEquals(original.at(it), response.at(it))
        }
    }
}
