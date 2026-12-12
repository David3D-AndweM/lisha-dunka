package com.lishadunka.finance

import com.lishadunka.shared.CurrencyCode
import com.lishadunka.shared.DomainException
import com.lishadunka.shared.ErrorCode
import com.lishadunka.shared.Money
import com.lishadunka.shared.NotFoundException
import com.lishadunka.shared.idempotencyKeyReused
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Immutable double-entry ledger (TDS §10.3). Balances are always derived from posted lines; there is no
 * mutable balance column anywhere in the system. Corrections are linked compensating journals.
 *
 * Callers in other modules are responsible for their own authorization; this service is not exposed over HTTP.
 */
@Service
class LedgerService(private val jdbc: JdbcClient) {

    @Transactional
    fun openAccount(code: String, name: String, type: AccountType, currency: CurrencyCode): LedgerAccount {
        require(code.matches(ACCOUNT_CODE)) { "invalid ledger account code" }
        val id = UUID.randomUUID()
        jdbc.sql("insert into finance.ledger_accounts (id, code, name, account_type, currency) values (:id, :code, :name, :type, :currency)")
            .param("id", id).param("code", code).param("name", name).param("type", type.name).param("currency", currency.code)
            .update()
        return LedgerAccount(id, code, name, type, currency)
    }

    /** Returns the account with [code], opening it if absent. Safe under concurrent callers. */
    @Transactional
    fun openOrGet(code: String, name: String, type: AccountType, currency: CurrencyCode): LedgerAccount {
        require(code.matches(ACCOUNT_CODE)) { "invalid ledger account code" }
        jdbc.sql(
            "insert into finance.ledger_accounts (id, code, name, account_type, currency) values (:id, :code, :name, :type, :currency) on conflict (code) do nothing",
        )
            .param("id", UUID.randomUUID()).param("code", code).param("name", name).param("type", type.name).param("currency", currency.code)
            .update()
        val id = jdbc.sql("select id from finance.ledger_accounts where code = :code").param("code", code).query(UUID::class.java).single()
        val existing = account(id)
        if (existing.type != type || existing.currency != currency) {
            throw DomainException(ErrorCode.INVARIANT_VIOLATION, "Ledger account $code exists with a different type or currency")
        }
        return existing
    }

    fun account(id: UUID): LedgerAccount =
        jdbc.sql("select id, code, name, account_type, currency from finance.ledger_accounts where id = :id")
            .param("id", id)
            .query { rs, _ ->
                LedgerAccount(
                    rs.getObject("id", UUID::class.java), rs.getString("code"), rs.getString("name"),
                    AccountType.valueOf(rs.getString("account_type")), CurrencyCode.of(rs.getString("currency")),
                )
            }
            .optional()
            .orElseThrow { NotFoundException("Ledger account") }

    /** Idempotent: the same key and content returns the original journal; the same key with other content is rejected. */
    @Transactional
    fun post(request: JournalRequest): PostedJournal = postInternal(request, reverses = null)

    @Transactional
    fun reverse(originalId: UUID, reason: String, actor: String, idempotencyKey: String): PostedJournal {
        require(reason.isNotBlank()) { "a reversal requires a reason" }
        val original = journal(originalId)
        if (original.reversesTransactionId != null) {
            throw DomainException(ErrorCode.CONFLICT, "A reversal cannot itself be reversed; post a new correcting journal")
        }
        val request = JournalRequest(
            businessReference = "REVERSAL:${original.businessReference}",
            idempotencyKey = idempotencyKey,
            description = "Reversal of $originalId: $reason",
            actor = actor,
            lines = original.lines.map { it.copy(side = it.side.opposite()) },
        )
        return postInternal(request, reverses = originalId)
    }

    fun journal(id: UUID): PostedJournal {
        val header = jdbc.sql("select id, business_reference, reverses_transaction_id from finance.journal_transactions where id = :id")
            .param("id", id)
            .query { rs, _ -> Triple(rs.getObject("id", UUID::class.java), rs.getString("business_reference"), rs.getObject("reverses_transaction_id", UUID::class.java)) }
            .optional()
            .orElseThrow { NotFoundException("Journal") }
        val lines = jdbc.sql("select account_id, currency, side, amount_minor from finance.journal_lines where transaction_id = :id order by id")
            .param("id", id)
            .query { rs, _ ->
                JournalLine(rs.getObject("account_id", UUID::class.java), CurrencyCode.of(rs.getString("currency")), Side.ofCode(rs.getString("side")), rs.getLong("amount_minor"))
            }
            .list()
        return PostedJournal(header.first, header.second, header.third, lines)
    }

    /** Balance in the account's normal direction (e.g. a liability's credit balance is positive). */
    fun balance(accountId: UUID): Money {
        val account = account(accountId)
        val signed = jdbc.sql(
            "select coalesce(sum(case when side = :normal then amount_minor else -amount_minor end), 0) from finance.journal_lines where account_id = :id",
        )
            .param("normal", account.type.normalSide.code).param("id", accountId)
            .query(Long::class.java)
            .single()
        return Money(signed, account.currency)
    }

    private fun postInternal(request: JournalRequest, reverses: UUID?): PostedJournal {
        val fingerprint = request.fingerprint()
        val id = UUID.randomUUID()
        val inserted = jdbc.sql(
            """
            insert into finance.journal_transactions (id, business_reference, idempotency_key, request_hash, description, actor, reverses_transaction_id)
            values (:id, :ref, :key, :hash, :description, :actor, :reverses)
            on conflict (idempotency_key) do nothing
            """,
        )
            .param("id", id).param("ref", request.businessReference).param("key", request.idempotencyKey).param("hash", fingerprint)
            .param("description", request.description).param("actor", request.actor).param("reverses", reverses)
            .update()

        if (inserted == 0) return existingFor(request.idempotencyKey, fingerprint)

        request.lines.forEach { line ->
            jdbc.sql("insert into finance.journal_lines (transaction_id, account_id, currency, side, amount_minor) values (:tx, :account, :currency, :side, :amount)")
                .param("tx", id).param("account", line.accountId).param("currency", line.currency.code)
                .param("side", line.side.code).param("amount", line.amountMinor)
                .update()
        }
        return PostedJournal(id, request.businessReference, reverses, request.lines)
    }

    private fun existingFor(idempotencyKey: String, fingerprint: String): PostedJournal {
        val (existingId, existingHash) = jdbc.sql("select id, request_hash from finance.journal_transactions where idempotency_key = :key")
            .param("key", idempotencyKey)
            .query { rs, _ -> rs.getObject("id", UUID::class.java) to rs.getString("request_hash") }
            .single()
        if (existingHash != fingerprint) throw idempotencyKeyReused()
        return journal(existingId)
    }

    private companion object {
        val ACCOUNT_CODE = Regex("^[A-Za-z0-9_:.-]{3,120}$")
    }
}
