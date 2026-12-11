package jenavi.v1

import jenavi.city.CityBuildingParts
import jenavi.city.CityRepository
import org.apache.jena.query.QueryExecution
import org.apache.jena.rdf.model.Model
import org.apache.jena.vocabulary.RDF
import org.apache.jena.vocabulary.RDFS

/** IndoorGML boundary references identify the CityGML openings adjoining room states. */
internal fun openingEntities(model: Model, spaces: Map<String, EntitySpace>): List<EntityItem> {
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
    return listOf("door" to "Door", "window" to "Window").flatMap { (kind, type) ->
        val resources = model.listResourcesWithProperty(RDF.type, model.getResource(CityBuildingParts.BLDG + type))
        val openings = try { resources.toList().filter { it.isURIResource } } finally { resources.close() }
        openings.map { opening ->
            val name = listOf("http://www.w3.org/2004/02/skos/core#prefLabel",
                "http://www.w3.org/2004/02/skos/core#altLabel", RDFS.label.uri).firstNotNullOfOrNull { predicate ->
                opening.getProperty(model.getProperty(predicate))?.`object`?.takeIf { it.isLiteral }?.asLiteral()?.string
            } ?: opening.uri
            val rooms = roomLinks[opening.uri].orEmpty().mapNotNull(roomAliases::get).distinctBy { it.id }.sortedBy { it.id }
            EntityItem(opening.uri, name, listOf(kind), relatedSpaces = rooms, sources = listOf(opening.uri))
        }
    }
}
