package com.lishadunka.royalty

import com.lishadunka.finance.AccountType
import com.lishadunka.finance.JournalLine
import com.lishadunka.finance.JournalRequest
import com.lishadunka.finance.LedgerService
import com.lishadunka.finance.Side
import java.util.UUID

/**
 * Accounting mapping for a finalized run (TDS §10.3). Royalties are liabilities, not balances:
 *
 *   Dr ROYALTY_EXPENSE:{ccy}              payables + holds
 *     Cr ARTIST_PAYABLE:{party}:{ccy}     per payee (aggregated across recordings)
 *     Cr ROYALTY_HELD:{ccy}               amounts held for unresolved rights
 *
 * The unallocated residual is not expensed. The chart of accounts is a finance decision (BP-07); this is the
 * proposed baseline mapping.
 */
object RoyaltyPostings {

    data class Plan(val expense: Long, val payables: Map<UUID, Long>, val held: Long) {
        val isEmpty: Boolean get() = expense == 0L
    }

    fun plan(result: CalculationResult): Plan {
        val payables = result.payables.groupBy { it.partyId }
            .mapValues { (_, lines) -> lines.sumOf { it.amountMinor } }
            .filterValues { it > 0 }
            .toSortedMap()
        val held = result.holds.sumOf { it.amountMinor }
        return Plan(Math.addExact(payables.values.sum(), held), payables, held)
    }

    fun journal(runId: UUID, result: CalculationResult, ledger: LedgerService, actor: String): JournalRequest? {
        val plan = plan(result)
        if (plan.isEmpty) return null
        val ccy = result.currency
        val expense = ledger.openOrGet("ROYALTY_EXPENSE:$ccy", "Royalty expense ($ccy)", AccountType.EXPENSE, ccy)
        val lines = buildList {
            add(JournalLine(expense.id, ccy, Side.DEBIT, plan.expense))
            plan.payables.forEach { (partyId, amount) ->
                val payable = ledger.openOrGet("ARTIST_PAYABLE:$partyId:$ccy", "Royalty payable to $partyId ($ccy)", AccountType.LIABILITY, ccy)
                add(JournalLine(payable.id, ccy, Side.CREDIT, amount))
            }
            if (plan.held > 0) {
                val held = ledger.openOrGet("ROYALTY_HELD:$ccy", "Royalties held pending rights resolution ($ccy)", AccountType.LIABILITY, ccy)
                add(JournalLine(held.id, ccy, Side.CREDIT, plan.held))
            }
        }
        return JournalRequest(
            businessReference = "ROYALTY_RUN:$runId",
            idempotencyKey = "royalty-run:$runId",
            description = "Royalty accrual for pool ${result.poolId} (policy ${result.policyVersion}, checksum ${result.checksum.take(12)})",
            actor = actor,
            lines = lines,
        )
    }
}
