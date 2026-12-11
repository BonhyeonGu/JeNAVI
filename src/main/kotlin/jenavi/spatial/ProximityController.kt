package jenavi.spatial

import jenavi.mcp.McpAliases
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController

@RestController
class ProximityController(private val proximity: ProximityService) {
    @PostMapping("/api/v1/spatial/nearby")
    fun nearby(@RequestBody request: ProximityRequest): ProximityResponse = proximity.nearby(
        request.copy(originId = request.originId?.let(McpAliases::expand),
            originIds = request.originIds?.map(McpAliases::expand), targetIds = request.targetIds?.map(McpAliases::expand),
            building = request.building?.let(McpAliases::expand)))
}
