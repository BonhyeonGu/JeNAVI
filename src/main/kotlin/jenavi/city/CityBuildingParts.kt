package jenavi.city

import org.apache.jena.rdf.model.Resource
import org.apache.jena.vocabulary.RDF

/** Dataset-specific CityGML membership, followed from one CityModel rather than a graph scan. */
internal object CityBuildingParts {
    internal const val BLDG = "https://dataset-dl.liris.cnrs.fr/rdf-owl-urban-data-ontologies/Ontologies/CityGML/2.0/building#"
    internal const val GROUP = "https://dataset-dl.liris.cnrs.fr/rdf-owl-urban-data-ontologies/Ontologies/CityGML/2.0/cityobjectgroup#"
    private const val SKOS = "http://www.w3.org/2004/02/skos/core#"
    data class Membership(val levels: List<CityLevel>, val spaces: List<CitySpace>)

    fun read(cityModel: Resource?, spaces: List<CitySpace>): Membership {
        if (cityModel == null) return Membership(emptyList(), spaces)
        val pending = ArrayDeque<Resource>()
        val visited = mutableSetOf<String>()
        val parts = mutableListOf<Resource>()
        val buildings = mutableListOf<Resource>()
        pending.add(cityModel)
        val membership = listOf(CityRepository.CITY_CORE + "CityModel.cityObjectMember",
            GROUP + "CityObjectGroup.groupMember", GROUP + "Role.groupMember",
            BLDG + "AbstractBuilding.consistsOfBuildingPart")
        while (pending.isNotEmpty()) {
            val node = pending.removeFirst()
            if (!visited.add(node.uri)) continue
            if (node.hasProperty(RDF.type, node.model.getResource(BLDG + "Building"))) buildings += node
            if (node.hasProperty(RDF.type, node.model.getResource(BLDG + "BuildingPart"))) parts += node
            membership.forEach { predicate -> pending.addAll(resources(node, predicate)) }
        }
        CityStoreyGroups.read(buildings, spaces)?.let { return it }
        val roomParts = mutableMapOf<String, MutableSet<String>>()
        for (part in parts) {
            for (room in resources(part, BLDG + "AbstractBuilding.interiorRoom")) {
                roomParts.getOrPut(room.uri) { mutableSetOf() }.add(part.uri)
            }
        }
        // Ambiguous or missing external links remain unassigned; elevation is not a floor identifier.
        val assigned = spaces.map { it.copy(levelId = roomParts[it.cityUri]?.singleOrNull()) }
        val grouped = assigned.groupBy { it.levelId }
        val levels = parts.map { part ->
            val members = grouped[part.uri].orEmpty()
            val label = literal(part, SKOS + "altLabel") ?: literal(part, SKOS + "prefLabel") ?: part.localName
            CityLevel(part.uri, label, members.mapNotNull { it.elevation }.minOrNull(), members.size, part.uri)
        }.sortedWith(compareBy<CityLevel> { it.elevation ?: Double.POSITIVE_INFINITY }.thenBy { it.label }.thenBy { it.id })
        return Membership(levels, assigned)
    }

    private fun resources(subject: Resource, predicate: String): List<Resource> {
        val iterator = subject.listProperties(subject.model.createProperty(predicate))
        return try {
            iterator.toList().mapNotNull { it.`object`.takeIf { node -> node.isURIResource }?.asResource() }
        } finally { iterator.close() }
    }

    private fun literal(subject: Resource, predicate: String): String? =
        subject.getProperty(subject.model.createProperty(predicate))?.`object`
            ?.takeIf { it.isLiteral }?.asLiteral()?.lexicalForm
}
