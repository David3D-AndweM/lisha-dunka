package com.lishadunka.finance

import com.lishadunka.shared.CurrencyCode
import com.lishadunka.shared.Hashing
import java.util.UUID

enum class AccountType(val normalSide: Side) {
    ASSET(Side.DEBIT),
    EXPENSE(Side.DEBIT),
    LIABILITY(Side.CREDIT),
    EQUITY(Side.CREDIT),
    REVENUE(Side.CREDIT),
}

enum class Side(val code: String) {
    DEBIT("D"),
    CREDIT("C"),
    ;

    fun opposite() = if (this == DEBIT) CREDIT else DEBIT

    companion object {
        fun ofCode(code: String) = entries.single { it.code == code }
    }
}

data class LedgerAccount(val id: UUID, val code: String, val name: String, val type: AccountType, val currency: CurrencyCode)

data class JournalLine(val accountId: UUID, val currency: CurrencyCode, val side: Side, val amountMinor: Long) {
    init {
        require(amountMinor > 0) { "journal line amounts must be positive; direction is expressed by side" }
    }
}

/** A request to post a balanced journal. Validated here and again by database constraints (INV-08). */
data class JournalRequest(
    val businessReference: String,
    val idempotencyKey: String,
    val description: String,
    val actor: String,
    val lines: List<JournalLine>,
) {
    init {
        require(businessReference.isNotBlank()) { "businessReference is required" }
        require(idempotencyKey.isNotBlank()) { "idempotencyKey is required" }
        require(description.isNotBlank()) { "description is required" }
        require(actor.isNotBlank()) { "actor is required" }
        require(lines.size >= 2) { "a journal needs at least two lines" }
        lines.groupBy { it.currency }.forEach { (currency, currencyLines) ->
            val net = currencyLines.sumOf { if (it.side == Side.DEBIT) it.amountMinor else -it.amountMinor }
            require(net == 0L) { "journal is unbalanced in $currency by $net" }
        }
    }

    /** Canonical fingerprint so a retried request can be distinguished from a reused key. */
    fun fingerprint(): String = Hashing.sha256Hex(
        buildString {
            append(businessReference).append('|').append(description).append('|')
            lines.map { "${it.accountId}:${it.currency}:${it.side.code}:${it.amountMinor}" }.sorted().forEach { append(it).append(';') }
        },
    )
}

data class PostedJournal(
    val id: UUID,
    val businessReference: String,
    val reversesTransactionId: UUID?,
    val lines: List<JournalLine>,
)
