package jenavi.mcp

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.servlet.http.HttpServletRequest
import jenavi.v1.UnresolvedReferencesException
import jenavi.v1.EmptyMatchException
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestMethod
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException
import java.security.MessageDigest

@RestController
@RequestMapping("/mcp")
class McpController(
    private val mapper: ObjectMapper,
    private val tools: McpTools,
    @Value("\${JENAVI_MCP_TOKEN:}") private val token: String = "",
    @Value("\${JENAVI_MCP_ALLOW_REMOTE:false}") private val allowRemote: Boolean = false
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val reader = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
    private val versions = listOf("2025-11-25", "2025-06-18", "2025-03-26")
    private val localAddresses = setOf("127.0.0.1", "::1", "0:0:0:0:0:0:0:1")

    @RequestMapping(method = [RequestMethod.GET, RequestMethod.DELETE])
    fun noStream(request: HttpServletRequest): ResponseEntity<*> = accessError(request, commandToken(request))
        ?: ResponseEntity.status(405).allow(HttpMethod.POST).build<Void>()

    @PostMapping(consumes = [MediaType.APPLICATION_JSON_VALUE], produces = [MediaType.APPLICATION_JSON_VALUE])
    fun post(request: HttpServletRequest): ResponseEntity<*> {
        val commandToken = commandToken(request)
        accessError(request, commandToken)?.let { return it }
        val commander = commandToken || tools.commandsOpen()
        val bytes = request.inputStream.readNBytes(32 * 1024 + 1)
        if (bytes.size > 32 * 1024) return rpcError(413, null, -32600, "Request exceeds 32 KiB")
        val message = try {
            reader.readTree(bytes)
        } catch (_: JsonProcessingException) {
            return rpcError(400, null, -32700, "Invalid JSON")
        }
        val id = message?.get("id")
        val method = message?.path("method")?.textValue()
        val params = message?.get("params") ?: mapper.createObjectNode()
        if (message == null || !message.isObject || message.path("jsonrpc").textValue() != "2.0" ||
            method.isNullOrBlank() || (id != null && !id.isTextual && !id.isIntegralNumber)) {
            return rpcError(400, null, -32600, "Invalid JSON-RPC request")
        }
        if (!params.isObject) return rpcError(400, id, -32602, "params must be an object")
        if (id == null) {
            return if (method.startsWith("notifications/")) ResponseEntity.accepted().build<Void>()
            else ResponseEntity.badRequest().build<Void>()
        }
        val result = when (method) {
            "initialize" -> {
                val requested = params.path("protocolVersion").textValue()
                    ?: return rpcError(200, id, -32602, "protocolVersion is required")
                mapOf(
                    "protocolVersion" to (requested.takeIf { it in versions } ?: versions.first()),
                    "capabilities" to mapOf("tools" to mapOf("listChanged" to false)),
                    "serverInfo" to mapOf("name" to "jenavi", "version" to "1.0.0"),
                    "instructions" to "For application development, fetch /api/openapi.json from this MCP server's HTTP origin for the REST paths and schemas. " +
                        "REST accepts the same compact identifiers. " +
                        "Resolve unknown room and device names with find_entities. " +
                        "Pass the returned compact identifiers such as citygml:, sta: and indoorgml: unchanged to Jenavi tools. " +
                        "Identifiers and vocabulary terms are not web addresses; do not fetch them over HTTP. Inspect them with describe_entity. " +
                        "describe_entity defaults to a compact summary. Use view=details for every relation and attributeName for a known CityGML property, or view=properties for names, datatypes and units only. " +
                        "For a full description, choose a small limit when you need only a few details. Increase it if the relevant section is truncated. " +
                        "For a repeated observation question about the same entities, reuse the tool and arguments in reuseHint and call it for a fresh response. " +
                        "Use lookbackSeconds for relative rankings and historical queries. Keep explicit bounds for a fixed interval. " +
                        "For time-aligned group averages, use aggregate_observations with the requested bucket size and groups. " +
                        "Use find_nearby for geometric proximity from an entity or explicit coordinates; use plan_route for IndoorGML passage routes. " +
                        "Preserve observation freshness, units and historyCoverage. Route candidates do not certify safe evacuation. " +
                        "A FROST Task status describes a command, not a confirmed physical device state."
                )
            }
            "ping" -> emptyMap<String, Any>()
            "tools/list" -> mapOf("tools" to tools.definitions(commander))
            "tools/call" -> {
                val name = params.path("name").textValue()
                    ?: return rpcError(200, id, -32602, "Tool name is required")
                if (!tools.contains(name, commander)) return rpcError(200, id, -32602, "Unknown tool")
                val arguments = params.get("arguments") ?: mapper.createObjectNode()
                callTool(name, arguments, request)
            }
            else -> return rpcError(200, id, -32601, "Method not found")
        }
        return ResponseEntity.ok().body(mapOf("jsonrpc" to "2.0", "id" to id, "result" to result))
    }

    private fun callTool(name: String, arguments: JsonNode, request: HttpServletRequest): Map<String, Any> = try {
        toolResult(tools.call(name, arguments), request)
    } catch (e: EmptyMatchException) {
        val payload = mapper.valueToTree<com.fasterxml.jackson.databind.node.ObjectNode>(e.result)
            .put("status", "empty").put("reason", e.reason)
        val value = if (arguments.path("includeIris").asBoolean(false)) payload else McpAliases.compactResponse(payload)
        toolResult(value, request)
    } catch (e: UnresolvedReferencesException) {
        val unresolved = e.unresolved.map { reference ->
            val field = if (name == "submit_task" && reference.field == "capabilityId") "capability" else reference.field
            reference.copy(field = field, value = arguments.get(field)?.takeIf { it.isValueNode }?.asText() ?: reference.value,
                suggestions = reference.suggestions.map(McpAliases::compact))
        }
        val value = mapOf("status" to "unresolved", "unresolved" to unresolved)
        toolResult(value, request)
    } catch (e: IllegalArgumentException) {
        toolError(e.message ?: "Invalid tool arguments")
    } catch (e: ResponseStatusException) {
        if (e.statusCode.is5xxServerError) {
            logger.warn("MCP tool {} failed", name, e)
            if (name == "submit_task") toolError(e.reason ?: "Check Task history before resubmitting.")
            else toolError("The requested data is unavailable")
        } else toolError(e.reason ?: "Tool request failed")
    } catch (e: Exception) {
        logger.error("MCP tool {} failed", name, e)
        if (name == "submit_task") toolError("Command outcome is unknown. Check Task history before resubmitting.")
        else toolError("The requested data is unavailable")
    }

    private fun toolResult(value: Any, request: HttpServletRequest): Map<String, Any> {
        val filtered = filterLegacyCoordinates(mapper.valueToTree<JsonNode>(value), mapper)
        val result = mutableMapOf<String, Any>("content" to listOf(text(mapper.writeValueAsString(filtered))))
        if ((request.getHeader("MCP-Protocol-Version") ?: versions.last()) != versions.last()) {
            result["structuredContent"] = filtered
        }
        return result
    }

    private fun toolError(message: String) = mapOf("isError" to true, "content" to listOf(text(message)))

    private fun text(message: String) = mapOf("type" to "text", "text" to message)

    private fun rpcError(status: Int, id: JsonNode?, code: Int, message: String): ResponseEntity<*> =
        ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(
            mapOf("jsonrpc" to "2.0", "id" to (id ?: mapper.nullNode()), "error" to mapOf("code" to code, "message" to message))
        )

    private fun loopback(request: HttpServletRequest) = request.remoteAddr in localAddresses &&
        request.serverName.lowercase().trim('[', ']') in (localAddresses + "localhost")

    /** The command token unlocks submit_task, over HTTPS or loopback only. The MCP token never does. */
    private fun commandToken(request: HttpServletRequest): Boolean {
        val header = request.getHeader(HttpHeaders.AUTHORIZATION).orEmpty()
        return header.startsWith("Bearer ") && (request.isSecure || loopback(request)) &&
            tools.isCommandToken(header.removePrefix("Bearer "))
    }

    private fun accessError(request: HttpServletRequest, commander: Boolean): ResponseEntity<*>? {
        // This endpoint accepts native MCP clients only, so every browser origin is disallowed.
        if (request.getHeader(HttpHeaders.ORIGIN) != null) return ResponseEntity.status(403).build<Void>()
        if (!allowRemote && !loopback(request) && (!request.isSecure || token.isEmpty())) return ResponseEntity.status(403).build<Void>()
        if (token.isNotEmpty()) {
            if (token.length < 32) return ResponseEntity.status(503).build<Void>()
            val expected = "Bearer $token".toByteArray(Charsets.UTF_8)
            val supplied = request.getHeader(HttpHeaders.AUTHORIZATION).orEmpty().toByteArray(Charsets.UTF_8)
            if (!MessageDigest.isEqual(expected, supplied) && !commander) {
                return ResponseEntity.status(401).header(HttpHeaders.WWW_AUTHENTICATE, "Bearer").build<Void>()
            }
        }
        val version = request.getHeader("MCP-Protocol-Version")
        if (version != null && version !in versions) return rpcError(400, null, -32600, "Unsupported MCP protocol version")
        return null
    }
}
