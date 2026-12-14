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

    @Autowired lateinit var streamFixtures: com.lishadunka.support.StreamFixtures

    /** One qualified stream of [recordingId] by a fresh listener, attributed to [day] in Zambia. */
    private fun qualifiedStream(recordingId: UUID, day: LocalDate) =
        streamFixtures.qualifiedStream(streamFixtures.entitledListener(actorOf(newUser())), recordingId, day)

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

    @Autowired lateinit var holdReleases: HoldReleaseService

    private fun held() = ledger.balance(ledger.openOrGet("ROYALTY_HELD:ZMW", "h", com.lishadunka.finance.AccountType.LIABILITY, zmw).id).amountMinor

    /** Disputed track, one qualified stream on [day], run finalized with everything held. */
    private fun heldRun(day: LocalDate, net: Long = 100_000): Triple<Catalogue, RoyaltyRun, Pair<Actor, Actor>> {
        val catalogue = trackWithApprovedRights()
        val (_, rightsReviewer) = platformUser(Role.RIGHTS_REVIEWER)
        rights.decide(rightsReviewer, catalogue.snapshotId, RightsSnapshotStatus.DISPUTED, "competing ownership claim")
        qualifiedStream(catalogue.recordingId, day)
        val (_, operator) = platformUser(Role.FINANCE_OPERATOR)
        val (_, controller) = platformUser(Role.FINANCE_CONTROLLER)
        val run = royalty.approve(controller, royalty.calculate(operator, request(day, royaltyPolicy("0.5"), net)).id, "close with holds")
        return Triple(catalogue, run, operator to controller)
    }

    /** The reviewer settles the dispute by approving a fresh 70/30 statement. */
    private fun resolveDispute(catalogue: Catalogue) {
        val v2 = rights.propose(actorOf(catalogue.artist), catalogue.recordingId, RightsProposal(setOf("ZM"), LocalDate.of(2019, 1, 1), null,
            "settlement-agreement.pdf", listOf(SplitShare(catalogue.artistParty, 7_000), SplitShare(catalogue.producerParty, 3_000))))
        val reviewer = platformUser(Role.RIGHTS_REVIEWER).second
        rights.decide(reviewer, v2, RightsSnapshotStatus.APPROVED, "dispute settled by signed agreement")
        rights.decide(reviewer, catalogue.snapshotId, RightsSnapshotStatus.SUPERSEDED, "claim upheld; replaced by the settlement statement")
    }

    private fun statusOf(snapshotId: UUID) =
        jdbc.sql("select status from rights.snapshots where id = :id").param("id", snapshotId).query(String::class.java).single()

    @Test
    fun `approving a new statement leaves an open dispute in place until a reviewer closes it explicitly`() {
        val (catalogue, run, team) = heldRun(LocalDate.of(2024, 3, 14))
        val (operator, _) = team
        val reviewer = platformUser(Role.RIGHTS_REVIEWER).second
        val v2 = rights.propose(actorOf(catalogue.artist), catalogue.recordingId, RightsProposal(setOf("ZM"), LocalDate.of(2019, 1, 1), null,
            "new-split-sheet.pdf", listOf(SplitShare(catalogue.artistParty, 7_000), SplitShare(catalogue.producerParty, 3_000))))
        rights.decide(reviewer, v2, RightsSnapshotStatus.APPROVED, "new split sheet")

        assertEquals("DISPUTED", statusOf(catalogue.snapshotId), "an unrelated approval must not adjudicate someone else's claim")
        assertEquals("RIGHTS_DISPUTED", assertFailsWith<DomainException> { holdReleases.propose(operator, run.id, catalogue.recordingId) }.details["reason"])

        rights.decide(reviewer, catalogue.snapshotId, RightsSnapshotStatus.SUPERSEDED, "claim upheld; replaced by v2")

        assertEquals("SUPERSEDED", statusOf(catalogue.snapshotId))
        assertEquals(1, jdbc.sql("select count(*) from platform.audit_events where action = 'RIGHTS_SUPERSEDED' and resource_id = :id")
            .param("id", catalogue.snapshotId.toString()).query(Int::class.java).single())
        assertEquals(HoldReleaseStatus.PROPOSED, holdReleases.propose(operator, run.id, catalogue.recordingId).status)
    }

    @Test
    fun `a dismissed dispute restores the statement, and only open disputes can be closed`() {
        val catalogue = trackWithApprovedRights()
        val reviewer = platformUser(Role.RIGHTS_REVIEWER).second
        rights.decide(reviewer, catalogue.snapshotId, RightsSnapshotStatus.DISPUTED, "claim received")
        rights.decide(reviewer, catalogue.snapshotId, RightsSnapshotStatus.APPROVED, "claim dismissed: claimant's contract predates the release")
        assertEquals("APPROVED", statusOf(catalogue.snapshotId))
        assertEquals(ErrorCode.CONFLICT, assertFailsWith<DomainException> {
            rights.decide(reviewer, catalogue.snapshotId, RightsSnapshotStatus.SUPERSEDED, "not disputed")
        }.code)
    }

    @Test
    fun `concurrent approvals of different versions leave exactly one approved statement`() {
        val catalogue = trackWithApprovedRights()
        val versions = (1..6).map {
            rights.propose(actorOf(catalogue.artist), catalogue.recordingId, RightsProposal(setOf("ZM"), LocalDate.of(2019, 1, 1), null,
                "sheet-$it.pdf", listOf(SplitShare(catalogue.artistParty, 5_000 + it), SplitShare(catalogue.producerParty, 5_000 - it))))
        }
        val reviewers = versions.map { platformUser(Role.RIGHTS_REVIEWER).second }
        val pool = java.util.concurrent.Executors.newFixedThreadPool(versions.size)
        try {
            val start = java.util.concurrent.CountDownLatch(1)
            val outcomes = versions.zip(reviewers).map { (v, r) ->
                pool.submit<Unit> { start.await(); rights.decide(r, v, RightsSnapshotStatus.APPROVED, "approved") }
            }
            start.countDown()
            outcomes.forEach { it.get(30, java.util.concurrent.TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        assertEquals(1, jdbc.sql("select count(*) from rights.snapshots where recording_id = :r and status = 'APPROVED'")
            .param("r", catalogue.recordingId).query(Int::class.java).single())
    }

    @Test
    fun `held royalties are released to payees once the dispute is resolved`() {
        val (catalogue, run, team) = heldRun(LocalDate.of(2024, 3, 10))
        val (operator, controller) = team

        val stillDisputed = assertFailsWith<DomainException> { holdReleases.propose(operator, run.id, catalogue.recordingId) }
        assertEquals("RIGHTS_DISPUTED", stillDisputed.details["reason"])

        resolveDispute(catalogue)
        val heldBefore = held()
        val proposal = holdReleases.propose(operator, run.id, catalogue.recordingId)
        assertEquals(mapOf(catalogue.artistParty to 35_000L, catalogue.producerParty to 15_000L), proposal.lines)
        assertEquals(ErrorCode.CONFLICT, assertFailsWith<DomainException> { holdReleases.propose(operator, run.id, catalogue.recordingId) }.code, "one live release per hold")
        val both = platformUser(Role.FINANCE_OPERATOR, Role.FINANCE_CONTROLLER).second
        val rejected = holdReleases.decide(controller, proposal.id, approve = false, reason = "re-propose by a dual-role user")
        assertEquals(HoldReleaseStatus.REJECTED, rejected.status)
        val again = holdReleases.propose(both, run.id, catalogue.recordingId)
        assertEquals(ErrorCode.FORBIDDEN, assertFailsWith<DomainException> { holdReleases.decide(both, again.id, true, "self approval") }.code)
        assertEquals(1, deniedAudits(both, "DECIDE_OWN_HOLD_RELEASE"), "a refused self-decision is audited (INV-01)")

        holdReleases.decide(controller, again.id, approve = true, reason = "rights resolved")

        assertEquals(Money(35_000, zmw), payable(catalogue.artistParty))
        assertEquals(Money(15_000, zmw), payable(catalogue.producerParty))
        assertEquals(heldBefore - 50_000, held())
        mockMvc.get("/api/v1/me/royalty-statements") { with(asUser(catalogue.artist)) }.andExpect {
            jsonPath("$.lines.length()") { value(1) }
            jsonPath("$.lines[0].amountMinor") { value(35_000) }
        }
    }

    private fun deniedAudits(actor: Actor, action: String) =
        jdbc.sql("select count(*) from platform.audit_events where actor_id = :a and action = :act and outcome = 'DENIED'")
            .param("a", actor.accountId).param("act", action).query(Int::class.java).single()

    @Test
    fun `approval refuses to pay out under rights that changed after the proposal`() {
        val (catalogue, run, team) = heldRun(LocalDate.of(2024, 3, 12))
        val (operator, controller) = team
        resolveDispute(catalogue)
        val proposal = holdReleases.propose(operator, run.id, catalogue.recordingId)
        val current = rights.snapshotsFor(setOf(catalogue.recordingId)).single { it.status == RightsSnapshotStatus.APPROVED }
        rights.decide(platformUser(Role.RIGHTS_REVIEWER).second, current.snapshotId, RightsSnapshotStatus.DISPUTED, "new claim after the proposal")
        val heldBefore = held()

        val stale = assertFailsWith<DomainException> { holdReleases.decide(controller, proposal.id, approve = true, reason = "looks fine") }

        assertEquals(ErrorCode.CONFLICT, stale.code)
        assertEquals(HoldReleaseStatus.PROPOSED, holdReleases.load(proposal.id).status, "nothing was decided")
        assertEquals(heldBefore, held(), "nothing left the held account")
        assertEquals(Money(0, zmw), payable(catalogue.artistParty))
    }

    @Autowired lateinit var transactionManager: org.springframework.transaction.PlatformTransactionManager

    @Test
    fun `deciding a release locks the run before the release, the same order a correction uses (no deadlock)`() {
        val (catalogue, run, team) = heldRun(LocalDate.of(2024, 3, 13))
        val (operator, controller) = team
        resolveDispute(catalogue)
        val proposal = holdReleases.propose(operator, run.id, catalogue.recordingId)
        val tx = org.springframework.transaction.support.TransactionTemplate(transactionManager)
        val runLocked = java.util.concurrent.CountDownLatch(1)
        val letGo = java.util.concurrent.CountDownLatch(1)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            // A correction-like transaction holds the run.
            val holder = pool.submit {
                tx.executeWithoutResult {
                    jdbc.sql("select id from royalty.calculation_runs where id = :id for update").param("id", run.id).query(UUID::class.java).single()
                    runLocked.countDown()
                    letGo.await(30, java.util.concurrent.TimeUnit.SECONDS)
                }
            }
            runLocked.await(30, java.util.concurrent.TimeUnit.SECONDS)
            val decision = pool.submit<HoldRelease> { holdReleases.decide(controller, proposal.id, approve = false, reason = "withdrawn") }
            awaitBlockedOnLock()

            // While the decision waits for the run, it must not already hold the release row.
            val releaseFree = tx.execute {
                runCatching {
                    jdbc.sql("select id from royalty.hold_releases where id = :id for update nowait").param("id", proposal.id).query(UUID::class.java).single()
                }.isSuccess
            }
            letGo.countDown()
            holder.get(30, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals(HoldReleaseStatus.REJECTED, decision.get(30, java.util.concurrent.TimeUnit.SECONDS).status)
            assertEquals(true, releaseFree, "decide() took the release lock before the run lock")
        } finally {
            letGo.countDown()
            pool.shutdownNow()
        }
    }

    /** Waits (bounded) until some backend in this database is waiting on a row lock. */
    private fun awaitBlockedOnLock() {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            val waiting = jdbc.sql("select count(*) from pg_stat_activity where datname = current_database() and wait_event_type = 'Lock'")
                .query(Int::class.java).single()
            if (waiting > 0) return
            Thread.sleep(20)
        }
        error("no backend blocked on a lock within 10s")
    }

    @Test
    fun `a correction reverses released holds so nothing is paid twice`() {
        val day = LocalDate.of(2024, 3, 11)
        val (catalogue, run, team) = heldRun(day)
        val (operator, controller) = team
        resolveDispute(catalogue)
        val release = holdReleases.propose(operator, run.id, catalogue.recordingId)
        holdReleases.decide(controller, release.id, approve = true, reason = "rights resolved")
        assertEquals(Money(35_000, zmw), payable(catalogue.artistParty))

        // Late revenue restates the close; the correction pays the now-resolved rights directly (60,000 pool * 70%).
        val correction = royalty.calculate(operator, request(day, run.policyVersion, 20_000))
        royalty.approve(controller, correction.id, "restated revenue")

        assertEquals(Money(42_000, zmw), payable(catalogue.artistParty), "not 35,000 + 42,000")
        assertEquals(Money(18_000, zmw), payable(catalogue.producerParty))
        assertEquals(HoldReleaseStatus.REVERSED, holdReleases.load(release.id).status)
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
