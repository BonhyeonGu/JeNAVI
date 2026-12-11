package jenavi

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest

class InitGuardTest {
    private fun request(remote: String = "127.0.0.1", host: String = "localhost", fetchSite: String? = null) =
        MockHttpServletRequest().apply {
            remoteAddr = remote
            serverName = host
            fetchSite?.let { addHeader("Sec-Fetch-Site", it) }
        }

    @Test
    fun `full reset only from the host itself`() {
        assertTrue(isHostOnlyRequest(request()))
        assertTrue(isHostOnlyRequest(request(fetchSite = "same-origin")))
        assertFalse(isHostOnlyRequest(request(remote = "172.18.0.1")))
        assertFalse(isHostOnlyRequest(request(host = "rebind.example")))
        assertFalse(isHostOnlyRequest(request(fetchSite = "cross-site")))
    }
}
