package jenavi.sta

import org.springframework.http.MediaType
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
class StaRoomReadingsController(private val observations: StaObservationService) {
    @GetMapping("/api/city/sensors")
    fun sensors(@RequestParam(required = false) room: String?): StaRoomReadings = observations.roomReadings(room)

    @GetMapping("/api/sta2/status")
    fun status(): StaCollectionStatus = observations.apiStatus()

    @PostMapping("/api/sta2/start", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun start(): StaCollectionStatus = observations.enable()

    @PostMapping("/api/sta2/stop", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun stop(): StaCollectionStatus = observations.disable()
}
