package com.lishadunka.catalogue

import com.lishadunka.identity.GrantService
import com.lishadunka.identity.ResourceRef
import com.lishadunka.identity.Role
import com.lishadunka.rights.RightsProposal
import com.lishadunka.rights.RightsService
import com.lishadunka.rights.RightsSnapshotStatus
import com.lishadunka.rights.SplitShare
import com.lishadunka.support.CatalogueFixtures
import com.lishadunka.support.IntegrationTest
import org.hamcrest.Matchers.hasSize
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.time.LocalDate
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Read models and transitions the artist portal depends on. Every read is scoped by an active artist grant (INV-01):
 * another artist's data is indistinguishable from data that does not exist, and the denial is audited (EV-01).
 */
class ArtistStudioTest : IntegrationTest() {

    @Autowired lateinit var fixtures: CatalogueFixtures
    @Autowired lateinit var catalogue: CatalogueService
    @Autowired lateinit var grants: GrantService
    @Autowired lateinit var rights: RightsService

    /** (resource type, resource id) of each denial, oldest first. */
    private fun deniedTargetsFor(user: TestUser): List<Pair<String, String>> =
        jdbc.sql("select resource_type, resource_id from platform.audit_events where actor_id = :id and outcome = 'DENIED' order by occurred_at, id")
            .param("id", actorOf(user).accountId).query { rs, _ -> rs.getString(1) to rs.getString(2) }.list()

    private fun deniedAuditsFor(user: TestUser) =
        jdbc.sql("select count(*) from platform.audit_events where actor_id = :id and outcome = 'DENIED'")
            .param("id", actorOf(user).accountId).query(Int::class.java).single()

    @Test
    fun `my artists lists only artists I hold an active grant on, with what each grant allows`() {
        val owner = newUser()
        val ownerActor = actorOf(owner)
        val mine = catalogue.createArtist(ownerActor, "Mine")
        val editor = newUser()
        catalogue.addArtistMember(ownerActor, mine, actorOf(editor).accountId, Role.ARTIST_EDITOR)
        catalogue.createArtist(actorOf(newUser()), "Someone else")

        mockMvc.get("/api/v1/me/artists") { with(asUser(owner)) }.andExpect {
            status { isOk() }
            jsonPath("$", hasSize<Any>(1))
            jsonPath("$[0].artistId") { value(mine.toString()) }
            jsonPath("$[0].name") { value("Mine") }
            jsonPath("$[0].roles[0]") { value("ARTIST_OWNER") }
            jsonPath("$[0].canViewEarnings") { value(true) }
            jsonPath("$[0].canManageMembers") { value(true) }
        }
        mockMvc.get("/api/v1/me/artists") { with(asUser(editor)) }.andExpect {
            jsonPath("$[0].roles[0]") { value("ARTIST_EDITOR") }
            jsonPath("$[0].canEditCatalogue") { value(true) }
            jsonPath("$[0].canViewEarnings") { value(false) }
        }
        mockMvc.get("/api/v1/me/artists") { with(asUser(newUser())) }.andExpect { jsonPath("$", hasSize<Any>(0)) }
    }

    @Test
    fun `revoked grants no longer list the artist`() {
        val owner = newUser()
        val artistId = catalogue.createArtist(actorOf(owner), "Revoked")
        jdbc.sql("update identity.resource_grants set revoked_at = now() where resource_id = :id").param("id", artistId).update()
        mockMvc.get("/api/v1/me/artists") { with(asUser(owner)) }.andExpect { jsonPath("$", hasSize<Any>(0)) }
    }

    @Test
    fun `members see every release of their artist, newest first, page by page`() {
        val owner = newUser()
        val ownerActor = actorOf(owner)
        val artistId = catalogue.createArtist(ownerActor, "Prolific")
        val ids = (1..3).map { catalogue.createDraft(ownerActor, NewRelease(artistId, "Release $it", ReleaseType.SINGLE, setOf("ZM"), null, null)) }

        val first = mockMvc.get("/api/v1/artists/$artistId/releases?limit=2") { with(asUser(owner)) }.andExpect {
            status { isOk() }
            jsonPath("$.items", hasSize<Any>(2))
            jsonPath("$.items[0].id") { value(ids[2].toString()) }
            jsonPath("$.items[0].status") { value("DRAFT") }
            jsonPath("$.items[0].recordingCount") { value(0) }
            jsonPath("$.nextCursor") { value(ids[1].toString()) }
        }.andReturn()
        assertEquals(200, first.response.status)

        mockMvc.get("/api/v1/artists/$artistId/releases?limit=2&after=${ids[1]}") { with(asUser(owner)) }.andExpect {
            jsonPath("$.items", hasSize<Any>(1))
            jsonPath("$.items[0].id") { value(ids[0].toString()) }
            jsonPath("$.nextCursor") { doesNotExist() }
        }
        mockMvc.get("/api/v1/artists/$artistId/releases?limit=500") { with(asUser(owner)) }.andExpect { status { isBadRequest() } }
    }

    @Test
    fun `another artist's release list is forbidden and audited (EV-01)`() {
        val artistId = catalogue.createArtist(actorOf(newUser()), "Private")
        val outsider = newUser()
        mockMvc.get("/api/v1/artists/$artistId/releases") { with(asUser(outsider)) }.andExpect { status { isForbidden() } }
        mockMvc.get("/api/v1/artists/${UUID.randomUUID()}/releases") { with(asUser(outsider)) }.andExpect { status { isForbidden() } }
        assertEquals(2, deniedAuditsFor(outsider))
        assertEquals(listOf("ARTIST" to artistId.toString()), deniedTargetsFor(outsider).take(1), "the audit names what was targeted, not the platform")
    }

    @Test
    fun `the editor view explains which gates are still open`() {
        val owner = newUser()
        val ownerActor = actorOf(owner)
        val artistId = catalogue.createArtist(ownerActor, "Gated")
        val releaseId = catalogue.createDraft(ownerActor, NewRelease(artistId, "Unfinished", ReleaseType.SINGLE, emptySet(), null, null))

        mockMvc.get("/api/v1/releases/$releaseId/draft") { with(asUser(owner)) }.andExpect {
            status { isOk() }
            jsonPath("$.release.title") { value("Unfinished") }
            jsonPath("$.submissionGateFailures", hasSize<Any>(3))
            jsonPath("$.reviewNote") { doesNotExist() }
        }
    }

    @Test
    fun `a rejected release shows the reviewer's reason and can be reopened as a draft by its editor only`() {
        val owner = newUser()
        val ownerActor = actorOf(owner)
        val reviewer = fixtures.reviewer(actorOf(newUser(strongAuth = true)))
        val (_, releaseId, _) = fixtures.draftWithValidatedTrack(ownerActor)
        catalogue.submitForReview(ownerActor, releaseId)
        catalogue.reject(reviewer, releaseId, "Artwork contains a third-party logo")

        mockMvc.get("/api/v1/releases/$releaseId/draft") { with(asUser(owner)) }.andExpect {
            jsonPath("$.release.status") { value("REJECTED") }
            jsonPath("$.reviewNote.reason") { value("Artwork contains a third-party logo") }
            jsonPath("$.reviewNote.status") { value("REJECTED") }
        }

        val outsider = newUser()
        mockMvc.post("/api/v1/releases/$releaseId/reopen") { with(asUser(outsider)) }.andExpect { status { isForbidden() } }
        assertEquals(1, deniedAuditsFor(outsider))

        mockMvc.post("/api/v1/releases/$releaseId/reopen") { with(asUser(owner)) }.andExpect {
            status { isOk() }
            jsonPath("$.status") { value("DRAFT") }
        }
        // Reopening is not idempotent-by-accident: a draft cannot be "reopened" again.
        mockMvc.post("/api/v1/releases/$releaseId/reopen") { with(asUser(owner)) }.andExpect { status { isConflict() } }
    }

    @Test
    fun `editors read the live rights statements of their recordings, with party names and review reasons`() {
        val owner = newUser()
        val ownerActor = actorOf(owner)
        val (_, _, recordingId) = fixtures.draftWithValidatedTrack(ownerActor)
        val me = rights.createParty(ownerActor, "Mwila Banda", linkToSelf = true)
        val featured = rights.createParty(ownerActor, "Featured Artist", linkToSelf = false)
        val snapshot = rights.propose(
            ownerActor, recordingId,
            RightsProposal(setOf("ZM"), LocalDate.of(2026, 1, 1), null, "contract-2026-001", listOf(SplitShare(me, 7_000), SplitShare(featured, 3_000))),
        )
        rights.decide(fixtures.reviewer(actorOf(newUser(strongAuth = true))), snapshot, RightsSnapshotStatus.DISPUTED, "Second claimant filed")

        mockMvc.get("/api/v1/recordings/$recordingId/rights") { with(asUser(owner)) }.andExpect {
            status { isOk() }
            jsonPath("$", hasSize<Any>(1))
            jsonPath("$[0].status") { value("DISPUTED") }
            jsonPath("$[0].reviewReason") { value("Second claimant filed") }
            jsonPath("$[0].evidenceRef") { value("contract-2026-001") }
            jsonPath("$[0].splits", hasSize<Any>(2))
            jsonPath("$[0].splits[0].displayName") { value("Mwila Banda") }
            jsonPath("$[0].splits[0].basisPoints") { value(7000) }
        }

        val outsider = newUser()
        mockMvc.get("/api/v1/recordings/$recordingId/rights") { with(asUser(outsider)) }.andExpect { status { isForbidden() } }
        mockMvc.get("/api/v1/recordings/${UUID.randomUUID()}/rights") { with(asUser(outsider)) }.andExpect { status { isForbidden() } }
        assertEquals(2, deniedAuditsFor(outsider))
        assertEquals("RECORDING" to recordingId.toString(), deniedTargetsFor(outsider).first())
    }

    @Test
    fun `I see the rights parties I created or that are linked to me, and nobody else's`() {
        val owner = newUser()
        val ownerActor = actorOf(owner)
        rights.createParty(ownerActor, "Me", linkToSelf = true)
        rights.createParty(ownerActor, "Producer", linkToSelf = false)
        rights.createParty(actorOf(newUser()), "Stranger", linkToSelf = true)

        mockMvc.get("/api/v1/rights-parties") { with(asUser(owner)) }.andExpect {
            status { isOk() }
            jsonPath("$", hasSize<Any>(2))
            jsonPath("$[0].displayName") { value("Me") }
            jsonPath("$[0].linkedToMe") { value(true) }
            jsonPath("$[1].displayName") { value("Producer") }
            jsonPath("$[1].linkedToMe") { value(false) }
        }
    }

    @Test
    fun `a manager granted by the owner reaches the catalogue, and once revoked every read is denied`() {
        val owner = newUser()
        val ownerActor = actorOf(owner)
        val (artistId, releaseId, recordingId) = fixtures.draftWithValidatedTrack(ownerActor)
        val manager = newUser()
        val grantId = grants.grant(ownerActor, actorOf(manager).accountId, ResourceRef.artist(artistId), Role.ARTIST_MANAGER)

        mockMvc.get("/api/v1/artists/$artistId/releases") { with(asUser(manager)) }.andExpect { status { isOk() } }
        jdbc.sql("update identity.resource_grants set revoked_at = now() where id = :id").param("id", grantId).update()

        mockMvc.get("/api/v1/artists/$artistId/releases") { with(asUser(manager)) }.andExpect { status { isForbidden() } }
        mockMvc.get("/api/v1/releases/$releaseId/draft") { with(asUser(manager)) }.andExpect { status { isForbidden() } }
        mockMvc.get("/api/v1/recordings/$recordingId/rights") { with(asUser(manager)) }.andExpect { status { isForbidden() } }
        mockMvc.get("/api/v1/releases/$releaseId/media-status") { with(asUser(manager)) }.andExpect { status { isForbidden() } }
    }
}
