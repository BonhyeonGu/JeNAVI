package jenavi.v1

import org.junit.jupiter.api.Test
import org.mockito.Mockito

class RestAliasTests {
    @Test
    fun `observation REST expands MCP compact identifiers including aggregation groups`() {
        val service = Mockito.mock(ObservationService::class.java)
        val room = "https://github.com/BonhyeonGu/resources/lab#room"
        val thing = "http://aidtlab.com:49711/FROST-Server/v2.0/Things(1)"
        ObservationController(service).query(ObservationRequest(mode = "aggregate", metric = "CO₂", space = "citygml:lab#room",
            aggregation = ObservationAggregationRequest(60, listOf(ObservationGroup(things = listOf("sta:Things(1)"))))))
        Mockito.verify(service).query(ObservationRequest(mode = "aggregate", metric = "CO₂", space = room,
            aggregation = ObservationAggregationRequest(60, listOf(ObservationGroup(things = listOf(thing))))))
    }
}
