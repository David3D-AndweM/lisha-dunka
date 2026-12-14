package com.lishadunka.royalty

import com.lishadunka.finance.AccountType
import com.lishadunka.finance.JournalLine
import com.lishadunka.finance.JournalRequest
import com.lishadunka.finance.LedgerService
import com.lishadunka.identity.Actor
import com.lishadunka.identity.AuditLog
import com.lishadunka.identity.AuthorizationService
import com.lishadunka.identity.Permission
import com.lishadunka.identity.ResourceRef
import com.lishadunka.rights.RightsService
import com.lishadunka.shared.DomainException
import com.lishadunka.shared.ErrorCode
import com.lishadunka.shared.NotFoundException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

enum class HoldReleaseStatus { PROPOSED, APPROVED, REJECTED, REVERSED }

data class HoldRelease(
    val id: UUID,
    val runId: UUID,
    val recordingId: UUID,
    val amountMinor: Long,
    val rightsVersion: String,
    val status: HoldReleaseStatus,
    val lines: Map<UUID, Long>,
)

/**
 * Pays out royalties that a finalized run held for unresolved rights, once those rights are resolved (BP-02).
 *
 *   propose  finance operator: resolves the recording's *current* rights for the run's own territory and period
 *            (the same resolver the calculator uses) and splits the held amount exactly
 *   approve  finance controller, never the proposer: Dr ROYALTY_HELD:{ccy} / Cr ARTIST_PAYABLE:{party}:{ccy}
 *
 * Each hold has at most one live release. If the run is later superseded by a correction, its approved releases
 * are reversed together with the run's accrual (see [reverseForSupersededRun]), so nobody is paid twice.
 */
@Service
class HoldReleaseService(
    private val jdbc: JdbcClient,
    private val runs: RoyaltyRunRepository,
    private val rights: RightsService,
    private val ledger: LedgerService,
    private val authorization: AuthorizationService,
    private val audit: AuditLog,
) {

    @Transactional
    fun propose(actor: Actor, runId: UUID, recordingId: UUID): HoldRelease {
        authorization.require(actor, Permission.CALCULATE_ROYALTIES, ResourceRef.PLATFORM)
        val run = runs.load(runId, forUpdate = true)
        if (run.status != RunStatus.FINALIZED) throw DomainException(ErrorCode.CONFLICT, "Only holds on finalized runs can be released (run is ${run.status})")
        val held = jdbc.sql("select amount_minor from royalty.run_holds where run_id = :r and recording_id = :rec")
            .param("r", runId).param("rec", recordingId).query(Long::class.java).optional().orElseThrow { NotFoundException("Hold") }
        if (held == 0L) throw DomainException(ErrorCode.CONFLICT, "Nothing is held for this recording")

        val snapshot = currentRights(recordingId, run.pool)
        val lines = apportionByBasisPoints(held, snapshot.splits)

        val id = UUID.randomUUID()
        try {
            jdbc.sql(
                "insert into royalty.hold_releases (id, run_id, recording_id, amount_minor, rights_version, status, proposed_by) values (:id, :r, :rec, :amt, :v, 'PROPOSED', :by)",
            )
                .param("id", id).param("r", runId).param("rec", recordingId).param("amt", held).param("v", snapshot.version).param("by", actor.accountId)
                .update()
        } catch (ex: org.springframework.dao.DuplicateKeyException) {
            throw DomainException(ErrorCode.CONFLICT, "This hold already has a proposed or approved release")
        }
        lines.forEach { (party, amount) ->
            jdbc.sql("insert into royalty.hold_release_lines (release_id, party_id, amount_minor) values (:id, :p, :amt)")
                .param("id", id).param("p", party).param("amt", amount).update()
        }
        audit.succeeded(actor.accountId, "PROPOSE_HOLD_RELEASE", "ROYALTY_RUN", runId.toString(), "recording $recordingId: $held under ${snapshot.version}")
        return load(id)
    }

    @Transactional
    fun decide(actor: Actor, releaseId: UUID, approve: Boolean, reason: String): HoldRelease {
        authorization.require(actor, Permission.APPROVE_ROYALTIES, ResourceRef.PLATFORM)
        require(reason.isNotBlank() && reason.length <= 1000) { "a reason is required" }
        // Lock order is run, then release: the same order a correction takes in RoyaltyRunService.approve (which
        // locks the superseded run before reverseForSupersededRun touches its releases), so the two cannot deadlock.
        val runId = jdbc.sql("select run_id from royalty.hold_releases where id = :id").param("id", releaseId)
            .query(UUID::class.java).optional().orElseThrow { NotFoundException("Hold release") }
        val run = runs.load(runId, forUpdate = true)
        val release = loadForUpdate(releaseId)
        if (release.view.status != HoldReleaseStatus.PROPOSED) throw DomainException(ErrorCode.CONFLICT, "Release is ${release.view.status}")
        if (release.proposedBy == actor.accountId) {
            audit.denied(actor.accountId, "DECIDE_OWN_HOLD_RELEASE", "HOLD_RELEASE", releaseId.toString())
            throw DomainException(ErrorCode.FORBIDDEN, "The proposer of a release cannot decide on it")
        }
        if (run.status != RunStatus.FINALIZED) throw DomainException(ErrorCode.CONFLICT, "The run is no longer finalized")
        if (approve) requireRightsUnchanged(release.view, run)

        if (!approve) {
            jdbc.sql("update royalty.hold_releases set status = 'REJECTED', decided_by = :by, decided_at = now(), decision_reason = :r where id = :id")
                .param("by", actor.accountId).param("r", reason).param("id", releaseId).update()
            audit.succeeded(actor.accountId, "REJECT_HOLD_RELEASE", "HOLD_RELEASE", releaseId.toString(), reason)
            return load(releaseId)
        }

        val ccy = run.pool.currency
        val heldAccount = ledger.openOrGet("ROYALTY_HELD:$ccy", "Royalties held pending rights resolution ($ccy)", AccountType.LIABILITY, ccy).id
        val journal = ledger.post(
            JournalRequest(
                businessReference = "HOLD_RELEASE:$releaseId",
                idempotencyKey = "hold-release:$releaseId",
                description = "Release of held royalties for recording ${release.view.recordingId} (run ${run.id})",
                actor = actor.accountId.toString(),
                lines = buildList {
                    add(JournalLine(heldAccount, ccy, com.lishadunka.finance.Side.DEBIT, release.view.amountMinor))
                    release.view.lines.filterValues { it > 0 }.forEach { (party, amount) ->
                        val payable = ledger.openOrGet("ARTIST_PAYABLE:$party:$ccy", "Royalty payable to $party ($ccy)", AccountType.LIABILITY, ccy).id
                        add(JournalLine(payable, ccy, com.lishadunka.finance.Side.CREDIT, amount))
                    }
                },
            ),
        )
        jdbc.sql("update royalty.hold_releases set status = 'APPROVED', decided_by = :by, decided_at = now(), decision_reason = :r, journal_id = :j where id = :id")
            .param("by", actor.accountId).param("r", reason).param("j", journal.id).param("id", releaseId).update()
        audit.succeeded(actor.accountId, "APPROVE_HOLD_RELEASE", "HOLD_RELEASE", releaseId.toString(), reason)
        return load(releaseId)
    }

    /**
     * Called when [runId] is superseded by a correction: approved releases are reversed in the ledger and proposed
     * ones are withdrawn. Must run in the same transaction as the run's own accrual reversal.
     */
    @Transactional
    fun reverseForSupersededRun(runId: UUID, actor: String) {
        // The caller holds the run lock; lock this run's live releases in a fixed order before changing any of them.
        jdbc.sql("select id from royalty.hold_releases where run_id = :r and status in ('PROPOSED', 'APPROVED') order by id for update")
            .param("r", runId).query(UUID::class.java).list()
        jdbc.sql("update royalty.hold_releases set status = 'REJECTED', decision_reason = 'run superseded', decided_at = now() where run_id = :r and status = 'PROPOSED'")
            .param("r", runId).update()
        val approved = jdbc.sql("select id, journal_id from royalty.hold_releases where run_id = :r and status = 'APPROVED' for update")
            .param("r", runId).query { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getObject(2, UUID::class.java) }.list()
        approved.forEach { (releaseId, journalId) ->
            val reversal = ledger.reverse(journalId, "Run $runId superseded by a correction", actor, "hold-release-reversal:$releaseId")
            jdbc.sql("update royalty.hold_releases set status = 'REVERSED', reversal_journal_id = :j where id = :id")
                .param("j", reversal.id).param("id", releaseId).update()
        }
    }

    /** The recording's rights as the calculator resolves them for this run's pool, or the reason they are held. */
    private fun resolveRights(recordingId: UUID, pool: PoolDefinition): RightsResolution =
        RightsResolver.resolve(rights.snapshotsFor(setOf(recordingId)).mapNotNull(::toCalculatorRights), pool)

    private fun currentRights(recordingId: UUID, pool: PoolDefinition): RightsSnapshot =
        when (val resolution = resolveRights(recordingId, pool)) {
            is RightsResolution.Resolved -> resolution.snapshot
            is RightsResolution.Held -> throw DomainException(
                ErrorCode.CONFLICT, "Rights are still unresolved for this pool", mapOf("reason" to resolution.reason.name),
            )
        }

    /**
     * Money moves only under the rights the proposal was computed from: if they were disputed or replaced since
     * (BP-02, INV-03), approval is refused and the proposal must be rejected and proposed again.
     */
    private fun requireRightsUnchanged(release: HoldRelease, run: RoyaltyRun) {
        val current = (resolveRights(release.recordingId, run.pool) as? RightsResolution.Resolved)?.snapshot?.version
        if (current != release.rightsVersion) {
            throw DomainException(
                ErrorCode.CONFLICT, "The recording's rights changed since this release was proposed; reject it and propose again",
                mapOf("proposedUnder" to release.rightsVersion, "current" to (current ?: "unresolved")),
            )
        }
    }

    fun load(id: UUID): HoldRelease = row(id, lock = false).view

    private data class Row(val view: HoldRelease, val proposedBy: UUID)

    private fun loadForUpdate(id: UUID) = row(id, lock = true)

    private fun row(id: UUID, lock: Boolean): Row {
        val lines = jdbc.sql("select party_id, amount_minor from royalty.hold_release_lines where release_id = :id")
            .param("id", id).query { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getLong(2) }.list().toMap()
        return jdbc.sql("select * from royalty.hold_releases where id = :id" + if (lock) " for update" else "")
            .param("id", id)
            .query { rs, _ ->
                Row(
                    HoldRelease(
                        rs.getObject("id", UUID::class.java), rs.getObject("run_id", UUID::class.java), rs.getObject("recording_id", UUID::class.java),
                        rs.getLong("amount_minor"), rs.getString("rights_version"), HoldReleaseStatus.valueOf(rs.getString("status")), lines,
                    ),
                    rs.getObject("proposed_by", UUID::class.java),
                )
            }
            .optional().orElseThrow { NotFoundException("Hold release") }
    }
}
