package jenavi.v1

import jenavi.city.BuildingDetail
import jenavi.city.CityOpenings
import jenavi.city.CityRepository
import jenavi.city.cityEntityName
import org.apache.jena.query.QueryExecution
import org.apache.jena.rdf.model.Model

/** IndoorGML boundary references identify the CityGML openings adjoining room states. */
internal fun openingEntities(model: Model, spaces: Map<String, EntitySpace>, buildings: List<BuildingDetail>): List<EntityItem> {
    val roomLinks = mutableMapOf<String, MutableSet<String>>()
    val query = """
        PREFIX ig: <${CityRepository.IGML}>
        SELECT DISTINCT ?opening ?room WHERE {
            ?boundary ig:externalReference/ig:uri ?openingReference .
            ?boundary (ig:duality|^ig:duality) ?transition .
            ?transition ig:connects ?state .
            ?state (ig:duality|^ig:duality) ?cell .
            OPTIONAL { ?cell ig:externalReference/ig:uri ?roomReference }
            BIND(IRI(STR(?openingReference)) AS ?opening)
            BIND(IF(BOUND(?roomReference), IRI(STR(?roomReference)), ?cell) AS ?room)
            FILTER(isIRI(?opening) && isIRI(?room))
        }
    """.trimIndent()
    QueryExecution.create(query, model).use { execution ->
        val rows = execution.execSelect()
        while (rows.hasNext()) {
            val row = rows.next()
            roomLinks.getOrPut(row.getResource("opening").uri) { mutableSetOf() }.add(row.getResource("room").uri)
        }
    }
    val roomAliases = spaces.values.flatMap { room -> (listOf(room.id) + room.indoorIds).map { it to room } }.toMap()
    return listOf("door", "window").flatMap { kind ->
        CityOpenings.ids(model, kind).map { id ->
            val opening = model.getResource(id)
            val rooms = roomLinks[opening.uri].orEmpty().mapNotNull(roomAliases::get).distinctBy { it.id }.sortedBy { it.id }
            val building = buildings.firstOrNull { CityOpenings.belongsTo(id, it.cityModelUri) }
            val floor = rooms.filter { it.building?.id == building?.id }.mapNotNull { it.floor }.distinct().singleOrNull()
            val preferredLabel = opening.getProperty(model.getProperty("http://www.w3.org/2004/02/skos/core#prefLabel"))
                ?.`object`?.takeIf { it.isLiteral }?.asLiteral()?.string
            EntityItem(id, cityEntityName(opening), listOf(kind),
                building = building?.let { EntityReference(it.id, it.name) }, floor = floor,
                relatedSpaces = rooms, sources = listOf(id), aliases = listOfNotNull(opening.localName, preferredLabel).distinct())
        }
    }
}
