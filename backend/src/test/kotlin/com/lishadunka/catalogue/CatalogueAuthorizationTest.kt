package com.lishadunka.catalogue

import com.lishadunka.support.CatalogueFixtures
import com.lishadunka.support.IntegrationTest
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals

/** EV-01, EV-02 and EV-13 exercised through the public HTTP API. */
class CatalogueAuthorizationTest : IntegrationTest() {

    @Autowired lateinit var fixtures: CatalogueFixtures
    @Autowired lateinit var releases: ReleaseRepository
    @Autowired lateinit var catalogue: CatalogueService

    private fun deniedAuditsFor(actorId: UUID) =
        jdbc.sql("select count(*) from platform.audit_events where actor_id = :id and outcome = 'DENIED'")
            .param("id", actorId).query(Int::class.java).single()

    @Test
    fun `artist A cannot edit, submit, review or publish artist B's release (EV-01)`() {
        val artistB = newUser()
        val (_, releaseId, _) = fixtures.draftWithValidatedTrack(actorOf(artistB))
        val artistA = newUser()

        mockMvc.post("/api/v1/releases/$releaseId/recordings") {
            with(asUser(artistA)); contentType = MediaType.APPLICATION_JSON
            content = """{"trackNumber":2,"title":"Injected"}"""
        }.andExpect { status { isForbidden() }; jsonPath("$.code") { value("FORBIDDEN") } }
        mockMvc.post("/api/v1/releases/$releaseId/submit-review") { with(asUser(artistA)) }.andExpect { status { isForbidden() } }
        mockMvc.post("/api/v1/releases/$releaseId/publish") { with(asUser(artistA)) }.andExpect { status { isForbidden() } }
        mockMvc.get("/api/v1/releases/$releaseId/draft") { with(asUser(artistA)) }.andExpect { status { isForbidden() } }

        val unchanged = releases.load(releaseId)
        assertEquals(ReleaseStatus.DRAFT, unchanged.status)
        assertEquals(1, unchanged.recordings.size)
        assertEquals(4, deniedAuditsFor(actorOf(artistA).accountId), "every denied attempt is audited")
    }

    @Test
    fun `a missing release and someone else's release are indistinguishable`() {
        val outsider = newUser()
        mockMvc.post("/api/v1/releases/${UUID.randomUUID()}/submit-review") { with(asUser(outsider)) }
            .andExpect { status { isForbidden() }; jsonPath("$.code") { value("FORBIDDEN") } }
    }

    @Test
    fun `unauthenticated mutation is rejected`() {
        mockMvc.post("/api/v1/artists") { contentType = MediaType.APPLICATION_JSON; content = """{"name":"x"}""" }
            .andExpect { status { isUnauthorized() } }
    }

    @Test
    fun `a granted manager can edit but cannot add members`() {
        val owner = newUser()
        val manager = newUser()
        val managerActor = actorOf(manager)
        val (artistId, releaseId, _) = fixtures.draftWithValidatedTrack(actorOf(owner))

        mockMvc.post("/api/v1/artists/$artistId/members") {
            with(asUser(owner)); contentType = MediaType.APPLICATION_JSON
            content = """{"accountId":"${managerActor.accountId}","role":"ARTIST_MANAGER"}"""
        }.andExpect { status { isCreated() } }

        mockMvc.post("/api/v1/releases/$releaseId/submit-review") { with(asUser(manager)) }
            .andExpect { status { isOk() }; jsonPath("$.status") { value("IN_REVIEW") } }
        mockMvc.post("/api/v1/artists/$artistId/members") {
            with(asUser(manager)); contentType = MediaType.APPLICATION_JSON
            content = """{"accountId":"${UUID.randomUUID()}","role":"ARTIST_OWNER"}"""
        }.andExpect { status { isForbidden() } }
    }

    @Test
    fun `release without approved rights cannot be published (EV-02)`() {
        val owner = actorOf(newUser())
        val reviewerUser = newUser(strongAuth = true)
        fixtures.reviewer(actorOf(reviewerUser))
        val (_, releaseId, _) = fixtures.draftWithValidatedTrack(owner)
        catalogue.submitForReview(owner, releaseId)

        mockMvc.post("/api/v1/releases/$releaseId/publish") { with(asUser(reviewerUser)) }
            .andExpect { status { isConflict() }; jsonPath("$.details.gate0") { value("rights are not approved") } }

        mockMvc.post("/api/v1/releases/$releaseId/rights-decision") {
            with(asUser(reviewerUser)); contentType = MediaType.APPLICATION_JSON
            content = """{"decision":"APPROVED","reason":"split sheet and master licence verified"}"""
        }.andExpect { status { isOk() } }
        mockMvc.post("/api/v1/releases/$releaseId/publish") { with(asUser(reviewerUser)) }
            .andExpect { status { isOk() }; jsonPath("$.status") { value("PUBLISHED") } }
        mockMvc.post("/api/v1/releases/$releaseId/publish") { with(asUser(reviewerUser)) }
            .andExpect { status { isOk() }; jsonPath("$.status") { value("PUBLISHED") } }
        mockMvc.get("/api/v1/releases/$releaseId").andExpect { status { isOk() } }
    }

    @Test
    fun `draft with unvalidated media cannot be submitted`() {
        val owner = newUser()
        val ownerActor = actorOf(owner)
        val artistId = fixtures.draftWithValidatedTrack(ownerActor).first
        mockMvc.post("/api/v1/releases") {
            with(asUser(owner)); contentType = MediaType.APPLICATION_JSON
            content = """{"artistId":"$artistId","title":"EP","type":"EP","territories":["ZM"]}"""
        }.andExpect { status { isCreated() } }
        val draftId = jdbc.sql("select id from catalogue.releases where artist_id = :a and title = 'EP'").param("a", artistId).query(UUID::class.java).single()
        mockMvc.post("/api/v1/releases/$draftId/recordings") {
            with(asUser(owner)); contentType = MediaType.APPLICATION_JSON
            content = """{"trackNumber":1,"title":"Unprocessed"}"""
        }.andExpect { status { isCreated() } }

        mockMvc.post("/api/v1/releases/$draftId/submit-review") { with(asUser(owner)) }
            .andExpect { status { isConflict() }; jsonPath("$.details.gate0") { value("all recordings must have validated media") } }
        mockMvc.get("/api/v1/releases/$draftId").andExpect { status { isNotFound() } }
    }

    @Test
    fun `platform review requires MFA even with the reviewer role (EV-13)`() {
        val weakReviewer = newUser(strongAuth = false)
        fixtures.reviewer(actorOf(weakReviewer))
        val owner = actorOf(newUser())
        val (_, releaseId, _) = fixtures.draftWithValidatedTrack(owner)
        catalogue.submitForReview(owner, releaseId)

        mockMvc.post("/api/v1/releases/$releaseId/rights-decision") {
            with(asUser(weakReviewer)); contentType = MediaType.APPLICATION_JSON
            content = """{"decision":"APPROVED","reason":"looks fine"}"""
        }.andExpect { status { isForbidden() } }
        assertEquals(RightsReviewStatus.PENDING, releases.load(releaseId).rightsStatus)
    }

    @Test
    fun `invalid input is rejected with field details`() {
        mockMvc.post("/api/v1/artists") {
            with(asUser(newUser())); contentType = MediaType.APPLICATION_JSON; content = """{"name":""}"""
        }.andExpect { status { isBadRequest() }; jsonPath("$.code") { value("VALIDATION_FAILED") }; jsonPath("$.details.name") { exists() } }
    }
}
