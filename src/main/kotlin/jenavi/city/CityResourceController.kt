package jenavi.city

import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
class CityResourceController(private val service: CityService) {
    @GetMapping("/api/city/resource")
    fun resource(@RequestParam uri: String): CityResourceDetail = service.resource(uri)
}
