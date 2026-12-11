package jenavi.city

data class CityCatalog(val buildings: List<BuildingSummary>)
data class CityLevel(val id: String, val label: String, val elevation: Double?, val spaceCount: Int, val uri: String?)
data class Footprint(val polygon: List<List<Double>>, val elevation: Double)
data class CitySpace(
    val uri: String, val name: String, val kind: String, val levelId: String?,
    val elevation: Double?, val polygon: List<List<Double>>, val cityUri: String?, val stateUri: String?,
    val faces: List<List<List<Double>>> = emptyList(), val cityRoomName: String? = null
)
data class CityTransition(
    val uri: String, val source: String, val target: String, val weight: Double?,
    val sourceStateName: String? = null, val targetStateName: String? = null, val kind: String? = null,
    val coordinates: List<List<Double>> = emptyList()
)
data class CityResourceRow(
    val property: String, val value: String, val link: String?, val datatype: String?, val truncated: Boolean
)
data class CityResourceDetail(
    val uri: String, val outgoing: List<CityResourceRow>, val incoming: List<CityResourceRow>,
    val outgoingTruncated: Boolean, val incomingTruncated: Boolean, val limit: Int
)
data class BuildingSummary(
    val id: String, val name: String, val cityModelUri: String?,
    val indoorUri: String, val spaceCount: Int, val transitionCount: Int,
    val levels: List<CityLevel>, val preview: List<Footprint>, val previewFaces: List<List<List<Double>>>
)
data class BuildingDetail(
    val id: String, val name: String, val cityModelUri: String?,
    val indoorUri: String, val spaceCount: Int, val transitionCount: Int,
    val levels: List<CityLevel>, val preview: List<Footprint>, val previewFaces: List<List<List<Double>>>,
    val spaces: List<CitySpace>, val transitions: List<CityTransition>
) {
    fun summary() = BuildingSummary(id, name, cityModelUri, indoorUri,
        spaceCount, transitionCount, levels, preview, previewFaces)
}
