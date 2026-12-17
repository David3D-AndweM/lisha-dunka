package com.lishadunka.payments

import com.lishadunka.finance.AccountType
import com.lishadunka.finance.JournalLine
import com.lishadunka.finance.JournalRequest
import com.lishadunka.finance.LedgerService
import com.lishadunka.finance.TaxCode
import com.lishadunka.finance.TaxService
import com.lishadunka.finance.Side
import com.lishadunka.identity.Actor
import com.lishadunka.identity.AuditLog
import com.lishadunka.identity.AuthorizationService
import com.lishadunka.identity.Permission
import com.lishadunka.identity.ResourceRef
import com.lishadunka.rights.RightsService
import com.lishadunka.shared.CurrencyCode
import com.lishadunka.shared.DomainException
import com.lishadunka.shared.ErrorCode
import com.lishadunka.shared.ForbiddenException
import com.lishadunka.shared.NotFoundException
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.util.UUID

enum class PayoutStatus { REQUESTED, REVIEWED, SUBMITTING, SUBMITTED, UNKNOWN, SETTLED, FAILED, REJECTED }

/**
 * [amountMinor] is the gross taken from the payee's balance; [withholdingMinor] is the tax owed to the authority and
 * [netMinor] what is actually sent (ADR 0003). Both are null until the payout is approved.
 */
data class PayoutView(
    val id: UUID,
    val partyId: UUID,
    val currency: String,
    val amountMinor: Long,
    val status: PayoutStatus,
    val failureReason: String?,
    val withholdingMinor: Long? = null,
    val netMinor: Long? = null,
)

/**
 * Payee payouts (TDS §10.4, BP-08, §21.3 separation of duties).
 *
 *   REQUESTED  payee asks; amount <= ledger payable minus other open requests; >= configured minimum
 *   REVIEWED   finance operator (not the payee) checks it
 *   SUBMITTING finance controller (neither payee nor reviewer) approves; funds move to transit in the ledger:
 *                Dr ARTIST_PAYABLE:{party}:{ccy} / Cr PAYOUT_CLEARING:{provider}:{ccy}
 *   SUBMITTED  provider accepted; UNKNOWN if the call timed out (queried later, never resubmitted)
 *   SETTLED    provider confirmed:  Dr PAYOUT_CLEARING / Cr BANK:{provider}:{ccy}
 *   FAILED     provider refused or has no record: the transit journal is reversed, funds return to payable
 */
@Service
class PayoutService(
    private val jdbc: JdbcClient,
    private val beneficiaries: BeneficiaryService,
    private val providers: PaymentProviders,
    private val ledger: LedgerService,
    private val rights: RightsService,
    private val authorization: AuthorizationService,
    private val audit: AuditLog,
    private val properties: PaymentsProperties,
    private val tx: TransactionTemplate,
    private val tax: TaxService,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Transactional
    fun request(actor: Actor, partyId: UUID, currency: CurrencyCode, amountMinor: Long, idempotencyKey: String): PayoutView {
        if (partyId !in rights.partiesOf(actor.accountId)) {
            audit.denied(actor.accountId, "REQUEST_PAYOUT", "RIGHTS_PARTY", partyId.toString())
            throw ForbiddenException()
        }
        existingRequest(actor.accountId, idempotencyKey)?.let { prior ->
            if (prior.partyId != partyId || prior.amountMinor != amountMinor || prior.currency != currency.code) throw com.lishadunka.shared.idempotencyKeyReused()
            return prior
        }
        val minimum = properties.payoutMinimums[currency.code]
            ?: throw DomainException(ErrorCode.POLICY_NOT_APPROVED, "Payouts in $currency are not enabled (no approved minimum)")
        if (amountMinor < minimum) throw DomainException(ErrorCode.VALIDATION_FAILED, "The minimum payout is $minimum ${currency.code} minor units")
        val beneficiary = beneficiaries.payable(partyId, currency)
            ?: throw DomainException(ErrorCode.CONFLICT, "No verified beneficiary for this party in $currency")

        // Serialize payout requests per party and currency so concurrent requests cannot overdraw.
        jdbc.sql("select pg_advisory_xact_lock(hashtextextended(:k, 0))").param("k", "payout:$partyId:$currency").query().singleRow()
        val available = availableMinor(partyId, currency)
        if (amountMinor > available) throw DomainException(ErrorCode.CONFLICT, "Amount exceeds the available balance ($available)", mapOf("availableMinor" to available.toString()))

        val id = UUID.randomUUID()
        jdbc.sql(
            """
            insert into payments.payouts (id, party_id, beneficiary_id, requested_by, provider, currency, amount_minor, status, idempotency_key)
            values (:id, :party, :b, :by, :p, :c, :amt, 'REQUESTED', :key)
            """,
        )
            .param("id", id).param("party", partyId).param("b", beneficiary.id).param("by", actor.accountId).param("p", beneficiary.provider)
            .param("c", currency.code).param("amt", amountMinor).param("key", idempotencyKey)
            .update()
        audit.succeeded(actor.accountId, "REQUEST_PAYOUT", "PAYOUT", id.toString(), "$amountMinor $currency")
        return view(id)
    }

    /** Ledger payable less amounts already committed to open requests that have not yet moved to transit. */
    fun availableMinor(partyId: UUID, currency: CurrencyCode): Long {
        val payable = ledger.balance(payableAccount(partyId, currency)).amountMinor
        val committed = jdbc.sql("select coalesce(sum(amount_minor), 0) from payments.payouts where party_id = :p and currency = :c and status in ('REQUESTED', 'REVIEWED')")
            .param("p", partyId).param("c", currency.code).query(Long::class.java).single()
        return payable - committed
    }

    @Transactional
    fun review(actor: Actor, payoutId: UUID, approve: Boolean, reason: String): PayoutView {
        authorization.require(actor, Permission.MANAGE_PAYOUTS, ResourceRef.PLATFORM)
        require(reason.isNotBlank() && reason.length <= 1000) { "a reason is required" }
        val payout = locked(payoutId)
        if (payout.status != PayoutStatus.REQUESTED) throw DomainException(ErrorCode.CONFLICT, "Payout is ${payout.status}")
        if (payout.requestedBy == actor.accountId) throw DomainException(ErrorCode.FORBIDDEN, "A payee cannot review their own payout")
        val next = if (approve) PayoutStatus.REVIEWED else PayoutStatus.REJECTED
        jdbc.sql("update payments.payouts set status = :s, reviewed_by = :by, failure_reason = :r, updated_at = now() where id = :id")
            .param("s", next.name).param("by", actor.accountId).param("r", if (approve) null else reason).param("id", payoutId).update()
        audit.succeeded(actor.accountId, "PAYOUT_$next", "PAYOUT", payoutId.toString(), reason)
        return view(payoutId)
    }

    /** Second approver releases the payout: funds move to transit, then the provider is called outside any transaction. */
    fun approveAndSubmit(actor: Actor, payoutId: UUID): PayoutView {
        // Null means the payout was rejected during preparation; that rejection is committed, not rolled back.
        val submission = tx.execute { prepareSubmission(actor, payoutId) } ?: return view(payoutId)
        val outcome = try {
            providers.get(submission.beneficiary.provider).requestPayout(
                PayoutRequest(payoutId, submission.netMinor, submission.beneficiary.currency, submission.beneficiary.destination, "Lisha Dunka royalties"),
            )
        } catch (ex: ProviderOutcomeUnknownException) {
            log.warn("Payout {} outcome unknown; reconciler will query the provider", payoutId, ex)
            null
        }
        tx.executeWithoutResult {
            when (outcome) {
                is Submission.Accepted -> transition(payoutId, PayoutStatus.SUBMITTED, null, outcome.providerReference, from = PayoutStatus.SUBMITTING)
                is Submission.Rejected -> fail(locked(payoutId), outcome.reason)
                null -> transition(payoutId, PayoutStatus.UNKNOWN, null, null, from = PayoutStatus.SUBMITTING)
            }
        }
        return view(payoutId)
    }

    private data class Prepared(val beneficiary: PayableBeneficiary, val netMinor: Long)

    private fun prepareSubmission(actor: Actor, payoutId: UUID): Prepared? {
        authorization.require(actor, Permission.APPROVE_PAYOUTS, ResourceRef.PLATFORM)
        val payout = locked(payoutId)
        if (payout.status != PayoutStatus.REVIEWED) throw DomainException(ErrorCode.CONFLICT, "Payout is ${payout.status}; it must be REVIEWED")
        if (actor.accountId == payout.requestedBy || actor.accountId == payout.reviewedBy) {
            throw DomainException(ErrorCode.FORBIDDEN, "The approver must differ from the payee and the reviewer")
        }
        val beneficiary = beneficiaries.byId(payout.beneficiaryId)
        val currency = CurrencyCode.of(payout.currency)
        // The payable may have shrunk since the request (e.g. a royalty correction); never send money that is not owed.
        val payable = ledger.balance(payableAccount(payout.partyId, currency)).amountMinor
        if (payout.amountMinor > payable) {
            transition(payoutId, PayoutStatus.REJECTED, "payable balance fell below the requested amount", null)
            audit.succeeded(actor.accountId, "PAYOUT_REJECTED", "PAYOUT", payoutId.toString(), "payable $payable < ${payout.amountMinor}")
            return null
        }
        // Withholding (ADR 0003): the whole gross leaves the payee's balance; the tax is owed onward, the net is sent.
        val rate = if (beneficiary.taxResidency == TaxResidency.RESIDENT) TaxCode.WHT_RESIDENT else TaxCode.WHT_NON_RESIDENT
        val withholding = TaxService.withholding(payout.amountMinor, tax.rateAt(rate, clock.instant()))
        val net = payout.amountMinor - withholding
        if (net <= 0) throw DomainException(ErrorCode.VALIDATION_FAILED, "Withholding would leave nothing to pay out")
        val transit = ledger.post(
            JournalRequest(
                "PAYOUT:$payoutId", "payout-transit:$payoutId", "Payout to ${beneficiary.provider} for party ${payout.partyId}", actor.accountId.toString(),
                buildList {
                    add(JournalLine(payableAccount(payout.partyId, currency), currency, Side.DEBIT, payout.amountMinor))
                    add(JournalLine(clearingAccount(beneficiary.provider, currency), currency, Side.CREDIT, net))
                    if (withholding > 0) {
                        add(JournalLine(ledger.openOrGet("WHT_PAYABLE:$currency", "WHT_PAYABLE:$currency", AccountType.LIABILITY, currency).id, currency, Side.CREDIT, withholding))
                    }
                },
            ),
        )
        jdbc.sql(
            """
            update payments.payouts set status = 'SUBMITTING', approved_by = :by, transit_journal_id = :j,
                   withholding_minor = :wht, net_minor = :net, updated_at = now()
             where id = :id
            """,
        ).param("by", actor.accountId).param("j", transit.id).param("wht", withholding).param("net", net).param("id", payoutId).update()
        audit.succeeded(actor.accountId, "PAYOUT_APPROVED", "PAYOUT", payoutId.toString(), "gross ${payout.amountMinor}, withheld $withholding (${rate.name}), net $net")
        return Prepared(beneficiary, net)
    }

    /** Single state transition for provider outcomes, shared by webhooks and the reconciler. Idempotent. */
    @Transactional
    fun apply(reference: UUID, status: ProviderStatus): PayoutStatus? {
        val payout = jdbc.sql("select * from payments.payouts where id = :id for update").param("id", reference).query { rs, _ -> mapRow(rs) }
            .optional().orElse(null) ?: return null
        jdbc.sql("update payments.payouts set last_checked_at = now() where id = :id").param("id", reference).update()
        if (payout.status !in setOf(PayoutStatus.SUBMITTING, PayoutStatus.SUBMITTED, PayoutStatus.UNKNOWN)) return payout.status

        return when (status) {
            is ProviderStatus.Succeeded -> {
                val sent = payout.netMinor ?: payout.amountMinor
                if (status.amountMinor != sent || status.currency.code != payout.currency) {
                    log.error("Payout {} settled for {} {} but {} {} was sent", reference, status.amountMinor, status.currency, sent, payout.currency)
                    transition(reference, PayoutStatus.UNKNOWN, "provider reported ${status.amountMinor} ${status.currency}; needs finance review", status.providerReference)
                    return PayoutStatus.UNKNOWN
                }
                val currency = CurrencyCode.of(payout.currency)
                val settle = ledger.post(
                    JournalRequest(
                        "PAYOUT:$reference", "payout-settle:$reference", "Payout settled by ${payout.provider}", "provider:${payout.provider}",
                        listOf(
                            JournalLine(clearingAccount(payout.provider, currency), currency, Side.DEBIT, sent),
                            JournalLine(ledger.openOrGet("BANK:${payout.provider}:$currency", "BANK:${payout.provider}:$currency", AccountType.ASSET, currency).id, currency, Side.CREDIT, sent),
                        ),
                    ),
                )
                jdbc.sql("update payments.payouts set status = 'SETTLED', settle_journal_id = :j, provider_reference = :pr, updated_at = now() where id = :id")
                    .param("j", settle.id).param("pr", status.providerReference).param("id", reference).update()
                audit.succeeded(null, "PAYOUT_SETTLED", "PAYOUT", reference.toString())
                PayoutStatus.SETTLED
            }
            is ProviderStatus.Failed -> fail(payout, status.reason).let { PayoutStatus.FAILED }
            ProviderStatus.NotFound -> fail(payout, "provider has no record of the payout").let { PayoutStatus.FAILED }
            ProviderStatus.Pending -> {
                if (payout.status == PayoutStatus.UNKNOWN || payout.status == PayoutStatus.SUBMITTING) transition(reference, PayoutStatus.SUBMITTED, null, null)
                PayoutStatus.SUBMITTED
            }
        }
    }

    private fun fail(payout: Row, reason: String) {
        val reversal = payout.transitJournalId?.let { ledger.reverse(it, "Payout ${payout.id} failed: $reason", "system", "payout-reversal:${payout.id}") }
        jdbc.sql("update payments.payouts set status = 'FAILED', failure_reason = :r, reversal_journal_id = :j, updated_at = now() where id = :id")
            .param("r", reason.take(500)).param("j", reversal?.id).param("id", payout.id).update()
        audit.succeeded(null, "PAYOUT_FAILED", "PAYOUT", payout.id.toString(), reason)
    }

    fun view(id: UUID): PayoutView = locked(id, lock = false)
        .let { PayoutView(it.id, it.partyId, it.currency, it.amountMinor, it.status, it.failureReason, it.withholdingMinor, it.netMinor) }

    fun viewFor(actor: Actor, id: UUID): PayoutView {
        val payout = locked(id, lock = false)
        val isFinance = authorization.isAllowed(actor, Permission.MANAGE_PAYOUTS, ResourceRef.PLATFORM) || authorization.isAllowed(actor, Permission.APPROVE_PAYOUTS, ResourceRef.PLATFORM)
        if (payout.requestedBy != actor.accountId && !isFinance) throw ForbiddenException()
        return view(id)
    }

    private data class Row(
        val id: UUID, val partyId: UUID, val beneficiaryId: UUID, val requestedBy: UUID, val reviewedBy: UUID?, val provider: String, val currency: String,
        val amountMinor: Long, val status: PayoutStatus, val failureReason: String?, val transitJournalId: UUID?,
        val withholdingMinor: Long?, val netMinor: Long?,
    )

    private fun locked(id: UUID, lock: Boolean = true): Row =
        jdbc.sql("select * from payments.payouts where id = :id" + if (lock) " for update" else "")
            .param("id", id).query { rs, _ -> mapRow(rs) }.optional().orElseThrow { NotFoundException("Payout") }

    private fun mapRow(rs: java.sql.ResultSet) = Row(
        rs.getObject("id", UUID::class.java), rs.getObject("party_id", UUID::class.java), rs.getObject("beneficiary_id", UUID::class.java),
        rs.getObject("requested_by", UUID::class.java), rs.getObject("reviewed_by", UUID::class.java), rs.getString("provider"), rs.getString("currency").trim(),
        rs.getLong("amount_minor"), PayoutStatus.valueOf(rs.getString("status")), rs.getString("failure_reason"), rs.getObject("transit_journal_id", UUID::class.java),
        rs.getObject("withholding_minor", Long::class.javaObjectType), rs.getObject("net_minor", Long::class.javaObjectType),
    )

    private fun transition(id: UUID, status: PayoutStatus, reason: String?, providerReference: String?, from: PayoutStatus? = null) {
        val guard = from?.let { " and status = '${it.name}'" }.orEmpty()
        jdbc.sql("update payments.payouts set status = :s, failure_reason = coalesce(:r, failure_reason), provider_reference = coalesce(:pr, provider_reference), updated_at = now() where id = :id$guard")
            .param("s", status.name).param("r", reason).param("pr", providerReference).param("id", id).update()
    }

    private fun existingRequest(accountId: UUID, key: String): PayoutView? =
        jdbc.sql("select id from payments.payouts where requested_by = :a and idempotency_key = :k").param("a", accountId).param("k", key)
            .query(UUID::class.java).optional().orElse(null)?.let(::view)

    private fun payableAccount(partyId: UUID, currency: CurrencyCode) =
        ledger.openOrGet("ARTIST_PAYABLE:$partyId:$currency", "Royalty payable to $partyId ($currency)", AccountType.LIABILITY, currency).id

    private fun clearingAccount(provider: String, currency: CurrencyCode) =
        ledger.openOrGet("PAYOUT_CLEARING:$provider:$currency", "Payouts in transit via $provider ($currency)", AccountType.LIABILITY, currency).id
}
