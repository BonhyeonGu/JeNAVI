package jenavi.sta

import com.fasterxml.jackson.databind.DeserializationFeature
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

class StaAuthenticationException(message: String) : IOException(message)

internal enum class StaSourceCollection {
    Things, Datastreams, Sensors, ObservedProperties, Observations, TaskingCapabilities, Actuators, Locations, Features,
    FeatureTypes
}

internal class StaSourceHttpException(val status: Int) : IOException("FROST returned HTTP $status")

class StaRestClient(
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
        require(base.scheme in setOf("https", "http") && base.host != null) { "STA base must be an HTTP(S) URL" }
        require(base.userInfo == null && base.query == null && base.fragment == null) {
            "STA base must have no credentials, query or fragment"
        }
    }

    fun observations(streamId: Long, after: Long?, from: Instant? = null): List<JsonNode> {
        require(streamId >= 0 && (after == null || after >= 0)) { "STA IDs must be nonnegative" }
        val query = if (after == null) "\$top=1&\$orderby=id%20desc"
        else "\$top=100&\$orderby=id%20asc&\$filter=id%20gt%20$after"
        val dateFilter = if (from == null) "" else {
            (if (after == null) "&\$filter=" else "%20and%20") + "phenomenonTime%20ge%20$from"
        }
        return collection("Datastreams($streamId)/Observations", query + dateFilter)
    }

    /** One ascending page; the caller persists its cursor after successfully storing the page. */
    fun history(streamId: Long, from: Instant, after: Long?, through: Long? = null, pageSize: Int = 100): List<JsonNode> {
        require(streamId >= 0 && (after == null || after >= 0) && (through == null || through >= 0)) {
            "STA IDs must be nonnegative"
        }
        val filters = mutableListOf("phenomenonTime%20ge%20$from")
        after?.let { filters.add("id%20gt%20$it") }
        through?.let { filters.add("id%20le%20$it") }
        return collection("Datastreams($streamId)/Observations",
            "\$top=$pageSize&\$orderby=id%20asc&\$filter=${filters.joinToString("%20and%20")}")
    }

    /** Keyset pagination also works when FROST omits nextLink or caps pages below $top. */
    fun datastreams(): List<Long> {
        val ids = mutableListOf<Long>()
        var after: Long? = null
        while (true) {
            val filter = after?.let { "&\$filter=id%20gt%20$it" } ?: ""
            val page = collection("Datastreams", "\$select=id&\$top=100&\$orderby=id%20asc$filter")
            if (page.isEmpty()) return ids
            for (row in page) {
                val id = (row.get("id") ?: row.get("@iot.id"))?.asText()?.toLongOrNull()
                    ?: throw IOException("STA Datastream ID must be a nonnegative integer")
                if (id < 0 || (after != null && id <= after)) {
                    throw IOException("STA Datastream IDs must be nonnegative and strictly increasing")
                }
                ids.add(id)
                after = id
            }
        }
    }

    /** All capability definitions, with their owning Thing and actuator model. */
    fun actuationDefinitions(): List<JsonNode> {
        val rows = mutableListOf<JsonNode>()
        var after: Long? = null
        while (true) {
            val filter = after?.let { "&\$filter=id%20gt%20$it" } ?: ""
            val page = collection("TaskingCapabilities",
                "\$top=100&\$orderby=id%20asc&\$expand=Actuator,Thing(\$select=id,name),ActuatableProperties$filter")
            if (page.isEmpty()) return rows
            for (row in page) {
                val id = (row.get("id") ?: row.get("@iot.id"))?.asText()?.toLongOrNull()
                    ?: throw IOException("STA capability ID must be a nonnegative integer")
                if (id < 0 || (after != null && id <= after)) {
                    throw IOException("STA capability IDs must be nonnegative and strictly increasing")
                }
                rows.add(row)
                after = id
            }
        }
    }

    fun tasks(from: Instant, after: Long?): List<JsonNode> {
        require(after == null || after >= 0) { "STA IDs must be nonnegative" }
        val cursor = after?.let { "%20and%20id%20gt%20$it" } ?: ""
        return collection("Tasks", "\$top=100&\$orderby=id%20asc&\$filter=creationTime%20ge%20$from$cursor&\$expand=TaskingCapability(\$select=id)")
    }

    /** Pending tasks can change without receiving a new ID. */
    fun task(id: Long): JsonNode? {
        require(id >= 0) { "STA IDs must be nonnegative" }
        val uri = URI.create("${base.toASCIIString().trimEnd('/')}/Tasks($id)?\$expand=TaskingCapability(\$select=id)")
        val response = get(uri)
        when (response.statusCode()) {
            404 -> return null
            401, 403 -> throw StaAuthenticationException("STA read access requires valid credentials and permissions")
            200 -> Unit
            else -> throw IOException("STA task request returned HTTP ${response.statusCode()}")
        }
        val payload = try { mapper.readTree(response.body()) } catch (_: IOException) {
            throw IOException("STA task response is invalid JSON")
        }
        if (payload == null || !payload.isObject) throw IOException("STA task response must be an object")
        return payload
    }

    /** Fetch one source entity without expanding or following links. */
    internal fun source(collection: StaSourceCollection, id: Long): String? {
        require(id >= 0) { "STA IDs must be nonnegative" }
        val uri = URI.create("${base.toASCIIString().trimEnd('/')}/$collection($id)")
        val response = get(uri)
        val status = response.statusCode()
        if (status == 404) return null
        if (status != 200) throw StaSourceHttpException(status)
        val body = response.body()
        val payload = try {
            mapper.readerFor(JsonNode::class.java)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .readValue<JsonNode>(body)
        } catch (_: IOException) {
            throw IOException("FROST response is invalid JSON")
        }
        if (payload == null || !payload.isObject) throw IOException("FROST response must be a JSON object")
        return body
    }

    private fun get(uri: URI): HttpResponse<String> {
        val request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(20))
            .header("Accept", "application/json").GET()
        authorization()?.let { request.header("Authorization", it) }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun collection(path: String, query: String): List<JsonNode> {
        val uri = URI.create("${base.toASCIIString().trimEnd('/')}/$path?$query")
        val request = HttpRequest.newBuilder(uri)
            .timeout(Duration.ofSeconds(20))
            .header("Accept", "application/json")
            .GET()
        authorization()?.let { request.header("Authorization", it) }
        val response = http.send(request.build(), HttpResponse.BodyHandlers.ofString())
        when (response.statusCode()) {
            401, 403 -> throw StaAuthenticationException("STA read access requires valid credentials and permissions")
            200 -> Unit
            else -> throw IOException("STA observation request returned HTTP ${response.statusCode()}")
        }
        val payload = try {
            mapper.readTree(response.body())
        } catch (_: IOException) {
            throw IOException("STA observation response is invalid JSON")
        }
        val observations = payload?.get("value")
        if (observations == null || !observations.isArray || observations.any { !it.isObject }) {
            throw IOException("STA observation response must contain an array of observations")
        }
        return observations.toList()
    }

    private fun authorization(): String? {
        if (username.isNullOrEmpty() && password.isNullOrEmpty()) return null
        if (username.isNullOrEmpty() || password.isNullOrEmpty() || ':' in username) {
            throw StaAuthenticationException("STA requires a username and password")
        }
        val loopback = base.host in setOf("localhost", "127.0.0.1", "[::1]", "::1")
        if (base.scheme != "https" && !loopback && !allowInsecureHttp) {
            throw StaAuthenticationException("STA credentials over remote HTTP require an explicit opt-in")
        }
        return "Basic " + Base64.getEncoder().encodeToString("$username:$password".toByteArray(Charsets.UTF_8))
    }
}
