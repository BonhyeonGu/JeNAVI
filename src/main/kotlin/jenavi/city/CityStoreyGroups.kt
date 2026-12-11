package jenavi.city

import org.apache.jena.rdf.model.Resource
import org.apache.jena.vocabulary.RDF

/** Resolves the dataset's explicit storey CityObjectGroups and their room Roles. */
internal object CityStoreyGroups {
    private const val SKOS = "http://www.w3.org/2004/02/skos/core#"
    private const val ROLE = CityBuildingParts.GROUP + "Role."
    private const val PARENT = CityBuildingParts.GROUP + "CityObjectGroup.parent"
    private const val MEMBER = CityBuildingParts.GROUP + "CityObjectGroup.groupMember"
    private const val ROLE_MEMBER = ROLE + "groupMember"
    private const val ROLE_NAME = ROLE + "role"

    fun read(buildings: List<Resource>, spaces: List<CitySpace>): CityBuildingParts.Membership? {
        if (buildings.isEmpty()) return null
        val model = buildings.first().model
        val buildingUris = buildings.mapTo(mutableSetOf()) { it.uri }
        val floorGroups = buildings.flatMap { children(it) }
            .distinctBy { it.uri }
            .filter { group ->
                group.hasProperty(RDF.type, model.getResource(CityBuildingParts.GROUP + "CityObjectGroup")) &&
                    altLabels(group).any { it.matches(Regex("storeyNo_-?\\d+", RegexOption.IGNORE_CASE)) }
            }
        if (floorGroups.isEmpty()) return null

        val roomUris = spaces.mapNotNullTo(mutableSetOf()) { it.cityUri }
        val roomsByGroup = floorGroups.associate { group ->
            group.uri to groupRooms(group, roomUris)
        }
        val groupsByRoom = mutableMapOf<String, MutableSet<String>>()
        roomsByGroup.forEach { (groupUri, rooms) ->
            rooms.forEach { room -> groupsByRoom.getOrPut(room) { mutableSetOf() }.add(groupUri) }
        }
        val assigned = spaces.map { space ->
            space.copy(levelId = space.cityUri?.let { groupsByRoom[it]?.singleOrNull() })
        }
        val grouped = assigned.groupBy { it.levelId }
        val levels = floorGroups.map { group ->
            val labels = altLabels(group)
            val number = labels.firstNotNullOfOrNull { label ->
                Regex("storeyNo_(-?\\d+)", RegexOption.IGNORE_CASE).matchEntire(label)?.groupValues?.get(1)?.toIntOrNull()
            }
            val code = labels.firstOrNull { it.matches(Regex("[FB]\\d{2,3}", RegexOption.IGNORE_CASE)) }
            val label = when {
                number == null -> labels.firstOrNull { it.startsWith("F") || it.startsWith("B") } ?: group.localName
                number < 0 -> "지하 ${-number}층"
                else -> "${number}층"
            } + (code?.let { " · $it" } ?: "")
            val members = grouped[group.uri].orEmpty()
            CityLevel(group.uri, label, members.mapNotNull { it.elevation }.minOrNull(), members.size, group.uri)
        }.sortedWith(compareBy<CityLevel> { floorNumber(it.label) }.thenBy { it.label }.thenBy { it.id })

        // Keep this explicit so malformed cross-building parent links cannot leak into the tree.
        if (floorGroups.any { parent(it)?.uri !in buildingUris }) return null
        return CityBuildingParts.Membership(levels, assigned)
    }

    private fun floorNumber(label: String): Int = Regex("^(?:지하 )?(\\d+)층")
        .find(label)?.groupValues?.get(1)?.toIntOrNull()?.let { if (label.startsWith("지하")) -it else it }
        ?: Int.MAX_VALUE

    private fun children(building: Resource): List<Resource> {
        val iterator = building.model.listResourcesWithProperty(building.model.createProperty(PARENT), building)
        return try { iterator.toList().filter { it.isURIResource } } finally { iterator.close() }
    }

    private fun parent(group: Resource): Resource? =
        group.getPropertyResourceValue(group.model.createProperty(PARENT))

    private fun groupRooms(group: Resource, roomUris: Set<String>): Set<String> =
        resources(group, MEMBER).flatMap { member ->
            if (member.hasProperty(RDF.type, member.model.getResource(CityBuildingParts.GROUP + "Role"))) {
                if (literal(member, ROLE_NAME)?.equals("room", ignoreCase = true) == true) resources(member, ROLE_MEMBER)
                else emptyList()
            } else listOf(member)
        }.mapNotNull { it.uri.takeIf(roomUris::contains) }.toSet()

    private fun altLabels(resource: Resource): List<String> {
        val iterator = resource.listProperties(resource.model.createProperty(SKOS + "altLabel"))
        return try { iterator.toList().mapNotNull { it.`object`.takeIf { node -> node.isLiteral }?.asLiteral()?.lexicalForm?.trim() } }
        finally { iterator.close() }
    }

    private fun literal(resource: Resource, property: String): String? =
        resource.getProperty(resource.model.createProperty(property))?.`object`?.takeIf { it.isLiteral }?.asLiteral()?.lexicalForm

    private fun resources(resource: Resource, property: String): List<Resource> {
        val iterator = resource.listProperties(resource.model.createProperty(property))
        return try { iterator.toList().mapNotNull { it.`object`.takeIf { node -> node.isURIResource }?.asResource() } }
        finally { iterator.close() }
    }
}
