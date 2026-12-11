package jenavi.v1

import com.fasterxml.jackson.databind.ObjectMapper
import jenavi.Ontology
import jenavi.sta.StaActuationRdf
import jenavi.sta.StaObservationService
import jenavi.sta.StaTaskReading
import jenavi.sta.STA_TASK_BASE
import jenavi.sta.readTaskInModel
import org.apache.jena.vocabulary.RDF
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException
import java.io.IOException
import java.security.MessageDigest

/** Task reads and command dispatch. Callers authenticate the caller and transport before submit. */
@Service
class TaskService(
    private val ontology: Ontology,
    private val mapper: ObjectMapper,
    @Value("\${STA2_COMMANDS_ENABLED:false}") private val enabled: Boolean = false,
    @Value("\${STA2_COMMAND_TOKEN:}") private val token: String = "",
    @Value("\${STA2_COMMAND_BASE:}") private val planeBase: String = "",
    @Value("\${STA2_COMMAND_USERNAME:}") private val username: String = "",
    @Value("\${STA2_COMMAND_PASSWORD:}") private val password: String = "",
    @Value("\${STA2_COMMAND_ALLOW_HTTP:false}") private val allowHttp: Boolean = false,
    private val sta: StaObservationService? = null,
) {
    val commandsEnabled: Boolean get() = enabled && (token.isEmpty() || token.length >= 32)

    // shortcut: with no STA2_COMMAND_TOKEN every caller may command (demo); set a 32+ character token before real use.
    val commandsOpen: Boolean get() = enabled && token.isEmpty()

    fun isCommandToken(supplied: String): Boolean =
        commandsEnabled && MessageDigest.isEqual(token.toByteArray(Charsets.UTF_8), supplied.toByteArray(Charsets.UTF_8))

    fun task(id: Long): StaTaskReading {
        if (id < 0) throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Task id must be nonnegative")
        val archived = ontology.readTx { model -> readTaskInModel(model.baseModel, id, mapper) }
        if (archived != null) return archived
        // A just-submitted Task reaches the archive only on the next STA poll, so read it from STA meanwhile.
        val live = try { sta?.liveTask(id) } catch (_: IOException) {
            throw ResponseStatusException(HttpStatus.BAD_GATEWAY, "Task is not in the RDF archive yet and STA could not be read")
        }
        return live ?: throw unresolved("id", id.toString(), "Task")
    }

    fun submit(request: TaskRequest): TaskSubmission {
        if (!commandsEnabled) throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Command API is not configured")
        if (request.capabilityId < 0 || !request.parameters.isObject || request.parameters.size() > 100 ||
            request.parameters.toString().length > 16384) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "A nonnegative capabilityId and a parameters object of at most 16 KiB are required")
        }
        val known = ontology.readTx { model ->
            model.baseModel.contains(model.createResource("$STA_TASK_BASE/TaskingCapabilities(${request.capabilityId})"),
                RDF.type, model.createResource(StaActuationRdf.NS + "TaskingCapability"))
        }
        if (!known) throw unresolved("capabilityId", request.capabilityId.toString(), "TaskingCapability")
        // Plane validates current parameter definitions before creating and dispatching the Task.
        return PlaneTaskClient(planeBase, username, password, allowHttp, mapper).submit(request)
    }
    private fun unresolved(field: String, value: String, type: String): UnresolvedReferencesException {
        val candidates = ontology.readTx { model ->
            val subjects = model.baseModel.listResourcesWithProperty(RDF.type, model.createResource(StaActuationRdf.NS + type))
            try {
                subjects.toList().filter { it.isURIResource }.map {
                    if (type == "TaskingCapability") it.uri else it.uri.substringAfterLast('(').substringBefore(')')
                }
            } finally { subjects.close() }
        }
        return UnresolvedReferencesException(listOf(UnresolvedReference(field, value, closestCanonicalValues(value, candidates))))
    }
}
