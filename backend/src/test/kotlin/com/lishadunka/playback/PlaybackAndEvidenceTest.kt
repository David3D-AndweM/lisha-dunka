package com.lishadunka.playback

import com.lishadunka.catalogue.CatalogueService
import com.lishadunka.identity.GrantService
import com.lishadunka.identity.Role
import com.lishadunka.monetization.StreamQuality
import com.lishadunka.shared.DomainException
import com.lishadunka.shared.ErrorCode
import com.lishadunka.streamintegrity.QualificationPolicy
import com.lishadunka.streamintegrity.StreamIntegrityService
import com.lishadunka.support.CatalogueFixtures
import com.lishadunka.support.IntegrationTest
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.post
import tools.jackson.databind.json.JsonMapper
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** EV-04 (playback denial paths) and EV-05 (evidence idempotency) through the HTTP API. */
class PlaybackAndEvidenceTest : IntegrationTest() {

    @Autowired lateinit var fixtures: CatalogueFixtures
    @Autowired lateinit var catalogue: CatalogueService
    @Autowired lateinit var integrity: StreamIntegrityService
    @Autowired lateinit var grants: GrantService
    @Autowired lateinit var signer: PlaybackGrantSigner
    private val json = JsonMapper.builder().build()

    private fun publishedTrack(territories: Set<String> = setOf("ZM")) =
        fixtures.publishedTrack(actorOf(newUser()), fixtures.reviewer(actorOf(newUser(strongAuth = true))), territories)

    private fun entitle(user: TestUser, quality: StreamQuality = StreamQuality.HIGH, validTo: Instant = Instant.now().plusSeconds(3600)) {
        jdbc.sql("insert into monetization.entitlements (id, account_id, plan_code, max_quality, valid_from, valid_to, source_ref) values (:id, :a, 'PREMIUM', :q, :from, :to, :ref)")
            .param("id", UUID.randomUUID()).param("a", actorOf(user).accountId).param("q", quality.name)
            .param("from", Timestamp.from(Instant.now().minusSeconds(60))).param("to", Timestamp.from(validTo)).param("ref", "test-${UUID.randomUUID()}")
            .update()
    }

    private fun startPlayback(
        user: TestUser, recordingId: UUID, key: String = "play-${UUID.randomUUID()}", country: String? = "ZM", quality: String = "HIGH",
        edgeSecret: String? = EDGE_SECRET,
    ) =
        mockMvc.post("/api/v1/playback-sessions") {
            with(asUser(user)); contentType = MediaType.APPLICATION_JSON
            header("Idempotency-Key", key)
            country?.let { header("X-Lisha-Viewer-Country", it) }
            edgeSecret?.let { header("X-Lisha-Edge-Secret", it) }
            content = """{"recordingId":"$recordingId","requestedQuality":"$quality"}"""
        }

    private fun sessionIdFrom(body: String): UUID = UUID.fromString(json.readTree(body).get("playbackSessionId").asString())

    @Test
    fun `entitled listener receives a short-lived signed grant, never a storage URL`() {
        val track = publishedTrack()
        val listener = newUser()
        entitle(listener)

        val body = startPlayback(listener, track.recordingId).andExpect { status { isCreated() } }.andReturn().response.contentAsString
        val tree = json.readTree(body)
        val claims = assertNotNull(signer.verify(tree.get("playbackGrant").asString(), Instant.now()))

        assertEquals(track.recordingId, claims.recordingId)
        assertTrue(tree.get("mediaUrl").asString().startsWith("https://cdn.test.invalid/g/${tree.get("playbackGrant").asString()}/recordings/${track.recordingId}/"))
        assertEquals(null, signer.verify(tree.get("playbackGrant").asString(), Instant.now().plusSeconds(3600)), "grant must expire")
        assertEquals(null, signer.verify(tree.get("playbackGrant").asString().dropLast(2) + "xx", Instant.now()), "tampered grant rejected")
    }

    @Test
    fun `playback is denied for expired entitlement, other territory, taken-down release and missing edge country (EV-04)`() {
        val track = publishedTrack()
        val noPlan = newUser()
        startPlayback(noPlan, track.recordingId).andExpect { status { isPaymentRequired() }; jsonPath("$.code") { value("ENTITLEMENT_REQUIRED") } }

        val listener = newUser()
        entitle(listener)
        startPlayback(listener, track.recordingId, country = "NA").andExpect { status { isForbidden() }; jsonPath("$.code") { value("NOT_AVAILABLE_IN_TERRITORY") } }
        startPlayback(listener, track.recordingId, country = null).andExpect { status { isForbidden() } }
        // A client calling the API directly cannot claim a territory: without the edge secret it is ignored.
        startPlayback(listener, track.recordingId, edgeSecret = null).andExpect { status { isForbidden() }; jsonPath("$.code") { value("NOT_AVAILABLE_IN_TERRITORY") } }
        startPlayback(listener, track.recordingId, edgeSecret = "forged-forged-forged-forged-forged-x").andExpect { status { isForbidden() } }

        catalogue.takeDown(fixtures.reviewer(actorOf(newUser(strongAuth = true))), track.releaseId, "rights holder complaint")
        startPlayback(listener, track.recordingId).andExpect { status { isForbidden() }; jsonPath("$.code") { value("NOT_PLAYABLE") } }
        startPlayback(listener, UUID.randomUUID()).andExpect { status { isForbidden() }; jsonPath("$.code") { value("NOT_PLAYABLE") } }
    }

    @Test
    fun `requested quality is capped by entitlement and the idempotency key replays the same session`() {
        val track = publishedTrack()
        val listener = newUser()
        entitle(listener, StreamQuality.LOW)
        val key = "play-${UUID.randomUUID()}"

        val first = startPlayback(listener, track.recordingId, key).andExpect { jsonPath("$.quality") { value("LOW") } }.andReturn().response.contentAsString
        val retry = startPlayback(listener, track.recordingId, key).andReturn().response.contentAsString
        assertEquals(sessionIdFrom(first), sessionIdFrom(retry))
        startPlayback(listener, track.recordingId, key, quality = "STANDARD").andExpect { status { isConflict() }; jsonPath("$.code") { value("IDEMPOTENCY_KEY_REUSED") } }
    }

    @Test
    fun `replayed evidence is applied once and conflicting reuse is rejected (EV-05)`() {
        val track = publishedTrack()
        val listener = newUser()
        entitle(listener)
        val sessionId = sessionIdFrom(startPlayback(listener, track.recordingId).andReturn().response.contentAsString)
        val batch = """{"events":[{"eventKey":"e1","kind":"START","positionMs":0},{"eventKey":"e2","kind":"PROGRESS","positionMs":1000}]}"""

        mockMvc.post("/api/v1/playback-sessions/$sessionId/evidence") { with(asUser(listener)); contentType = MediaType.APPLICATION_JSON; content = batch }
            .andExpect { status { isAccepted() }; jsonPath("$.results[0]") { value("ACCEPTED") } }
        mockMvc.post("/api/v1/playback-sessions/$sessionId/evidence") { with(asUser(listener)); contentType = MediaType.APPLICATION_JSON; content = batch }
            .andExpect { status { isAccepted() }; jsonPath("$.results[0]") { value("DUPLICATE") }; jsonPath("$.results[1]") { value("DUPLICATE") } }
        mockMvc.post("/api/v1/playback-sessions/$sessionId/evidence") {
            with(asUser(listener)); contentType = MediaType.APPLICATION_JSON
            content = """{"events":[{"eventKey":"e2","kind":"PROGRESS","positionMs":170000}]}"""
        }.andExpect { status { isConflict() }; jsonPath("$.code") { value("IDEMPOTENCY_KEY_REUSED") } }

        assertEquals(2, jdbc.sql("select count(*) from stream_integrity.evidence where session_id = :s").param("s", sessionId).query(Int::class.java).single())
    }

    @Test
    fun `evidence for another listener's session is forbidden`() {
        val track = publishedTrack()
        val owner = newUser()
        entitle(owner)
        val sessionId = sessionIdFrom(startPlayback(owner, track.recordingId).andReturn().response.contentAsString)

        mockMvc.post("/api/v1/playback-sessions/$sessionId/evidence") {
            with(asUser(newUser())); contentType = MediaType.APPLICATION_JSON
            content = """{"events":[{"eventKey":"x","kind":"START","positionMs":0}]}"""
        }.andExpect { status { isForbidden() } }
    }

    @Test
    fun `qualification requires an approved policy and yields one decision per session`() {
        val track = publishedTrack()
        val listener = newUser()
        entitle(listener)
        val sessionId = sessionIdFrom(startPlayback(listener, track.recordingId).andReturn().response.contentAsString)
        // Backdate the session so 31s of server-observed time has elapsed before the progress event.
        jdbc.sql("update playback.sessions set created_at = now() - interval '40 seconds' where id = :id").param("id", sessionId).update()
        mockMvc.post("/api/v1/playback-sessions/$sessionId/evidence") {
            with(asUser(listener)); contentType = MediaType.APPLICATION_JSON
            content = """{"events":[{"eventKey":"s","kind":"START","positionMs":0},{"eventKey":"p","kind":"PROGRESS","positionMs":31000}]}"""
        }.andExpect { status { isAccepted() } }

        val integrityOwner = actorOf(newUser(strongAuth = true))
        grants.grantPlatformRoleBySystem(integrityOwner.accountId, Role.INTEGRITY_OWNER, "test fixture")
        val version = "policy-${UUID.randomUUID()}"
        integrity.approvePolicy(integrityOwner, QualificationPolicy(version, 30_000, 2_000), Instant.now().minusSeconds(3600))

        val first = integrity.evaluate(sessionId)
        val again = integrity.evaluate(sessionId)
        assertTrue(first.qualified)
        assertEquals(first, again)
        assertEquals(1, integrity.qualifiedCount(track.recordingId))
    }

    @Test
    fun `stream policy approval requires the integrity role`() {
        val ex = assertFailsWith<DomainException> {
            integrity.approvePolicy(actorOf(newUser(strongAuth = true)), QualificationPolicy("nope-${UUID.randomUUID()}", 1, 0), Instant.now())
        }
        assertEquals(ErrorCode.FORBIDDEN, ex.code)
    }
}

private const val EDGE_SECRET = "test-only-edge-secret-0123456789abcdef"
