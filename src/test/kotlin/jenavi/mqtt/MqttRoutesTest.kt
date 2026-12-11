package jenavi.mqtt

import jenavi.engine.DefinitionController
import jenavi.engine.DefinitionLoader
import jenavi.engine.WindowedReasoningEngine
import jenavi.frost.FrostClient
import jenavi.frost.MdsThingIndex
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders

class MqttRoutesTest {
    private val driver = mock(MqttObservationDriver::class.java)
    private val frost = mock(FrostClient::class.java)
    private val definitions = mock(DefinitionLoader::class.java)
    private val mvc = MockMvcBuilders.standaloneSetup(
        MqttController(
            driver, mock(MqttConsumerState::class.java), frost,
            mock(RecentObservationBuffer::class.java), mock(MdsThingIndex::class.java),
            mock(WindowedReasoningEngine::class.java), definitions,
        ),
        DefinitionController(definitions),
    ).build()

    @Test
    fun `removed experiment requests cannot start live ingestion or load live definitions`() {
        mvc.perform(get("/mqtt/start").param("target", "experiment")).andExpect(status().isBadRequest)
        mvc.perform(get("/definitions/load").param("source", "experiment")).andExpect(status().isBadRequest)
        mvc.perform(get("/definitions/load")).andExpect(status().isBadRequest)
        verifyNoInteractions(driver, frost, definitions)
    }

    @Test
    fun `default MQTT start loads live definitions`() {
        mvc.perform(get("/mqtt/start")).andExpect(status().isOk)
        verify(definitions).loadReal()
    }
}
