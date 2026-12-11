package jenavi.v1

import jenavi.Ontology
import jenavi.city.BuildingDetail
import jenavi.city.CityRepository
import jenavi.city.CityService
import jenavi.city.CitySpace
import jenavi.city.CityTransition
import org.apache.jena.ontology.OntModelSpec
import org.apache.jena.rdf.model.ModelFactory
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.server.ResponseStatusException

class RouteTests {
    private val spaces = listOf(
        room("lobby", "로비+복도"),
        room("test", "실내테스트실"),
        room("server", "서버실")
    )
    private fun room(id: String, name: String) =
        CitySpace("urn:cell:$id", name, "CellSpace", "F1", 0.0, emptyList(), "urn:city:$id", "urn:state:$id",
            cityRoomName = name)
    private fun edge(id: String, from: String, to: String, kind: String = "door") =
        CityTransition("urn:edge:$id", "urn:cell:$from", if (to == "outside") "urn:outside" else "urn:cell:$to",
            1.0, targetStateName = if (to == "outside") "Outside" else null, kind = kind)
    private fun building(edges: List<CityTransition>) =
        BuildingDetail("lab", "Lab", "urn:city:model", "urn:indoor:model",
            spaces.size, edges.size, emptyList(), emptyList(), emptyList(), spaces, edges)
    private fun graph() = building(listOf(
        edge("lobby-test", "lobby", "test"),
        edge("test-server", "test", "server"),
        edge("lobby-exit", "lobby", "outside"),
        edge("test-exit", "test", "outside"),
        edge("server-window", "server", "outside", "window")
    ))

    @Test
    fun `outside candidates are distinct exit transitions and windows are excluded`() {
        val result = planRoutes(graph(), RouteRequest("lab", "urn:city:server", destination = "outside"))
        assertEquals("candidate", result.status)
        assertEquals(listOf("urn:edge:test-exit", "urn:edge:lobby-exit"), result.candidates.map { it.steps.last().transitionId })
        assertEquals(listOf(2, 3), result.candidates.map { it.transitionCount })
        assertTrue(result.candidates.all { !it.confirmed && "verified_emergency_exit" in it.missingEvidence })
        assertTrue(result.candidates.all { it.steps.none { step -> step.kind == "window" } })
        assertEquals("urn:city:server", result.candidates.first().from.id)
        assertTrue(result.candidates.first().provenance.contains("urn:edge:test-server"))
    }

    @Test
    fun `blocked room aliases remove its cells while other exit remains reachable`() {
        val result = planRoutes(graph(), RouteRequest("lab", "urn:state:test", destination = "outside",
            blockedSpaces = listOf("urn:city:lobby")))
        assertEquals("candidate", result.status)
        assertEquals(1, result.candidates.size)
        assertEquals("urn:edge:test-exit", result.candidates.single().steps.single().transitionId)
        val blocked = planRoutes(graph(), RouteRequest("lab", "urn:city:test", destination = "outside",
            blockedTransitions = listOf("urn:edge:test-exit", "urn:edge:lobby-exit")))
        assertEquals("no_route", blocked.status)
        assertTrue(blocked.candidates.isEmpty())
    }

    @Test
    fun `outside is not a shortcut between otherwise disconnected indoor rooms`() {
        val graph = building(listOf(edge("lobby-exit", "lobby", "outside"), edge("server-exit", "server", "outside")))
        val result = planRoutes(graph, RouteRequest("lab", "urn:city:lobby", to = "urn:city:server"))
        assertEquals("no_route", result.status)
    }

    @Test
    fun `unknown targets and exclusions are rejected while absent outside is missing data`() {
        assertThrows(ResponseStatusException::class.java) {
            planRoutes(graph(), RouteRequest("lab", "urn:city:test", to = "urn:unknown"))
        }
        assertThrows(ResponseStatusException::class.java) {
            planRoutes(graph(), RouteRequest("lab", "urn:city:test", destination = "outside", blockedTransitions = listOf("urn:missing")))
        }
        val result = planRoutes(building(emptyList()), RouteRequest("lab", "urn:city:test", destination = "outside"))
        assertEquals("insufficient_data", result.status)
        assertTrue("destination_not_identified" in result.missingEvidence)
    }

    @Test
    fun `equal cost paths use stable transition order and a zero length path is supported`() {
        val edges = listOf(edge("b", "lobby", "test"), edge("a", "lobby", "test"), edge("c", "test", "server"))
        val request = RouteRequest("lab", "urn:city:lobby", to = "urn:city:server")
        val result = planRoutes(building(edges), request)
        assertEquals(listOf("urn:edge:a", "urn:edge:c"), result.candidates.single().steps.map { it.transitionId })
        assertEquals(result, planRoutes(building(edges.reversed()), request))
        val same = planRoutes(graph(), request.copy(from = "urn:city:server"))
        assertEquals(0, same.candidates.single().transitionCount)
    }

    @Test
    fun `HTTP rejects invalid planning options before fetching a building`() {
        val model = ModelFactory.createOntologyModel(OntModelSpec.OWL_MEM)
        try {
            val http = MockMvcBuilders.standaloneSetup(RouteController(CityService(CityRepository(Ontology(model))))).build()
            val invalid = listOf(
                """{"building":"lab","from":"urn:test"}""",
                """{"building":"lab","from":"urn:test","to":"urn:target","destination":"outside"}""",
                """{"building":"lab","from":"urn:test","destination":"accessible_restroom"}""",
                """{"building":"lab","from":"urn:test","destination":"outside","limit":50}"""
            )
            invalid.forEach { body ->
                http.perform(post("/api/v1/routes/plan").contentType("application/json").content(body))
                    .andExpect(status().isBadRequest)
            }
            http.perform(post("/api/v1/routes/plan").contentType("application/json")
                .content("""{"building":"missing","from":"urn:test","destination":"outside"}"""))
                .andExpect(status().isNotFound)
        } finally { model.close() }
    }
}
