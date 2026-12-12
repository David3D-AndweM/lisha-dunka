package com.lishadunka.royalty

import com.lishadunka.finance.LedgerService
import com.lishadunka.identity.Actor
import com.lishadunka.identity.AuditLog
import com.lishadunka.identity.AuthorizationService
import com.lishadunka.identity.Permission
import com.lishadunka.identity.ResourceRef
import com.lishadunka.monetization.RevenueCloseService
import com.lishadunka.rights.RecordingRights
import com.lishadunka.rights.RightsService
import com.lishadunka.rights.RightsSnapshotStatus
import com.lishadunka.shared.DomainException
import com.lishadunka.shared.ErrorCode
import com.lishadunka.streamintegrity.StreamIntegrityService
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/**
 * A run is funded by a revenue close (BP-05): the close fixes territory, currency, period and net revenue,
 * so a run can never be calculated against figures that did not come from reconciled revenue.
 */
data class RunRequest(val policyVersion: String, val revenueCloseId: UUID)

/**
 * Royalty run lifecycle (TDS §10.2 calculation pipeline, §21.3 separation of duties):
 *
 *   calculate (finance operator)  -> CALCULATED, inputs and outputs frozen
 *   approve   (finance controller, a different person) -> re-verify from frozen inputs, post balanced journal,
 *             supersede and reverse any previous finalized run for the pool -> FINALIZED
 *   reject    (finance controller) -> REJECTED
 *
 * Periods are calendar dates in UTC. Revenue comes from the latest version of a monetization revenue close.
 */
@Service
class RoyaltyRunService(
    private val runs: RoyaltyRunRepository,
    private val usage: StreamIntegrityService,
    private val rights: RightsService,
    private val ledger: LedgerService,
    private val revenueCloses: RevenueCloseService,
    private val authorization: AuthorizationService,
    private val audit: AuditLog,
    private val clock: Clock,
) {

    @Transactional
    fun approvePolicy(actor: Actor, version: String, allocationRate: BigDecimal) {
        authorization.require(actor, Permission.APPROVE_ROYALTIES, ResourceRef.PLATFORM)
        val policy = RoyaltyPolicy(version.trim(), allocationRate)
        if (runs.policy(policy.version) != null) throw DomainException(ErrorCode.CONFLICT, "Policy version already exists; versions are immutable")
        runs.insertPolicy(policy.version, policy.allocationRate, actor.accountId)
        audit.succeeded(actor.accountId, "APPROVE_ROYALTY_POLICY", "ROYALTY_POLICY", policy.version, "rate ${policy.allocationRate.toPlainString()}")
    }

    @Transactional
    fun calculate(actor: Actor, request: RunRequest): RoyaltyRun {
        authorization.require(actor, Permission.CALCULATE_ROYALTIES, ResourceRef.PLATFORM)
        val close = revenueCloses.find(request.revenueCloseId)
        if (!revenueCloses.isLatest(close)) throw DomainException(ErrorCode.CONFLICT, "Revenue close v${close.version} has been superseded; use the latest version")
        require(close.periodEnd.isBefore(LocalDate.now(clock.withZone(ZoneOffset.UTC)))) { "a period can only be calculated after it has ended" }
        val policy = runs.policy(request.policyVersion)
            ?: throw DomainException(ErrorCode.POLICY_NOT_APPROVED, "Royalty policy ${request.policyVersion} is not approved")

        val pool = PoolDefinition(
            poolId = "${close.territory}:${close.currency}:${close.periodStart}:${close.periodEnd}",
            territory = close.territory,
            currency = close.currency,
            periodStart = close.periodStart,
            periodEnd = close.periodEnd,
        )
        val streams = usage.qualifiedUsage(
            pool.territory,
            pool.periodStart.atStartOfDay().toInstant(ZoneOffset.UTC),
            pool.periodEnd.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC),
        )
        val input = CalculationInput(
            pool = pool,
            policy = policy,
            netEligibleRevenueMinor = close.netMinor,
            usages = streams.map { (recordingId, count) -> RecordingUsage(recordingId, count) },
            rights = rights.snapshotsFor(streams.keys).mapNotNull(::toCalculatorRights),
        )
        val result = StreamshareCalculator.calculate(input)
        val runId = UUID.randomUUID()
        val supersedes = runs.finalizedForPool(pool.poolId)?.id
        runs.insertRun(runId, input, "revenue-close:${close.id}:v${close.version}", close.id, result, supersedes, actor.accountId)
        audit.succeeded(actor.accountId, "CALCULATE_ROYALTY_RUN", "ROYALTY_RUN", runId.toString(), "pool ${pool.poolId} checksum ${result.checksum}")
        return runs.load(runId)
    }

    @Transactional
    fun approve(actor: Actor, runId: UUID, reason: String): RoyaltyRun {
        require(reason.isNotBlank() && reason.length <= 1000) { "a reason (max 1000 chars) is required" }
        authorization.require(actor, Permission.APPROVE_ROYALTIES, ResourceRef.PLATFORM)
        val run = runs.load(runId, forUpdate = true)
        if (run.status != RunStatus.CALCULATED) throw DomainException(ErrorCode.CONFLICT, "Run is ${run.status}; only CALCULATED runs can be approved")
        if (run.calculatedBy == actor.accountId) {
            audit.denied(actor.accountId, "APPROVE_OWN_ROYALTY_RUN", "ROYALTY_RUN", runId.toString())
            throw DomainException(ErrorCode.FORBIDDEN, "The calculator of a run cannot approve it")
        }

        val verified = reverify(run)
        val previous = run.supersedesRunId?.let { runs.load(it, forUpdate = true) }
        if (previous != null) {
            if (previous.status != RunStatus.FINALIZED) throw DomainException(ErrorCode.CONFLICT, "The run being corrected is no longer finalized")
            val reversal = previous.journalId?.let {
                ledger.reverse(it, "Superseded by royalty run $runId", actor.accountId.toString(), "royalty-run-reversal:${previous.id}")
            }
            runs.supersede(previous.id, reversal?.id)
        }
        val journal = RoyaltyPostings.journal(runId, verified, ledger, actor.accountId.toString())?.let(ledger::post)
        runs.finalize(runId, actor.accountId, reason.trim(), journal?.id)
        audit.succeeded(actor.accountId, "FINALIZE_ROYALTY_RUN", "ROYALTY_RUN", runId.toString(), reason)
        return runs.load(runId)
    }

    @Transactional
    fun reject(actor: Actor, runId: UUID, reason: String): RoyaltyRun {
        require(reason.isNotBlank() && reason.length <= 1000) { "a reason (max 1000 chars) is required" }
        authorization.require(actor, Permission.APPROVE_ROYALTIES, ResourceRef.PLATFORM)
        val run = runs.load(runId, forUpdate = true)
        if (run.status != RunStatus.CALCULATED) throw DomainException(ErrorCode.CONFLICT, "Run is ${run.status}; only CALCULATED runs can be rejected")
        if (run.calculatedBy == actor.accountId) throw DomainException(ErrorCode.FORBIDDEN, "The calculator of a run cannot decide on it")
        runs.reject(runId, actor.accountId, reason.trim())
        audit.succeeded(actor.accountId, "REJECT_ROYALTY_RUN", "ROYALTY_RUN", runId.toString(), reason)
        return runs.load(runId)
    }

    /** Finance view of a run, including its re-verification outcome. */
    fun view(actor: Actor, runId: UUID): Pair<RoyaltyRun, Boolean> {
        val canView = authorization.isAllowed(actor, Permission.CALCULATE_ROYALTIES, ResourceRef.PLATFORM) ||
            authorization.isAllowed(actor, Permission.APPROVE_ROYALTIES, ResourceRef.PLATFORM)
        if (!canView) authorization.require(actor, Permission.APPROVE_ROYALTIES, ResourceRef.PLATFORM)
        val run = runs.load(runId)
        val reproducible = try {
            reverify(run)
            true
        } catch (ex: DomainException) {
            if (ex.code != ErrorCode.INVARIANT_VIOLATION) throw ex
            false
        }
        return run to reproducible
    }

    /** Finalized statement lines for payee parties linked to the actor's account. */
    fun statements(actor: Actor): List<RoyaltyRunRepository.StatementLine> = runs.statementLines(rights.partiesOf(actor.accountId))

    /**
     * Recomputes the run from its frozen inputs and requires a byte-identical checksum (EV-06). A mismatch means
     * inputs, policy or code changed since calculation; finalization is refused (INV-06).
     */
    private fun reverify(run: RoyaltyRun): CalculationResult {
        val recomputed = StreamshareCalculator.calculate(runs.frozenInput(run))
        if (recomputed.checksum != run.checksum || recomputed.poolMinor != run.poolMinor) {
            throw DomainException(ErrorCode.INVARIANT_VIOLATION, "Run ${run.id} is not reproducible from its frozen inputs")
        }
        return recomputed
    }

    /** Pending, approved and disputed statements all reach the calculator; it decides what is payable or held. */
    private fun toCalculatorRights(r: RecordingRights): RightsSnapshot? {
        val status = when (r.status) {
            RightsSnapshotStatus.PENDING -> RightsStatus.PENDING
            RightsSnapshotStatus.APPROVED -> RightsStatus.APPROVED
            RightsSnapshotStatus.DISPUTED -> RightsStatus.DISPUTED
            RightsSnapshotStatus.SUPERSEDED -> return null
        }
        return RightsSnapshot(
            recordingId = r.recordingId,
            status = status,
            territories = r.territories,
            effectiveFrom = r.effectiveFrom,
            effectiveTo = r.effectiveTo,
            splits = r.splits.map { RightsSplit(it.partyId, it.basisPoints) },
            version = "${r.snapshotId}@v${r.version}",
        )
    }
}
