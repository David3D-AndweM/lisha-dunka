package com.lishadunka.royalty

import com.lishadunka.finance.LedgerService
import com.lishadunka.identity.Actor
import com.lishadunka.identity.GrantService
import com.lishadunka.identity.Role
import com.lishadunka.monetization.StreamQuality
import com.lishadunka.playback.PlaybackService
import com.lishadunka.playback.StartPlayback
import com.lishadunka.rights.RightsProposal
import com.lishadunka.rights.RightsService
import com.lishadunka.rights.RightsSnapshotStatus
import com.lishadunka.rights.SplitShare
import com.lishadunka.shared.CurrencyCode
import com.lishadunka.shared.DomainException
import com.lishadunka.shared.ErrorCode
import com.lishadunka.shared.Money
import com.lishadunka.streamintegrity.EvidenceEvent
import com.lishadunka.streamintegrity.EvidenceKind
import com.lishadunka.streamintegrity.QualificationPolicy
import com.lishadunka.streamintegrity.StreamIntegrityService
import com.lishadunka.support.CatalogueFixtures
import com.lishadunka.support.IntegrationTest
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DataAccessException
import org.springframework.test.web.servlet.get
import java.math.BigDecimal
import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Royalty pipeline end to end: rights -> qualified usage -> run -> dual-control finalization -> ledger -> statement. */
class RoyaltyRunWorkflowTest : IntegrationTest() {

    @Autowired lateinit var fixtures: CatalogueFixtures
    @Autowired lateinit var rights: RightsService
    @Autowired lateinit var playback: PlaybackService
    @Autowired lateinit var integrity: StreamIntegrityService
    @Autowired lateinit var royalty: RoyaltyRunService
    @Autowired lateinit var ledger: LedgerService
    @Autowired lateinit var grants: GrantService

    private val zmw = CurrencyCode.of("ZMW")

    private fun platformUser(vararg roles: Role): Pair<TestUser, Actor> {
        val user = newUser(strongAuth = true)
        val actor = actorOf(user)
        roles.forEach { grants.grantPlatformRoleBySystem(actor.accountId, it, "test fixture") }
        return user to actor
    }

    private fun ensureStreamPolicy() {
        if (integrity.policyAt(Instant.parse("2019-06-01T00:00:00Z")) != null) return
        val (_, owner) = platformUser(Role.INTEGRITY_OWNER)
        integrity.approvePolicy(owner, QualificationPolicy("royalty-test-stream-policy", 30_000, 2_000), Instant.parse("2019-01-01T00:00:00Z"))
    }

    private data class Catalogue(val artist: TestUser, val artistParty: UUID, val producerParty: UUID, val recordingId: UUID, val snapshotId: UUID)

    /** A published track with an approved 70/30 artist/producer split. */
    private fun trackWithApprovedRights(): Catalogue {
        val artist = newUser()
        val artistActor = actorOf(artist)
        val track = fixtures.publishedTrack(artistActor, fixtures.reviewer(actorOf(newUser(strongAuth = true))))
        val artistParty = rights.createParty(artistActor, "The Artist", linkToSelf = true)
        val producerParty = rights.createParty(artistActor, "The Producer", linkToSelf = false)
        val snapshotId = rights.propose(
            artistActor, track.recordingId,
            RightsProposal(setOf("ZM"), LocalDate.of(2019, 1, 1), null, "split-sheet-2019.pdf", listOf(SplitShare(artistParty, 7_000), SplitShare(producerParty, 3_000))),
        )
        val (_, rightsReviewer) = platformUser(Role.RIGHTS_REVIEWER)
        rights.decide(rightsReviewer, snapshotId, RightsSnapshotStatus.APPROVED, "split sheet signed by both parties")
        return Catalogue(artist, artistParty, producerParty, track.recordingId, snapshotId)
    }

    /** One qualified stream of [recordingId] attributed to [day] in Zambia. */
    private fun qualifiedStream(recordingId: UUID, day: LocalDate) {
        ensureStreamPolicy()
        val listener = actorOf(newUser())
        jdbc.sql("insert into monetization.entitlements (id, account_id, plan_code, max_quality, valid_from, valid_to, source_ref) values (:id, :a, 'PREMIUM', 'HIGH', now() - interval '1 hour', now() + interval '1 hour', :ref)")
            .param("id", UUID.randomUUID()).param("a", listener.accountId).param("ref", "test-${UUID.randomUUID()}").update()
        val grant = playback.start(listener, StartPlayback(recordingId, StreamQuality.STANDARD, null, "ZM", "play-${UUID.randomUUID()}"))
        integrity.ingest(listener, grant.playbackSessionId, listOf(EvidenceEvent("s", EvidenceKind.START, 0), EvidenceEvent("p", EvidenceKind.PROGRESS, 31_000)))
        jdbc.sql("update playback.sessions set created_at = :at where id = :id")
            .param("at", Timestamp.from(day.atTime(12, 0).toInstant(ZoneOffset.UTC))).param("id", grant.playbackSessionId).update()
        assertTrue(integrity.evaluate(grant.playbackSessionId).qualified)
    }

    private fun royaltyPolicy(rate: String): String {
        val (_, controller) = platformUser(Role.FINANCE_CONTROLLER)
        val version = "royalty-${UUID.randomUUID().toString().take(8)}"
        royalty.approvePolicy(controller, version, BigDecimal(rate))
        return version
    }

    @Autowired lateinit var revenueFixtures: com.lishadunka.support.RevenueFixtures

    /** Funds a run from a real reconciled revenue close for [day]. */
    private fun request(day: LocalDate, policy: String, net: Long) = RunRequest(policy, revenueFixtures.closedRevenue(day, net).id)

    private fun payable(partyId: UUID) = ledger.balance(
        ledger.openOrGet("ARTIST_PAYABLE:$partyId:ZMW", "probe", com.lishadunka.finance.AccountType.LIABILITY, zmw).id,
    )

    @Test
    fun `finalized run posts a balanced accrual and payees see their statement`() {
        val day = LocalDate.of(2024, 3, 1)
        val catalogue = trackWithApprovedRights()
        repeat(2) { qualifiedStream(catalogue.recordingId, day) }
        val policy = royaltyPolicy("0.5")
        val (_, operator) = platformUser(Role.FINANCE_OPERATOR)
        val (_, controller) = platformUser(Role.FINANCE_CONTROLLER)

        val run = royalty.calculate(operator, request(day, policy, 1_000_000))
        assertEquals(500_000, run.poolMinor)
        val finalized = royalty.approve(controller, run.id, "revenue reconciled to provider settlement report")

        assertEquals(RunStatus.FINALIZED, finalized.status)
        val journal = ledger.journal(assertNotNull(finalized.journalId))
        assertEquals(journal.lines.filter { it.side.name == "DEBIT" }.sumOf { it.amountMinor }, journal.lines.filter { it.side.name == "CREDIT" }.sumOf { it.amountMinor })
        assertEquals(Money(350_000, zmw), payable(catalogue.artistParty))
        assertEquals(Money(150_000, zmw), payable(catalogue.producerParty))

        mockMvc.get("/api/v1/me/royalty-statements") { with(asUser(catalogue.artist)) }.andExpect {
            status { isOk() }
            jsonPath("$.lines.length()") { value(1) }
            jsonPath("$.lines[0].amountMinor") { value(350_000) }
            jsonPath("$.lines[0].policyVersion") { value(policy) }
        }
        mockMvc.get("/api/v1/me/royalty-statements") { with(asUser(newUser())) }.andExpect { jsonPath("$.lines.length()") { value(0) } }
    }

    @Test
    fun `the calculator cannot approve their own run (dual control)`() {
        val day = LocalDate.of(2024, 3, 2)
        val catalogue = trackWithApprovedRights()
        qualifiedStream(catalogue.recordingId, day)
        val (_, both) = platformUser(Role.FINANCE_OPERATOR, Role.FINANCE_CONTROLLER)
        val run = royalty.calculate(both, request(day, royaltyPolicy("0.6"), 10_000))

        val ex = assertFailsWith<DomainException> { royalty.approve(both, run.id, "self approval") }
        assertEquals(ErrorCode.FORBIDDEN, ex.code)
        assertFailsWith<DataAccessException> {
            jdbc.sql("update royalty.calculation_runs set status = 'FINALIZED', decided_by = calculated_by where id = :id").param("id", run.id).update()
        }
    }

    @Test
    fun `tampered frozen inputs make a run non-reproducible and block finalization (EV-06)`() {
        val day = LocalDate.of(2024, 3, 3)
        val catalogue = trackWithApprovedRights()
        qualifiedStream(catalogue.recordingId, day)
        val (_, operator) = platformUser(Role.FINANCE_OPERATOR)
        val (_, controller) = platformUser(Role.FINANCE_CONTROLLER)
        val run = royalty.calculate(operator, request(day, royaltyPolicy("0.6"), 10_000))

        assertFailsWith<DataAccessException> {
            jdbc.sql("update royalty.run_usages set streams = streams * 100 where run_id = :id").param("id", run.id).update()
        }
        jdbc.sql("insert into royalty.run_usages (run_id, recording_id, streams) values (:id, :rec, 999)")
            .param("id", run.id).param("rec", UUID.randomUUID()).update()

        assertEquals(false, royalty.view(controller, run.id).second)
        val ex = assertFailsWith<DomainException> { royalty.approve(controller, run.id, "looks fine") }
        assertEquals(ErrorCode.INVARIANT_VIOLATION, ex.code)
    }

    @Test
    fun `a correction supersedes the finalized run and reverses its accrual (BP-06)`() {
        val day = LocalDate.of(2024, 3, 4)
        val catalogue = trackWithApprovedRights()
        qualifiedStream(catalogue.recordingId, day)
        val policy = royaltyPolicy("0.5")
        val (_, operator) = platformUser(Role.FINANCE_OPERATOR)
        val (_, controller) = platformUser(Role.FINANCE_CONTROLLER)
        val first = royalty.approve(controller, royalty.calculate(operator, request(day, policy, 100_000)).id, "initial close")
        assertEquals(Money(35_000, zmw), payable(catalogue.artistParty))

        // Late revenue for the same day: the close is restated as version 2 (net 120,000) and v1 can no longer fund runs.
        val firstClose = jdbc.sql("select revenue_close_id from royalty.calculation_runs where id = :id").param("id", first.id).query(UUID::class.java).single()
        val correction = royalty.calculate(operator, request(day, policy, 20_000))
        assertEquals(first.id, correction.supersedesRunId)
        assertEquals(120_000, correction.netRevenueMinor)
        assertEquals(ErrorCode.CONFLICT, assertFailsWith<DomainException> { royalty.calculate(operator, RunRequest(policy, firstClose)) }.code)
        royalty.approve(controller, correction.id, "late settlement report restated revenue")

        assertEquals(RunStatus.SUPERSEDED, jdbc.sql("select status from royalty.calculation_runs where id = :id").param("id", first.id).query(String::class.java).single().let(RunStatus::valueOf))
        assertEquals(Money(42_000, zmw), payable(catalogue.artistParty))
        assertFailsWith<DataAccessException> {
            jdbc.sql("update royalty.calculation_runs set pool_minor = 1 where id = :id").param("id", correction.id).update()
        }
    }

    @Test
    fun `pending or disputed rights are held, not paid (EV-07)`() {
        val day = LocalDate.of(2024, 3, 5)
        val catalogue = trackWithApprovedRights()
        val (_, rightsReviewer) = platformUser(Role.RIGHTS_REVIEWER)
        rights.decide(rightsReviewer, catalogue.snapshotId, RightsSnapshotStatus.DISPUTED, "third-party ownership claim received")
        qualifiedStream(catalogue.recordingId, day)
        val (_, operator) = platformUser(Role.FINANCE_OPERATOR)
        val (_, controller) = platformUser(Role.FINANCE_CONTROLLER)

        val run = royalty.approve(controller, royalty.calculate(operator, request(day, royaltyPolicy("0.5"), 100_000)).id, "close with holds")

        assertEquals(Money(0, zmw), payable(catalogue.artistParty))
        val held = jdbc.sql("select reason, amount_minor from royalty.run_holds where run_id = :id").param("id", run.id)
            .query { rs, _ -> rs.getString(1) to rs.getLong(2) }.single()
        assertEquals("RIGHTS_DISPUTED" to 50_000L, held)
    }

    @Test
    fun `rights controls reject incomplete splits, foreign recordings and self-review, and approval supersedes`() {
        val catalogue = trackWithApprovedRights()
        assertFailsWith<IllegalArgumentException> {
            RightsProposal(setOf("ZM"), LocalDate.of(2024, 1, 1), null, "e", listOf(SplitShare(catalogue.artistParty, 9_000)))
        }
        val foreign = assertFailsWith<DomainException> {
            rights.propose(actorOf(newUser()), catalogue.recordingId, RightsProposal(setOf("ZM"), LocalDate.of(2024, 1, 1), null, "e", listOf(SplitShare(catalogue.artistParty, 10_000))))
        }
        assertEquals(ErrorCode.FORBIDDEN, foreign.code)

        // An artist who is also a rights reviewer still cannot approve their own statement.
        val (_, artistReviewer) = platformUser(Role.RIGHTS_REVIEWER)
        val track = fixtures.publishedTrack(artistReviewer, fixtures.reviewer(actorOf(newUser(strongAuth = true))))
        val party = rights.createParty(artistReviewer, "Self", linkToSelf = true)
        val own = rights.propose(artistReviewer, track.recordingId, RightsProposal(setOf("ZM"), LocalDate.of(2024, 1, 1), null, "e", listOf(SplitShare(party, 10_000))))
        assertEquals(ErrorCode.FORBIDDEN, assertFailsWith<DomainException> { rights.decide(artistReviewer, own, RightsSnapshotStatus.APPROVED, "mine") }.code)

        // Re-approving is a conflict; approving a new version supersedes the old one.
        val (_, reviewer) = platformUser(Role.RIGHTS_REVIEWER)
        assertEquals(ErrorCode.CONFLICT, assertFailsWith<DomainException> { rights.decide(reviewer, catalogue.snapshotId, RightsSnapshotStatus.APPROVED, "again") }.code)
        val v2 = rights.propose(actorOf(catalogue.artist), catalogue.recordingId, RightsProposal(setOf("ZM"), LocalDate.of(2024, 1, 1), null, "e2", listOf(SplitShare(catalogue.artistParty, 10_000))))
        rights.decide(reviewer, v2, RightsSnapshotStatus.APPROVED, "new split sheet")
        assertEquals(listOf(v2), rights.snapshotsFor(setOf(catalogue.recordingId)).map { it.snapshotId })
    }

    @Test
    fun `calculation requires an approved royalty policy and a closed period`() {
        val (_, operator) = platformUser(Role.FINANCE_OPERATOR)
        assertEquals(
            ErrorCode.POLICY_NOT_APPROVED,
            assertFailsWith<DomainException> { royalty.calculate(operator, request(LocalDate.of(2024, 3, 6), "no-such-policy", 1)) }.code,
        )
        // Today's revenue cannot be closed, so no run can be funded for an open period.
        assertFailsWith<IllegalArgumentException> { request(LocalDate.now(ZoneOffset.UTC), royaltyPolicy("0.5"), 1) }
    }
}
