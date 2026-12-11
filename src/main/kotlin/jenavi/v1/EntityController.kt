package jenavi.v1

import jenavi.mcp.McpAliases
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
class EntityController(private val service: EntityService) {
    @GetMapping("/api/v1/entities")
    fun entities(
        @RequestParam(required = false) q: String?,
        @RequestParam(required = false) type: String?,
        @RequestParam(required = false) id: String?,
        @RequestParam(required = false) building: String?,
        @RequestParam(required = false) floor: String?,
        @RequestParam(required = false) space: String?,
        @RequestParam(defaultValue = "50") limit: Int,
        @RequestParam(defaultValue = "0") offset: Int,
    ) = service.search(q?.let(McpAliases::expand), type, id?.let(McpAliases::expand), building?.let(McpAliases::expand),
        floor?.let(McpAliases::expand), space?.let(McpAliases::expand), limit, offset)
}
