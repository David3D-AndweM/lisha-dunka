package com.lishadunka.media

import com.lishadunka.catalogue.CatalogueService
import com.lishadunka.catalogue.NewRecording
import com.lishadunka.catalogue.NewRelease
import com.lishadunka.catalogue.ReleaseType
import com.lishadunka.support.IntegrationTest
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.not
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.web.servlet.get
import java.util.UUID
import kotlin.test.Test

/** TDS §9.1 step 6: failures surface as actionable, artist-safe messages; scanner internals stay private. */
class MediaStatusViewTest : IntegrationTest() {

    @Autowired lateinit var catalogue: CatalogueService

    private fun session(purpose: String, recordingId: UUID?, releaseId: UUID?): UUID {
        val id = UUID.randomUUID()
        jdbc.sql(
            """insert into media.upload_sessions (id, purpose, recording_id, release_id, account_id, object_key, declared_content_type,
                   declared_size_bytes, declared_sha256, status, expires_at)
               values (:id, :p, :rec, :rel, :id, :k, 'audio/wav', 1, :sha, 'UPLOADED', now())""",
        ).param("id", id).param("p", purpose).param("rec", recordingId).param("rel", releaseId).param("k", "t/$id").param("sha", "0".repeat(64)).update()
        return id
    }

    private fun asset(recordingId: UUID, status: String, reason: String?, ageSeconds: Int) {
        val s = session("RECORDING_AUDIO", recordingId, null)
        jdbc.sql(
            """insert into media.assets (id, recording_id, upload_session_id, source_key, sha256, size_bytes, status, rejection_reason, created_at)
               values (:id, :r, :s, :k, :sha, 1, :st, :reason, now() - make_interval(secs => :age))""",
        ).param("id", UUID.randomUUID()).param("r", recordingId).param("s", s).param("k", "t/$s").param("sha", "0".repeat(64))
            .param("st", status).param("reason", reason).param("age", ageSeconds).update()
    }

    @Test
    fun `the latest upload per recording and for the artwork is reported, without scanner signatures`() {
        val owner = newUser()
        val actor = actorOf(owner)
        val artistId = catalogue.createArtist(actor, "Uploader")
        val releaseId = catalogue.createDraft(actor, NewRelease(artistId, "EP", ReleaseType.EP, setOf("ZM"), null, null))
        val infected = catalogue.addRecording(actor, releaseId, NewRecording(1, "One", null))
        val retried = catalogue.addRecording(actor, releaseId, NewRecording(2, "Two", null))
        val untouched = catalogue.addRecording(actor, releaseId, NewRecording(3, "Three", null))

        asset(infected, "REJECTED", "malware detected (Eicar-Test-Signature)", ageSeconds = 10)
        asset(retried, "REJECTED", "file is not a supported audio format", ageSeconds = 60)
        asset(retried, "QUARANTINED", null, ageSeconds = 5)
        val artSession = session("RELEASE_ARTWORK", null, releaseId)
        jdbc.sql(
            """insert into media.artwork (id, release_id, upload_session_id, source_key, sha256, size_bytes, status, rejection_reason)
               values (:id, :r, :s, 'k', :sha, 1, 'REJECTED', 'artwork must be square')""",
        ).param("id", UUID.randomUUID()).param("r", releaseId).param("s", artSession).param("sha", "0".repeat(64)).update()

        mockMvc.get("/api/v1/releases/$releaseId/media-status") { with(asUser(owner)) }.andExpect {
            status { isOk() }
            jsonPath("$.recordings[?(@.recordingId == '$infected')].latest.state") { value("REJECTED") }
            jsonPath("$.recordings[?(@.recordingId == '$infected')].latest.message") { value("The file failed the security scan.") }
            jsonPath("$.recordings[?(@.recordingId == '$retried')].latest.state") { value("PROCESSING") }
            jsonPath("$.recordings[?(@.recordingId == '$untouched')].latest") { value(org.hamcrest.Matchers.contains(org.hamcrest.Matchers.nullValue())) }
            jsonPath("$.artwork.state") { value("REJECTED") }
            jsonPath("$.artwork.message") { value("Artwork must be square.") }
            content { string(not(containsString("Eicar"))) }
        }

        mockMvc.get("/api/v1/releases/$releaseId/media-status") { with(asUser(newUser())) }.andExpect { status { isForbidden() } }
    }
}
