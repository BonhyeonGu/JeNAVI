package jenavi.v1

import com.fasterxml.jackson.databind.JsonNode
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*
import org.springframework.web.server.ResponseStatusException
import jakarta.servlet.http.HttpServletRequest

data class TaskRequest(val capabilityId: Long, val parameters: JsonNode)
data class TaskSubmission(
    val taskId: Long, val capabilityId: Long, val status: String?, val parameters: JsonNode,
    val source: String = "STA Plane",
    val stateMeaning: String = "Command status, not independently confirmed physical state"
)

@RestController
class TaskController(private val tasks: TaskService) {
    // Return the task API's explicit reason without enabling exception messages application-wide.
    @ExceptionHandler(ResponseStatusException::class)
    fun taskError(error: ResponseStatusException) =
        ResponseEntity.status(error.statusCode).body(mapOf("message" to error.reason))

    @GetMapping("/api/v1/tasks/{id}")
    fun task(@PathVariable id: Long) = tasks.task(id)

    @PostMapping("/api/v1/tasks", consumes = ["application/json"])
    @ResponseStatus(HttpStatus.ACCEPTED)
    fun submit(@RequestHeader(value = "Authorization", required = false) authorization: String?,
               @RequestBody request: TaskRequest, servlet: HttpServletRequest): TaskSubmission {
        if (!tasks.commandsEnabled) {
            throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Command API is not configured")
        }
        if (tasks.commandsOpen) return tasks.submit(request)
        if (!servlet.isSecure && servlet.remoteAddr !in setOf("127.0.0.1", "::1", "0:0:0:0:0:0:0:1")) {
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "Command requests require HTTPS or a loopback connection")
        }
        val supplied = authorization?.takeIf { it.startsWith("Bearer ") }?.removePrefix("Bearer ").orEmpty()
        if (!tasks.isCommandToken(supplied)) {
            throw ResponseStatusException(HttpStatus.UNAUTHORIZED, "Command bearer token required")
        }
        return tasks.submit(request)
    }
}
