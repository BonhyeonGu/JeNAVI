package jenavi

import jenavi.sta.StaObservationService
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.mock.mockito.MockBean

@SpringBootTest
@MockBean(WebController::class, StaObservationService::class)
class ApplicationTests {

	@Test
	fun contextLoads() {
	}

}
