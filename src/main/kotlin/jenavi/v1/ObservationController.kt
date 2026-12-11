package jenavi.v1

import com.fasterxml.jackson.annotation.JsonInclude
import jenavi.mcp.McpAliases
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController

@RestController
class ObservationController(private val service: ObservationService) {
    @PostMapping("/api/v1/observations/query")
    fun query(@RequestBody request: ObservationRequest): ObservationResponse = service.query(request.expandIds())
}

/** REST accepts the compact identifiers that MCP returns as well as full IRIs. */
private fun ObservationRequest.expandIds(): ObservationRequest {
    fun String?.full() = this?.let(McpAliases::expand)
    return copy(metric = metric.full(), thing = thing.full(), space = space.full(), building = building.full(), floor = floor.full(),
        aggregation = aggregation?.let { options -> options.copy(groups = options.groups.map { group ->
            group.copy(space = group.space.full(), things = group.things.map(McpAliases::expand))
        }) })
}

data class ObservationRequest(
    val mode: String = "latest",
    val metric: String? = null,
    val thing: String? = null,
    val space: String? = null,
    val building: String? = null,
    val floor: String? = null,
    val from: String? = null,
    val to: String? = null,
    val order: String = "desc",
    val limit: Int = 50,
    val maxAgeSeconds: Long? = 300,
    val expectedIntervalSeconds: Long? = null,
    val threshold: ObservationThreshold? = null,
    val pageFrom: String? = null,
    val lookbackSeconds: Long? = null,
    val aggregation: ObservationAggregationRequest? = null,
    val groupBy: String? = null
)

data class ObservationThreshold(val operator: String, val value: Double, val unit: String, val source: String)
data class ObservationPlace(val id: String, val name: String?)
data class ObservationSample(val observation: String, val time: String, val value: Any?)
data class ObservationAssessment(
    val status: String,
    val threshold: ObservationThreshold?,
    val exceedingSamples: Int,
    val observedExceedanceSpanSeconds: Long?,
    val explanation: String
)
data class ObservationItem(
    val thing: String, val name: String, val datastream: String, val metric: String, val field: String,
    val unit: String?, val sourceUnit: String?, val value: Any?, val time: String?, val observation: String?,
    val freshness: String, val ageSeconds: Long?, val installedSpaces: List<ObservationPlace>,
    val observedSpaces: List<ObservationPlace>, val samples: List<ObservationSample>,
    val sampleCount: Int, val samplesTruncated: Boolean, val unchanged: Boolean?,
    val gapCount: Int?, val assessment: ObservationAssessment?
)
data class ObservationResponse(
    val mode: String, val generatedAt: String, val from: String?, val to: String?,
    val maxAgeSeconds: Long?, val expectedIntervalSeconds: Long?,
    val collectionStatus: String, val matchedFields: Int, val returnedFields: Int, val truncated: Boolean,
    val missingFields: Int, val staleFields: Int, val excludedFromRanking: Int,
    val limitations: List<String>, val items: List<ObservationItem>,
    val historyCoverage: String? = null,
    val pageFrom: String? = null, val pageTo: String? = null, val nextFrom: String? = null,
    val aggregation: ObservationAggregation? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val groupBy: String? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val groups: List<ObservationSpaceGroup>? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val unplaced: List<String>? = null
)

data class ObservationSpaceBasis(val observed: Int, val installed: Int)
data class ObservationSpaceGroup(
    val space: ObservationPlace, val mean: Double, val min: Double, val max: Double,
    val sensorCount: Int, val basis: ObservationSpaceBasis, val sensors: List<String>, val unit: String
)

data class ObservationAggregationRequest(val bucketSeconds: Long = 60, val groups: List<ObservationGroup> = emptyList())
data class ObservationGroup(val space: String? = null, val things: List<String> = emptyList())
data class ObservationGroupResult(val group: ObservationGroup, val fieldCount: Int, val mean: Double?, val sum: Double?)
data class ObservationAggregation(val status: String, val bucketSeconds: Long, val commonBucketCount: Int,
    val unit: String?, val groups: List<ObservationGroupResult>, val method: String)
