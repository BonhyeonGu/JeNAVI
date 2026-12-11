package jenavi.sta

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.Base64

data class StaReportedStateSnapshot(
    val capabilityId: Long,
    val state: JsonNode,
    val source: String,
    val reportedAt: Instant? = null,
)

/** Console credentials are separate from FROST credentials; configure this client explicitly. */
class StaReportedStateClient(
    private val base: URI,
    private val mapper: ObjectMapper,
    private val username: String? = null,
    private val password: String? = null,
    private val allowInsecureHttp: Boolean = false,
) {
    private val http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

    init {
        require(base.scheme in setOf("https", "http") && base.host != null) {
            "STA console base must be an HTTP(S) URL"
        }
        require(base.userInfo == null && base.query == null && base.fragment == null) {
            "STA console base must have no credentials, query or fragment"
        }
    }

    fun states(): List<StaReportedStateSnapshot> {
        val endpoint = URI.create("${base.toASCIIString().trimEnd('/')}/api/actuators")
        val request = HttpRequest.newBuilder(endpoint)
            .timeout(Duration.ofSeconds(20))
            .header("Accept", "application/json")
            .GET()
        authorization()?.let { request.header("Authorization", it) }
        val response = http.send(request.build(), HttpResponse.BodyHandlers.ofString())
        when (response.statusCode()) {
            401, 403 -> throw StaAuthenticationException("STA console reported state requires console read permissions")
            200 -> Unit
            else -> throw IOException("STA console reported state request returned HTTP ${response.statusCode()}")
        }
        val payload = try {
            mapper.readTree(response.body())
        } catch (_: IOException) {
            throw IOException("STA console reported state response is invalid JSON")
        }
        val actuators = payload?.get("actuators")
        if (actuators == null || !actuators.isArray) {
            throw IOException("STA console response must contain an actuators array")
        }
        val snapshots = mutableListOf<StaReportedStateSnapshot>()
        val seen = mutableSetOf<Long>()
        for (actuator in actuators) {
            val capabilities = actuator.get("capabilities")
            if (capabilities == null || !capabilities.isArray) {
                throw IOException("STA console actuator must contain a capabilities array")
            }
            for (capability in capabilities) {
                val id = capability.get("id")?.asText()?.toLongOrNull()
                if (id == null || id < 0 || !seen.add(id)) {
                    throw IOException("STA console capability IDs must be unique nonnegative integers")
                }
                val runtime = capability.get("runtime")
                if (runtime == null || !runtime.isObject) {
                    throw IOException("STA console capability must contain runtime information")
                }
                val state = runtime.get("reportedState") ?: continue
                if (state.isNull) continue
                if (!state.isObject) throw IOException("STA console reported state must be a JSON object")
                // Plane exposes only the latest state, without a device report timestamp or historical reports.
                snapshots.add(StaReportedStateSnapshot(id, state, endpoint.toASCIIString()))
            }
        }
        return snapshots
    }

    private fun authorization(): String? {
        if (username.isNullOrEmpty() && password.isNullOrEmpty()) return null
        if (username.isNullOrEmpty() || password.isNullOrEmpty() || ':' in username) {
            throw StaAuthenticationException("STA console requires a username and password")
        }
        val loopback = base.host.lowercase() in setOf("localhost", "127.0.0.1", "[::1]", "::1")
        if (base.scheme != "https" && !loopback && !allowInsecureHttp) {
            throw StaAuthenticationException("STA console credentials over remote HTTP require a separate explicit opt-in")
        }
        return "Basic " + Base64.getEncoder().encodeToString("$username:$password".toByteArray(Charsets.UTF_8))
    }
}
