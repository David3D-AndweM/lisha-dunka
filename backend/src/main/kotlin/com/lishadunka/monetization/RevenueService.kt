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
import com.lishadunka.shared.NotFoundException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.sql.Timestamp
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

enum class RevenueKind { CAPTURE, REFUND, CHARGEBACK }

enum class RevenueSource { SUBSCRIPTION, ADVERTISING, OTHER }

/** A provider-confirmed capture. Webhook adapters build this only after signature and replay checks (INV-09). */
data class CaptureCommand(
    val provider: String,
    val providerReference: String,
    val source: RevenueSource,
    val accountId: UUID?,
    val planCode: String?,
    val territory: String,
    val currency: CurrencyCode,
    val grossMinor: Long,
    val taxMinor: Long,
    val occurredAt: Instant,
) {
    init {
        require(PROVIDER.matches(provider)) { "invalid provider id" }
        require(providerReference.length in 1..200) { "providerReference must be 1-200 characters" }
        require(territory.matches(Regex("^[A-Z]{2}$"))) { "territory must be ISO 3166-1 alpha-2" }
        require(grossMinor > 0 && taxMinor in 0..grossMinor) { "gross must be positive and tax within [0, gross]" }
        require(source != RevenueSource.SUBSCRIPTION || (accountId != null && planCode != null)) { "subscription captures need an account and plan" }
    }
}

/** A refund or chargeback of an earlier capture. */
data class ReversalCommand(
    val provider: String,
    val providerReference: String,
    val kind: RevenueKind,
    val originalProviderReference: String,
    val grossMinor: Long,
    val taxMinor: Long,
    val occurredAt: Instant,
) {
    init {
        require(kind != RevenueKind.CAPTURE) { "a reversal must be a REFUND or CHARGEBACK" }
        require(providerReference.length in 1..200 && originalProviderReference.length in 1..200) { "references must be 1-200 characters" }
        require(grossMinor > 0 && taxMinor in 0..grossMinor) { "gross must be positive and tax within [0, gross]" }
    }
}

data class RevenueEntry(
    val id: UUID,
    val provider: String,
    val providerReference: String,
    val kind: RevenueKind,
    val source: RevenueSource,
    val accountId: UUID?,
    val planCode: String?,
    val territory: String,
    val currency: CurrencyCode,
    val grossMinor: Long,
    val taxMinor: Long,
    val occurredAt: Instant,
    val journalId: UUID,
)

data class Plan(val code: String, val territory: String, val currency: CurrencyCode, val periodDays: Int, val maxQuality: StreamQuality, val priceMinor: Long)

private val PROVIDER = Regex("^[a-z0-9_-]{2,40}$")

/**
 * Records money movements as append-only revenue entries, each backed by a balanced journal (BP-07):
 *
 *   capture:  Dr PAYMENT_CLEARING:{provider}:{ccy} gross / Cr REVENUE:{source}:{ccy} gross-tax / Cr TAX_PAYABLE:{ccy} tax
 *   reversal: the mirror image.
 *
 * Subscription captures grant the plan's entitlement; reversals end it. Retried deliveries are idempotent.
 */
@Service
class RevenueService(
    private val jdbc: JdbcClient,
    private val ledger: LedgerService,
    private val authorization: AuthorizationService,
    private val audit: AuditLog,
) {

    @Transactional
    fun createPlan(actor: Actor, code: String, name: String, territory: String, currency: CurrencyCode, priceMinor: Long, periodDays: Int, maxQuality: StreamQuality) {
        authorization.require(actor, Permission.MANAGE_PRICING, ResourceRef.PLATFORM)
        require(code.matches(Regex("^[A-Z0-9_]{2,40}$"))) { "plan code must be 2-40 of [A-Z0-9_]" }
        require(name.isNotBlank() && name.length <= 100) { "name must be 1-100 characters" }
        require(territory.matches(Regex("^[A-Z]{2}$"))) { "territory must be ISO 3166-1 alpha-2" }
        require(priceMinor > 0 && periodDays in 1..366) { "price must be positive and period 1-366 days" }
        jdbc.sql(
            "insert into monetization.plans (code, name, territory, currency, price_minor, period_days, max_quality, created_by) values (:c, :n, :t, :cur, :p, :d, :q, :by)",
        )
            .param("c", code).param("n", name.trim()).param("t", territory).param("cur", currency.code).param("p", priceMinor)
            .param("d", periodDays).param("q", maxQuality.name).param("by", actor.accountId)
            .update()
        audit.succeeded(actor.accountId, "CREATE_PLAN", "PLAN", code, "$priceMinor $currency / $periodDays days")
    }

    /** Finance-entered non-subscription revenue (e.g. an advertising partner remittance). */
    @Transactional
    fun recordManualCapture(actor: Actor, command: CaptureCommand): RevenueEntry {
        authorization.require(actor, Permission.POST_JOURNAL, ResourceRef.PLATFORM)
        if (command.source == RevenueSource.SUBSCRIPTION) throw DomainException(ErrorCode.VALIDATION_FAILED, "Subscription revenue comes from payment providers only")
        return recordCapture(command, "finance:${actor.accountId}")
    }

    /** Internal API for payment-provider adapters. Idempotent on (provider, reference, kind). */
    @Transactional
    fun recordCapture(command: CaptureCommand, recordedBy: String): RevenueEntry {
        val plan = command.planCode?.let { plan(it) }
        if (plan != null && (plan.territory != command.territory || plan.currency != command.currency)) {
            throw DomainException(ErrorCode.VALIDATION_FAILED, "Capture territory/currency does not match plan ${plan.code}")
        }
        existing(command.provider, command.providerReference, RevenueKind.CAPTURE)?.let { entry ->
            val same = entry.grossMinor == command.grossMinor && entry.taxMinor == command.taxMinor && entry.currency == command.currency && entry.accountId == command.accountId
            if (!same) throw DomainException(ErrorCode.IDEMPOTENCY_KEY_REUSED, "Provider reference was already recorded with different content")
            return entry
        }

        val ccy = command.currency
        val clearing = account("PAYMENT_CLEARING:${command.provider}:$ccy", AccountType.ASSET, ccy)
        val revenue = account("REVENUE:${command.source}:$ccy", AccountType.REVENUE, ccy)
        val lines = buildList {
            add(JournalLine(clearing, ccy, Side.DEBIT, command.grossMinor))
            if (command.grossMinor > command.taxMinor) add(JournalLine(revenue, ccy, Side.CREDIT, command.grossMinor - command.taxMinor))
            if (command.taxMinor > 0) add(JournalLine(account("TAX_PAYABLE:$ccy", AccountType.LIABILITY, ccy), ccy, Side.CREDIT, command.taxMinor))
        }
        val journal = ledger.post(
            JournalRequest("REVENUE:${command.provider}:${command.providerReference}", "revenue:${command.provider}:${command.providerReference}:CAPTURE",
                "${command.source} capture via ${command.provider}", recordedBy, lines),
        )
        val id = UUID.randomUUID()
        insertEntry(id, command.provider, command.providerReference, RevenueKind.CAPTURE, command.source, null, command.accountId, command.planCode,
            command.territory, ccy, command.grossMinor, command.taxMinor, command.occurredAt, journal.id)

        if (plan != null && command.accountId != null) {
            jdbc.sql(
                "insert into monetization.entitlements (id, account_id, plan_code, max_quality, valid_from, valid_to, source_ref) values (:id, :a, :p, :q, :from, :to, :ref)",
            )
                .param("id", UUID.randomUUID()).param("a", command.accountId).param("p", plan.code).param("q", plan.maxQuality.name)
                .param("from", Timestamp.from(command.occurredAt)).param("to", Timestamp.from(command.occurredAt.plus(plan.periodDays.toLong(), ChronoUnit.DAYS)))
                .param("ref", "${command.provider}:${command.providerReference}")
                .update()
        }
        return entryById(id)
    }

    /**
     * Ticket money received (D-09 option A: Lisha Dunka is seller of record and holds the funds). It is owed onward
     * (organiser settlement or buyer refund), so it is a liability, never revenue; the platform's fee is recognised
     * only when a settlement policy defines it. Booked at the amount the provider actually collected, whether or not
     * tickets were issued. Idempotent on (provider, provider reference).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun recordTicketFundsReceived(provider: String, providerReference: String, currency: CurrencyCode, amountMinor: Long, recordedBy: String) {
        require(amountMinor > 0) { "ticket funds must be positive" }
        ledger.post(
            JournalRequest(
                "TICKET_FUNDS:$provider:$providerReference", "ticket-funds:$provider:$providerReference",
                "ticket payment held via $provider", recordedBy,
                listOf(
                    JournalLine(account("PAYMENT_CLEARING:$provider:$currency", AccountType.ASSET, currency), currency, Side.DEBIT, amountMinor),
                    JournalLine(account("TICKET_FUNDS_HELD:$currency", AccountType.LIABILITY, currency), currency, Side.CREDIT, amountMinor),
                ),
            ),
        )
    }

    /** Moves the VAT of a completed ticket sale from held ticket funds to tax payable (ADR 0003). Idempotent per order. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun recordTicketSaleVat(orderId: UUID, currency: CurrencyCode, vatMinor: Long) {
        require(vatMinor > 0) { "VAT must be positive" }
        ledger.post(
            JournalRequest(
                "TICKET_SALE_VAT:$orderId", "ticket-sale-vat:$orderId", "VAT on ticket order $orderId", "system",
                listOf(
                    JournalLine(account("TICKET_FUNDS_HELD:$currency", AccountType.LIABILITY, currency), currency, Side.DEBIT, vatMinor),
                    JournalLine(account("TAX_PAYABLE:$currency", AccountType.LIABILITY, currency), currency, Side.CREDIT, vatMinor),
                ),
            ),
        )
    }

    /** Refund or chargeback. Ends any entitlement the capture granted. Idempotent on (provider, reference, kind). */
    @Transactional
    fun recordReversal(command: ReversalCommand, recordedBy: String): RevenueEntry {
        val original = existing(command.provider, command.originalProviderReference, RevenueKind.CAPTURE)
            ?: throw NotFoundException("Original capture")
        existing(command.provider, command.providerReference, command.kind)?.let { entry ->
            if (entry.grossMinor != command.grossMinor || entry.taxMinor != command.taxMinor) {
                throw DomainException(ErrorCode.IDEMPOTENCY_KEY_REUSED, "Provider reference was already recorded with different content")
            }
            return entry
        }
        val alreadyReversed = jdbc.sql("select coalesce(sum(gross_minor), 0) from monetization.revenue_entries where original_entry_id = :id")
            .param("id", original.id).query(Long::class.java).single()
        if (alreadyReversed + command.grossMinor > original.grossMinor) {
            throw DomainException(ErrorCode.CONFLICT, "Reversals would exceed the original capture")
        }
        if (command.taxMinor > original.taxMinor) throw DomainException(ErrorCode.VALIDATION_FAILED, "Reversed tax exceeds the captured tax")

        val ccy = original.currency
        val lines = buildList {
            if (command.grossMinor > command.taxMinor) {
                add(JournalLine(account("REVENUE:${original.source}:$ccy", AccountType.REVENUE, ccy), ccy, Side.DEBIT, command.grossMinor - command.taxMinor))
            }
            if (command.taxMinor > 0) add(JournalLine(account("TAX_PAYABLE:$ccy", AccountType.LIABILITY, ccy), ccy, Side.DEBIT, command.taxMinor))
            add(JournalLine(account("PAYMENT_CLEARING:${command.provider}:$ccy", AccountType.ASSET, ccy), ccy, Side.CREDIT, command.grossMinor))
        }
        val journal = ledger.post(
            JournalRequest("REVENUE:${command.provider}:${command.providerReference}", "revenue:${command.provider}:${command.providerReference}:${command.kind}",
                "${command.kind} of ${command.originalProviderReference}", recordedBy, lines),
        )
        val id = UUID.randomUUID()
        insertEntry(id, command.provider, command.providerReference, command.kind, original.source, original.id, original.accountId, original.planCode,
            original.territory, ccy, command.grossMinor, command.taxMinor, command.occurredAt, journal.id)

        jdbc.sql("update monetization.entitlements set valid_to = greatest(valid_from, least(valid_to, :at)) where source_ref = :ref")
            .param("at", Timestamp.from(command.occurredAt)).param("ref", "${command.provider}:${original.providerReference}")
            .update()
        return entryById(id)
    }

    fun existing(provider: String, reference: String, kind: RevenueKind): RevenueEntry? =
        jdbc.sql("select * from monetization.revenue_entries where provider = :p and provider_reference = :r and kind = :k")
            .param("p", provider).param("r", reference).param("k", kind.name)
            .query { rs, _ -> mapEntry(rs) }.optional().orElse(null)

    private fun entryById(id: UUID): RevenueEntry =
        jdbc.sql("select * from monetization.revenue_entries where id = :id").param("id", id).query { rs, _ -> mapEntry(rs) }.single()

    /** The active plan with this code; prices are always taken from here, never from a client. */
    fun activePlan(code: String): Plan = plan(code)

    private fun plan(code: String): Plan =
        jdbc.sql("select code, territory, currency, period_days, max_quality, price_minor from monetization.plans where code = :c and active")
            .param("c", code)
            .query { rs, _ ->
                Plan(rs.getString(1), rs.getString(2).trim(), CurrencyCode.of(rs.getString(3).trim()), rs.getInt(4), StreamQuality.valueOf(rs.getString(5)), rs.getLong(6))
            }
            .optional().orElseThrow { DomainException(ErrorCode.VALIDATION_FAILED, "Unknown or inactive plan $code") }

    private fun account(code: String, type: AccountType, ccy: CurrencyCode): UUID = ledger.openOrGet(code, code, type, ccy).id

    @Suppress("LongParameterList")
    private fun insertEntry(
        id: UUID, provider: String, reference: String, kind: RevenueKind, source: RevenueSource, originalId: UUID?, accountId: UUID?, planCode: String?,
        territory: String, ccy: CurrencyCode, gross: Long, tax: Long, occurredAt: Instant, journalId: UUID,
    ) {
        jdbc.sql(
            """
            insert into monetization.revenue_entries (id, provider, provider_reference, kind, source, original_entry_id, account_id, plan_code,
                territory, currency, gross_minor, tax_minor, occurred_at, journal_id)
            values (:id, :p, :r, :k, :s, :orig, :a, :plan, :t, :c, :g, :tax, :at, :j)
            """,
        )
            .param("id", id).param("p", provider).param("r", reference).param("k", kind.name).param("s", source.name).param("orig", originalId)
            .param("a", accountId).param("plan", planCode).param("t", territory).param("c", ccy.code).param("g", gross).param("tax", tax)
            .param("at", Timestamp.from(occurredAt)).param("j", journalId)
            .update()
    }

    private fun mapEntry(rs: java.sql.ResultSet) = RevenueEntry(
        id = rs.getObject("id", UUID::class.java),
        provider = rs.getString("provider"),
        providerReference = rs.getString("provider_reference"),
        kind = RevenueKind.valueOf(rs.getString("kind")),
        source = RevenueSource.valueOf(rs.getString("source")),
        accountId = rs.getObject("account_id", UUID::class.java),
        planCode = rs.getString("plan_code"),
        territory = rs.getString("territory").trim(),
        currency = CurrencyCode.of(rs.getString("currency").trim()),
        grossMinor = rs.getLong("gross_minor"),
        taxMinor = rs.getLong("tax_minor"),
        occurredAt = rs.getTimestamp("occurred_at").toInstant(),
        journalId = rs.getObject("journal_id", UUID::class.java),
    )
}
