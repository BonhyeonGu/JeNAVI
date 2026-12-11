package jenavi.city

import org.springframework.stereotype.Service
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import java.net.URI

@Service
class CityService(private val repository: CityRepository) {
    fun catalog() = CityCatalog(repository.readBuildings().map { detail(it).summary() })
    internal fun details(): List<BuildingDetail> = repository.readBuildings(includeRoomNames = true).map(::detail)
    fun building(id: String): BuildingDetail? = repository.readBuildings(id).firstOrNull()?.let(::detail)

    fun resource(uri: String): CityResourceDetail {
        val parsed = runCatching { URI(uri) }.getOrNull()
        val valid = parsed != null && parsed.isAbsolute && when (parsed.scheme.lowercase()) {
            "http", "https" -> !parsed.isOpaque && !parsed.rawAuthority.isNullOrBlank()
            "urn" -> parsed.isOpaque && parsed.rawSchemeSpecificPart.isNotBlank()
            "file" -> !parsed.isOpaque && parsed.path?.startsWith('/') == true
            else -> false
        }
        if (!valid) throw ResponseStatusException(HttpStatus.BAD_REQUEST, "An absolute http, https, urn or file RDF IRI is required")
        return repository.readResource(uri)
    }

    private fun detail(data: BuildingData): BuildingDetail {
        val spaces = data.spaces
        val levels = data.levels
        // Keep actual footprints from different parts represented in the fallback preview.
        val groups = spaces.filter { it.polygon.isNotEmpty() && it.elevation != null }
            .groupBy { it.levelId }.values.map { it.iterator() }
        val preview = mutableListOf<Footprint>()
        while (preview.size < 100 && groups.any { it.hasNext() }) {
            for (group in groups) {
                if (group.hasNext() && preview.size < 100) {
                    val space = group.next()
                    preview += Footprint(space.polygon, space.elevation!!)
                }
            }
        }
        val name = data.sourceName.replace('_', ' ').trim()
        return BuildingDetail(data.id, name, data.cityModelUri, data.indoorUri,
            spaces.size, data.transitions.size, levels, preview, data.previewFaces, spaces, data.transitions)
    }
}
