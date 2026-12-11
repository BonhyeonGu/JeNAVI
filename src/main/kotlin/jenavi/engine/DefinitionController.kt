package jenavi.engine

import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.CrossOrigin
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/** FROST에서 센서 정의를 읽어 온톨로지에 적재한다. */
@RestController
@RequestMapping("/definitions")
@CrossOrigin(origins = ["*"])
class DefinitionController(private val loader: DefinitionLoader) {

    @GetMapping("/load")
    fun load(@RequestParam source: String): ResponseEntity<String> {
        if (source != "real") {
            return ResponseEntity.badRequest().body("source must be real")
        }
        val n = loader.loadReal()
        return ResponseEntity.ok("정의 로드 완료: source=$source, Thing ${n}개 적재")
    }
}
