package jenavi.v1

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonInclude

data class EntityPage(
    val items: List<EntityItem>, val total: Int, val limit: Int, val offset: Int,
    val truncated: Boolean,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val hints: EntitySearchHints? = null,
    @get:JsonIgnore val openingCoverage: OpeningCoverage? = null,
)

data class OpeningCoverage(val linked: Int, val total: Int)

data class EntitySearchHints(val available: List<String>, val metrics: List<String>, val note: String)

data class EntityReference(val id: String, val name: String)

data class EntitySpace(
    val id: String, val name: String, val building: EntityReference?,
    val floor: EntityReference?, val indoorIds: List<String> = emptyList()
)

data class EntityCapability(
    val id: String, val name: String, val actuator: EntityReference?,
    val parameters: String?, val actuatedProperties: List<EntityReference>
)

data class EntityStream(
    val id: String, val name: String, val metrics: List<EntityReference>,
    val observedTargets: List<EntitySpace>
)

data class EntityItem(
    val id: String, val name: String, val kinds: List<String>,
    val description: String? = null,
    val building: EntityReference? = null,
    val floor: EntityReference? = null,
    val installedSpaces: List<EntitySpace> = emptyList(),
    val observedTargets: List<EntitySpace> = emptyList(),
    val streams: List<EntityStream> = emptyList(),
    val capabilities: List<EntityCapability> = emptyList(),
    val sources: List<String> = emptyList(),
    val aliases: List<String> = emptyList(),
    val missing: List<String> = emptyList(),
    @get:JsonInclude(JsonInclude.Include.NON_EMPTY)
    val relatedSpaces: List<EntitySpace> = emptyList(),
)
