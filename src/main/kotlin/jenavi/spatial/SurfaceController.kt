package jenavi.spatial

import jenavi.mcp.McpAliases
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
class SurfaceController(private val surfaces: SurfaceService) {
    @GetMapping("/api/v1/spatial/surfaces")
    fun list(@RequestParam(required = false) building: String?, @RequestParam(required = false) geometryId: String?,
             @RequestParam(required = false) cursor: String?, @RequestParam(defaultValue = "5") limit: Int,
             @RequestParam(required = false) entityId: String?): SurfacePage<*> =
        surfaces.list(SurfaceRequest(building?.let(McpAliases::expand), geometryId?.let(McpAliases::expand), cursor, limit,
            entityId?.let(McpAliases::expand)))
}
