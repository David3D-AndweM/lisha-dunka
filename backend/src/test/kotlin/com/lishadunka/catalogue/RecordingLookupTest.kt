package com.lishadunka.catalogue

import com.lishadunka.support.CatalogueFixtures
import com.lishadunka.support.IntegrationTest
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.web.servlet.get
import java.util.UUID
import kotlin.test.Test

/** Public batch lookup used by clients to render playlists and liked tracks. */
class RecordingLookupTest : IntegrationTest() {

    @Autowired lateinit var fixtures: CatalogueFixtures

    @Test
    fun `returns published recordings in request order and omits drafts and unknown ids`() {
        val reviewer = fixtures.reviewer(actorOf(newUser(strongAuth = true)))
        val a = fixtures.publishedTrack(actorOf(newUser()), reviewer)
        val b = fixtures.publishedTrack(actorOf(newUser()), reviewer)
        val draft = fixtures.draftWithValidatedTrack(actorOf(newUser())).third

        mockMvc.get("/api/v1/recordings") { param("ids", "${b.recordingId},${draft},${UUID.randomUUID()},${a.recordingId}") }.andExpect {
            status { isOk() }
            jsonPath("$.length()") { value(2) }
            jsonPath("$[0].id") { value(b.recordingId.toString()) }
            jsonPath("$[1].id") { value(a.recordingId.toString()) }
            jsonPath("$[0].artistName") { exists() }
        }
    }

    @Test
    fun `lookups are bounded`() {
        val ids = (1..101).joinToString(",") { UUID.randomUUID().toString() }
        mockMvc.get("/api/v1/recordings") { param("ids", ids) }.andExpect { status { isBadRequest() } }
    }
}
