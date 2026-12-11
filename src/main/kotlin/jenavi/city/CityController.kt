package jenavi.city

import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException

@RestController
@RequestMapping("/api/city/buildings")
class CityController(private val service: CityService) {
    @GetMapping
    fun buildings(): CityCatalog = service.catalog()

    @GetMapping("/{id}")
    fun building(@PathVariable id: String): BuildingDetail = service.building(id)
        ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "Building not found")
}
