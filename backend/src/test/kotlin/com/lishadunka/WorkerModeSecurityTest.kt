package com.lishadunka

import com.lishadunka.support.IntegrationTest
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import kotlin.test.Test

/** A media-worker deployment (`lisha.runtime.serve-api=false`) answers health probes and nothing else. */
@TestPropertySource(properties = ["lisha.runtime.serve-api=false"])
class WorkerModeSecurityTest : IntegrationTest() {

    @Test
    fun `worker mode serves health only, even to authenticated callers`() {
        mockMvc.get("/actuator/health").andExpect { status { isOk() } }
        mockMvc.get("/api/v1/me") { with(asUser(newUser())) }.andExpect { status { isForbidden() } }
        mockMvc.post("/api/v1/artists") { with(asUser(newUser())) }.andExpect { status { isForbidden() } }
        mockMvc.get("/api/v1/releases/00000000-0000-0000-0000-000000000000").andExpect { status { isForbidden() } }
    }
}
