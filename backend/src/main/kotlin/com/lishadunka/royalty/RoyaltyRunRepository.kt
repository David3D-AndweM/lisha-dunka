package com.lishadunka.royalty

import com.lishadunka.shared.CurrencyCode
import com.lishadunka.shared.NotFoundException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.sql.ResultSet
import java.time.LocalDate
import java.util.UUID

enum class RunStatus { CALCULATED, REJECTED, FINALIZED, SUPERSEDED }

data class RoyaltyRun(
    val id: UUID,
    val pool: PoolDefinition,
    val policyVersion: String,
    val netRevenueMinor: Long,
    val revenueReference: String,
    val poolMinor: Long,
    val residualMinor: Long,
    val checksum: String,
    val status: RunStatus,
    val supersedesRunId: UUID?,
    val calculatedBy: UUID,
    val decidedBy: UUID?,
    val journalId: UUID?,
)

/** Freezes run inputs and outputs so any finalized run can be recomputed and verified (INV-06, EV-06). */
@Repository
class RoyaltyRunRepository(private val jdbc: JdbcClient) {
    private val json = JsonMapper.builder().build()

    fun insertPolicy(version: String, rate: BigDecimal, approvedBy: UUID) {
        jdbc.sql("insert into royalty.policies (version, allocation_rate, approved_by) values (:v, :r, :by)")
            .param("v", version).param("r", rate).param("by", approvedBy).update()
    }

    fun policy(version: String): RoyaltyPolicy? =
        jdbc.sql("select version, allocation_rate from royalty.policies where version = :v")
            .param("v", version)
            .query { rs, _ -> RoyaltyPolicy(rs.getString(1), rs.getBigDecimal(2)) }
            .optional().orElse(null)

    fun insertRun(runId: UUID, input: CalculationInput, revenueReference: String, revenueCloseId: UUID, result: CalculationResult, supersedes: UUID?, calculatedBy: UUID) {
        jdbc.sql(
            """
            insert into royalty.calculation_runs (id, pool_id, territory, currency, period_start, period_end, policy_version, net_revenue_minor,
                revenue_reference, revenue_close_id, pool_minor, residual_minor, checksum, status, supersedes_run_id, calculated_by)
            values (:id, :pool, :territory, :currency, :start, :end, :policy, :net, :ref, :closeId, :poolMinor, :residual, :checksum, 'CALCULATED', :supersedes, :by)
            """,
        )
            .param("id", runId).param("pool", input.pool.poolId).param("territory", input.pool.territory)
            .param("currency", input.pool.currency.code).param("start", input.pool.periodStart).param("end", input.pool.periodEnd)
            .param("policy", input.policy.version).param("net", input.netEligibleRevenueMinor).param("ref", revenueReference).param("closeId", revenueCloseId)
            .param("poolMinor", result.poolMinor).param("residual", result.residualMinor).param("checksum", result.checksum)
            .param("supersedes", supersedes).param("by", calculatedBy)
            .update()

        input.usages.forEach {
            jdbc.sql("insert into royalty.run_usages (run_id, recording_id, streams) values (:run, :rec, :streams)")
                .param("run", runId).param("rec", it.recordingId).param("streams", it.eligibleWeightedStreams).update()
        }
        input.rights.forEach {
            jdbc.sql(
                """
                insert into royalty.run_rights (run_id, recording_id, version, status, territories, effective_from, effective_to, splits)
                values (:run, :rec, :version, :status, :territories, :from, :to, cast(:splits as jsonb))
                """,
            )
                .param("run", runId).param("rec", it.recordingId)
                .param("version", it.version).param("status", it.status.name).param("territories", it.territories.sorted().toTypedArray())
                .param("from", it.effectiveFrom).param("to", it.effectiveTo)
                .param("splits", json.writeValueAsString(it.splits.map { s -> mapOf("partyId" to s.partyId.toString(), "basisPoints" to s.basisPoints) }))
                .update()
        }
        result.payables.forEach {
            jdbc.sql("insert into royalty.run_payables (run_id, party_id, recording_id, rights_version, amount_minor) values (:run, :party, :rec, :v, :amt)")
                .param("run", runId).param("party", it.partyId).param("rec", it.recordingId).param("v", it.rightsVersion).param("amt", it.amountMinor).update()
        }
        result.holds.forEach {
            jdbc.sql("insert into royalty.run_holds (run_id, recording_id, reason, amount_minor) values (:run, :rec, :reason, :amt)")
                .param("run", runId).param("rec", it.recordingId).param("reason", it.reason.name).param("amt", it.amountMinor).update()
        }
    }

    fun find(runId: UUID, forUpdate: Boolean = false): RoyaltyRun? =
        jdbc.sql("select * from royalty.calculation_runs where id = :id" + if (forUpdate) " for update" else "")
            .param("id", runId).query { rs, _ -> mapRun(rs) }.optional().orElse(null)

    fun load(runId: UUID, forUpdate: Boolean = false): RoyaltyRun = find(runId, forUpdate) ?: throw NotFoundException("Royalty run")

    fun finalizedForPool(poolId: String): RoyaltyRun? =
        jdbc.sql("select * from royalty.calculation_runs where pool_id = :pool and status = 'FINALIZED' for update")
            .param("pool", poolId).query { rs, _ -> mapRun(rs) }.optional().orElse(null)

    /** Rebuilds the exact calculation input from frozen rows. */
    fun frozenInput(run: RoyaltyRun): CalculationInput {
        val usages = jdbc.sql("select recording_id, streams from royalty.run_usages where run_id = :run")
            .param("run", run.id).query { rs, _ -> RecordingUsage(rs.getObject(1, UUID::class.java), rs.getLong(2)) }.list()
        val rights = jdbc.sql("select recording_id, version, status, territories, effective_from, effective_to, splits::text from royalty.run_rights where run_id = :run")
            .param("run", run.id)
            .query { rs, _ ->
                @Suppress("UNCHECKED_CAST")
                RightsSnapshot(
                    recordingId = rs.getObject(1, UUID::class.java),
                    version = rs.getString(2),
                    status = RightsStatus.valueOf(rs.getString(3)),
                    territories = (rs.getArray(4).array as Array<String>).toSet(),
                    effectiveFrom = rs.getObject(5, LocalDate::class.java),
                    effectiveTo = rs.getObject(6, LocalDate::class.java),
                    splits = parseSplits(rs.getString(7)),
                )
            }
            .list()
        val policy = policy(run.policyVersion) ?: error("policy ${run.policyVersion} referenced by run ${run.id} is missing")
        return CalculationInput(run.pool, policy, run.netRevenueMinor, usages, rights)
    }

    fun finalize(runId: UUID, decidedBy: UUID, reason: String, journalId: UUID?) {
        jdbc.sql("update royalty.calculation_runs set status = 'FINALIZED', decided_by = :by, decided_at = now(), decision_reason = :reason, journal_id = :journal where id = :id")
            .param("by", decidedBy).param("reason", reason).param("journal", journalId).param("id", runId).update()
    }

    fun reject(runId: UUID, decidedBy: UUID, reason: String) {
        jdbc.sql("update royalty.calculation_runs set status = 'REJECTED', decided_by = :by, decided_at = now(), decision_reason = :reason where id = :id")
            .param("by", decidedBy).param("reason", reason).param("id", runId).update()
    }

    fun supersede(runId: UUID, reversalJournalId: UUID?) {
        jdbc.sql("update royalty.calculation_runs set status = 'SUPERSEDED', reversal_journal_id = :rev where id = :id")
            .param("rev", reversalJournalId).param("id", runId).update()
    }

    data class StatementLine(val runId: UUID, val poolId: String, val periodStart: LocalDate, val periodEnd: LocalDate, val currency: String,
                             val partyId: UUID, val recordingId: UUID, val rightsVersion: String, val amountMinor: Long, val policyVersion: String)

    /** Finalized statement lines for the given payees (superseded runs are excluded). */
    fun statementLines(partyIds: Set<UUID>): List<StatementLine> {
        if (partyIds.isEmpty()) return emptyList()
        return jdbc.sql(
            """
            select r.id, r.pool_id, r.period_start, r.period_end, r.currency, p.party_id, p.recording_id, p.rights_version, p.amount_minor, r.policy_version
              from royalty.run_payables p join royalty.calculation_runs r on r.id = p.run_id
             where r.status = 'FINALIZED' and p.party_id = any(:parties)
            union all
            -- Held royalties later released to the payee appear under the run they were earned in.
            select r.id, r.pool_id, r.period_start, r.period_end, r.currency, l.party_id, h.recording_id, h.rights_version, l.amount_minor, r.policy_version
              from royalty.hold_release_lines l
              join royalty.hold_releases h on h.id = l.release_id and h.status = 'APPROVED'
              join royalty.calculation_runs r on r.id = h.run_id
             where r.status = 'FINALIZED' and l.party_id = any(:parties) and l.amount_minor > 0
             order by 3 desc, 2, 7
            """,
        )
            .param("parties", partyIds.toTypedArray())
            .query { rs, _ ->
                StatementLine(
                    rs.getObject(1, UUID::class.java), rs.getString(2), rs.getObject(3, LocalDate::class.java), rs.getObject(4, LocalDate::class.java),
                    rs.getString(5).trim(), rs.getObject(6, UUID::class.java), rs.getObject(7, UUID::class.java), rs.getString(8), rs.getLong(9), rs.getString(10),
                )
            }
            .list()
    }

    private fun parseSplits(raw: String): List<RightsSplit> {
        val node = json.readTree(raw)
        return (0 until node.size()).map { i ->
            val split = node.get(i)
            RightsSplit(UUID.fromString(split.get("partyId").asString()), split.get("basisPoints").asInt())
        }
    }

    private fun mapRun(rs: ResultSet) = RoyaltyRun(
        id = rs.getObject("id", UUID::class.java),
        pool = PoolDefinition(
            rs.getString("pool_id"), rs.getString("territory").trim(), CurrencyCode.of(rs.getString("currency").trim()),
            rs.getObject("period_start", LocalDate::class.java), rs.getObject("period_end", LocalDate::class.java),
        ),
        policyVersion = rs.getString("policy_version"),
        netRevenueMinor = rs.getLong("net_revenue_minor"),
        revenueReference = rs.getString("revenue_reference"),
        poolMinor = rs.getLong("pool_minor"),
        residualMinor = rs.getLong("residual_minor"),
        checksum = rs.getString("checksum"),
        status = RunStatus.valueOf(rs.getString("status")),
        supersedesRunId = rs.getObject("supersedes_run_id", UUID::class.java),
        calculatedBy = rs.getObject("calculated_by", UUID::class.java),
        decidedBy = rs.getObject("decided_by", UUID::class.java),
        journalId = rs.getObject("journal_id", UUID::class.java),
    )
}
