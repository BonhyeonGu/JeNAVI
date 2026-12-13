package jenavi.sta

import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.io.IOException

private val sourceIri = Regex("${Regex.escape(FROST_CANONICAL_BASE)}/([A-Za-z]+)\\(([0-9]+)\\)")

@RestController
class StaRoomReadingsController(private val observations: StaObservationService) {
    @GetMapping("/api/city/sensors")
    fun sensors(@RequestParam(required = false) room: String?): StaRoomReadings = observations.roomReadings(room)

    @GetMapping("/api/sta2/status")
    fun status(): StaCollectionStatus = observations.apiStatus()

    @GetMapping("/api/sta2/source", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun source(@RequestParam("uri", required = false) uri: String?): ResponseEntity<Any> {
        val match = uri?.let(sourceIri::matchEntire)
        val collection = StaSourceCollection.values().firstOrNull { it.name == match?.groupValues?.get(1) }
        val id = match?.groupValues?.get(2)?.toLongOrNull()
        if (collection == null || id == null) {
            return sourceError(HttpStatus.BAD_REQUEST, "Expected a canonical FROST entity IRI")
        }
        return try {
            val json = observations.sourceEntity(collection, id)
                ?: return sourceError(HttpStatus.NOT_FOUND, "FROST returned HTTP 404")
            ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(json)
        } catch (failure: StaSourceHttpException) {
            sourceError(HttpStatus.BAD_GATEWAY, "FROST returned HTTP ${failure.status}")
        } catch (_: StaAuthenticationException) {
            sourceError(HttpStatus.SERVICE_UNAVAILABLE, "STA source is not configured")
        } catch (_: IOException) {
            sourceError(HttpStatus.BAD_GATEWAY, "Could not read the FROST entity")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            sourceError(HttpStatus.BAD_GATEWAY, "Could not read the FROST entity")
        }
    }

    private fun sourceError(status: HttpStatus, message: String): ResponseEntity<Any> =
        ResponseEntity.status(status).body(mapOf("message" to message))

    @PostMapping("/api/sta2/start", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun start(): StaCollectionStatus = observations.enable()

    @PostMapping("/api/sta2/stop", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun stop(): StaCollectionStatus = observations.disable()
}
