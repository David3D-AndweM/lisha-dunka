package com.lishadunka.monetization

import com.lishadunka.finance.AccountType
import com.lishadunka.finance.JournalLine
import com.lishadunka.finance.JournalRequest
import com.lishadunka.finance.LedgerService
import com.lishadunka.finance.Side
import com.lishadunka.identity.Actor
import com.lishadunka.identity.AuditLog
import com.lishadunka.identity.AuthorizationService
import com.lishadunka.identity.Permission
import com.lishadunka.identity.ResourceRef
import com.lishadunka.shared.CurrencyCode
import com.lishadunka.shared.DomainException
import com.lishadunka.shared.ErrorCode
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

data class SettlementLine(val providerReference: String, val kind: RevenueKind, val amountMinor: Long, val feeMinor: Long) {
    init {
        require(providerReference.length in 1..200) { "providerReference must be 1-200 characters" }
        require(amountMinor > 0 && feeMinor >= 0) { "amount must be positive and fee non-negative" }
    }
}

data class SettlementReport(
    val provider: String,
    val reportReference: String,
    val currency: CurrencyCode,
    val settledAt: Instant,
    val lines: List<SettlementLine>,
) {
    init {
        require(reportReference.length in 1..200) { "reportReference must be 1-200 characters" }
        require(lines.isNotEmpty() && lines.size <= MAX_LINES) { "a report must have 1-$MAX_LINES lines" }
    }

    private companion object {
        const val MAX_LINES = 50_000
    }
}

enum class LineOutcome { MATCHED, AMOUNT_MISMATCH, UNKNOWN_REFERENCE, DUPLICATE }

data class SettlementResult(
    val reportId: UUID,
    val matched: Int,
    val exceptions: List<Pair<String, LineOutcome>>,
    val settledNetMinor: Long,
    val feesMinor: Long,
    val journalId: UUID?,
)

/**
 * Reconciles a provider settlement report against recorded revenue (TDS §10.3, payment reconciliation SLO).
 * Every line is classified; nothing is silently accepted. Matched lines move money from payment clearing to the
 * provider's bank account, net of fees:
 *
 *   Dr BANK:{provider}:{ccy} settled net / Dr PAYMENT_FEES:{ccy} fees / Cr PAYMENT_CLEARING:{provider}:{ccy} matched gross
 *
 * Exceptions stay visible on the report for finance operations to investigate.
 */
@Service
class SettlementService(
    private val jdbc: JdbcClient,
    private val revenue: RevenueService,
    private val ledger: LedgerService,
    private val authorization: AuthorizationService,
    private val audit: AuditLog,
) {

    @Transactional
    fun import(actor: Actor, report: SettlementReport): SettlementResult {
        authorization.require(actor, Permission.POST_JOURNAL, ResourceRef.PLATFORM)
        val reportId = UUID.randomUUID()
        val alreadyImported = jdbc.sql("select count(*) from monetization.settlement_reports where provider = :p and report_reference = :r")
            .param("p", report.provider).param("r", report.reportReference).query(Int::class.java).single()
        if (alreadyImported > 0) throw DomainException(ErrorCode.CONFLICT, "Settlement report ${report.reportReference} was already imported")

        val seenInReport = mutableSetOf<UUID>()
        val classified = report.lines.map { line ->
            val entry = revenue.existing(report.provider, line.providerReference, line.kind)
            val outcome = when {
                entry == null || entry.currency != report.currency -> LineOutcome.UNKNOWN_REFERENCE
                entry.id in seenInReport || isMatched(entry.id) -> LineOutcome.DUPLICATE
                entry.grossMinor != line.amountMinor -> LineOutcome.AMOUNT_MISMATCH
                else -> LineOutcome.MATCHED
            }
            if (outcome == LineOutcome.MATCHED) seenInReport += requireNotNull(entry).id
            Triple(line, entry, outcome)
        }

        val matched = classified.filter { it.third == LineOutcome.MATCHED }
        val matchedGross = matched.sumOf { (line, _, _) -> if (line.kind == RevenueKind.CAPTURE) line.amountMinor else -line.amountMinor }
        val fees = matched.sumOf { it.first.feeMinor }
        val settledNet = matchedGross - fees
        val journalId = postSettlement(reportId, report, matchedGross, fees, settledNet, actor)

        jdbc.sql(
            """
            insert into monetization.settlement_reports (id, provider, report_reference, currency, settled_at, imported_by, matched_count, exception_count, settled_net_minor, fees_minor, journal_id)
            values (:id, :p, :r, :c, :at, :by, :m, :e, :net, :fees, :journal)
            """,
        )
            .param("id", reportId).param("p", report.provider).param("r", report.reportReference).param("c", report.currency.code)
            .param("at", Timestamp.from(report.settledAt)).param("by", actor.accountId).param("m", matched.size)
            .param("e", classified.size - matched.size).param("net", settledNet).param("fees", fees).param("journal", journalId)
            .update()
        classified.forEachIndexed { index, (line, entry, outcome) ->
            jdbc.sql(
                """
                insert into monetization.settlement_lines (report_id, line_no, provider_reference, kind, amount_minor, fee_minor, entry_id, outcome)
                values (:r, :n, :ref, :k, :amt, :fee, :entry, :outcome)
                """,
            )
                .param("r", reportId).param("n", index + 1).param("ref", line.providerReference).param("k", line.kind.name)
                .param("amt", line.amountMinor).param("fee", line.feeMinor)
                .param("entry", entry?.id.takeIf { outcome == LineOutcome.MATCHED }).param("outcome", outcome.name)
                .update()
        }

        audit.succeeded(actor.accountId, "IMPORT_SETTLEMENT", "SETTLEMENT_REPORT", reportId.toString(),
            "${report.provider}/${report.reportReference}: ${matched.size} matched, ${classified.size - matched.size} exceptions")
        return SettlementResult(
            reportId, matched.size,
            classified.filter { it.third != LineOutcome.MATCHED }.map { it.first.providerReference to it.third },
            settledNet, fees, journalId,
        )
    }

    private fun isMatched(entryId: UUID): Boolean =
        jdbc.sql("select count(*) from monetization.settlement_lines where entry_id = :id and outcome = 'MATCHED'")
            .param("id", entryId).query(Int::class.java).single() > 0

    private fun postSettlement(reportId: UUID, report: SettlementReport, matchedGross: Long, fees: Long, settledNet: Long, actor: Actor): UUID? {
        if (matchedGross == 0L && fees == 0L) return null
        val ccy = report.currency
        fun account(code: String, type: AccountType) = ledger.openOrGet(code, code, type, ccy).id
        /** Positive = debit, negative = credit, zero = no line. */
        fun line(accountId: UUID, signedDebit: Long): JournalLine? = if (signedDebit == 0L) null else
            JournalLine(accountId, ccy, if (signedDebit > 0) Side.DEBIT else Side.CREDIT, kotlin.math.abs(signedDebit))

        val lines = listOfNotNull(
            line(account("BANK:${report.provider}:$ccy", AccountType.ASSET), settledNet),
            line(account("PAYMENT_FEES:$ccy", AccountType.EXPENSE), fees),
            line(account("PAYMENT_CLEARING:${report.provider}:$ccy", AccountType.ASSET), -matchedGross),
        )
        val journal = ledger.post(
            JournalRequest("SETTLEMENT:${report.provider}:${report.reportReference}", "settlement:$reportId",
                "Settlement ${report.reportReference} from ${report.provider}", actor.accountId.toString(), lines),
        )
        return journal.id
    }

    /** Fees charged on matched settlement lines for the given entries, used by the revenue close. */
    fun feesFor(entryIds: Collection<UUID>): Long {
        if (entryIds.isEmpty()) return 0
        return jdbc.sql("select coalesce(sum(fee_minor), 0) from monetization.settlement_lines where outcome = 'MATCHED' and entry_id = any(:ids)")
            .param("ids", entryIds.toTypedArray()).query(Long::class.java).single()
    }

    fun unmatched(entryIds: Collection<UUID>): Set<UUID> {
        if (entryIds.isEmpty()) return emptySet()
        val matched = jdbc.sql("select entry_id from monetization.settlement_lines where outcome = 'MATCHED' and entry_id = any(:ids)")
            .param("ids", entryIds.toTypedArray()).query(UUID::class.java).list().filterNotNull().toSet()
        return entryIds.toSet() - matched
    }
}
