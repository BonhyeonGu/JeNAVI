package jenavi.v1

import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.Base64

internal class PlaneTaskClient(
    base: String, private val username: String, private val password: String,
    allowHttp: Boolean, private val mapper: ObjectMapper,
) {
    private val endpoint: URI
    init {
        val uri = runCatching { URI(base) }.getOrNull()
        // shortcut: STA2_COMMAND_ALLOW_HTTP sends console credentials unencrypted; use HTTPS once the Plane has a certificate.
        if (uri == null || uri.host == null || uri.userInfo != null || uri.query != null || uri.fragment != null ||
            (uri.scheme != "https" && !(uri.scheme == "http" && allowHttp)) ||
            username.isBlank() || password.isBlank() || ':' in username) {
            throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "Command gateway requires HTTPS (or STA2_COMMAND_ALLOW_HTTP) and console credentials")
        }
        endpoint = URI(uri.toASCIIString().trimEnd('/') + "/api/tasks")
    }

    fun submit(command: TaskRequest): TaskSubmission {
        val body = mapper.createObjectNode().put("tasking_capability_id", command.capabilityId)
        body.set<com.fasterxml.jackson.databind.JsonNode>("parameters", command.parameters)
        val request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(20))
            .header("Content-Type", "application/json").header("Accept", "application/json")
            .header("Authorization", "Basic " + Base64.getEncoder()
                .encodeToString("$username:$password".toByteArray(Charsets.UTF_8)))
            .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build()
        // Never retry a command: a lost response can still mean that hardware received it.
        val response = try {
            // Plane's server answers the default plain-HTTP h2c upgrade with "400 Invalid HTTP request".
            HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER).build()
                .send(request, HttpResponse.BodyHandlers.ofString())
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            unknownOutcome()
        } catch (error: java.io.IOException) {
            unknownOutcome()
        }
        when (response.statusCode()) {
            400, 422 -> throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Plane rejected command parameters against the capability definition")
            404 -> throw UnresolvedReferencesException(listOf(UnresolvedReference("capabilityId", command.capabilityId.toString(), emptyList())))
            401, 403 -> throw ResponseStatusException(HttpStatus.BAD_GATEWAY, "Plane console credentials lack command permission")
        }
        if (response.statusCode() !in 200..299) unknownOutcome()
        val payload = runCatching { mapper.readTree(response.body()) }.getOrNull() ?: unknownOutcome()
        val task = payload.path("task")
        val id = task.path("id").asText().toLongOrNull()
        if (!payload.path("ok").asBoolean(false) || id == null || id < 0) unknownOutcome()
        return TaskSubmission(id, command.capabilityId,
            task.path("status").takeIf { it.isTextual }?.asText(), command.parameters)
    }

    private fun unknownOutcome(): Nothing = throw ResponseStatusException(HttpStatus.BAD_GATEWAY,
        "Command outcome is unknown. Check Task history before sending another command.")
}
