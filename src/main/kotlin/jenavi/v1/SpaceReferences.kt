package jenavi.v1

import jenavi.city.BuildingDetail

/** Room identifiers share one canonical CityGML ID; names are suggestion text only. */
internal class SpaceReferences(buildings: List<BuildingDetail>) {
    private val rooms = buildings.flatMap { it.spaces }
        .filter { it.cityRoomName != null || it.kind == "CellSpace" }
    private val aliases = rooms.groupBy { it.uri }.mapNotNull { (alias, cells) ->
        cells.map { it.cityUri ?: it.uri }.distinct().singleOrNull()?.let { alias to it }
    }.toMap()

    val names: Map<String, List<String>> = rooms.groupBy { it.cityUri ?: it.uri }.mapValues { (_, cells) ->
        cells.flatMap { listOfNotNull(it.cityRoomName, it.name) }.distinct()
    }

    fun canonicalId(value: String): String = aliases[value] ?: value
}
