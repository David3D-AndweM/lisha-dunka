package com.lishadunka.payments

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
import org.slf4j.LoggerFactory
import org.springframework.context.ApplicationEventPublisher
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

enum class RefundReason { UNDERPAYMENT, OVERPAYMENT_EXCESS, LATE_NO_STOCK }

enum class RefundStatus { PROPOSED, REJECTED, SUBMITTING, SUBMITTED, UNKNOWN, SUCCEEDED, FAILED }

data class RefundView(
    val id: UUID,
    val collectionId: UUID,
    val attempt: Int,
    val reason: RefundReason,
    val amountMinor: Long,
    val currency: String,
    val provider: String,
    val note: String,
    val status: RefundStatus,
    val decisionNote: String?,
    val failureReason: String?,
    val createdAt: Instant,
)

/** Published in the transaction that finished a refund (succeeded or failed), for the module that proposed it. */
data class RefundSettled(val refundId: UUID, val collectionId: UUID, val purpose: CollectionPurpose, val reason: RefundReason, val succeeded: Boolean)

/**
 * Refunds (ADR 0003, BP-10). The system [propose]s a refund with its amount and note; a finance user [decide]s;
 * an approved refund is paid back to the payer through the provider that took the payment. Ledger: on approval
 * TICKET_FUNDS_HELD → REFUND_TRANSIT; on success REFUND_TRANSIT → PAYMENT_CLEARING (the money has left the provider
 * wallet); on failure the transit journal is reversed. Unknown outcomes are queried, never resubmitted (BP-08).
 * Refunds for one payment can never add up to more than was collected.
 */
@Service
class RefundService(
    private val jdbc: JdbcClient,
    private val providers: PaymentProviders,
    private val checkout: CheckoutService,
    private val ledger: LedgerService,
    private val authorization: AuthorizationService,
    private val audit: AuditLog,
    private val events: ApplicationEventPublisher,
    private val tx: TransactionTemplate,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** Proposes a refund for a collected payment. Idempotent per (payment, reason): a repeat returns the first proposal. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun propose(collectionId: UUID, reason: RefundReason, amountMinor: Long, note: String): RefundView {
        require(amountMinor > 0) { "refund amount must be positive" }
        firstAttempt(collectionId, reason)?.let { return it }
        val payment = checkout.collectedPayment(collectionId) ?: throw DomainException(ErrorCode.CONFLICT, "Nothing was collected for this payment")
        lockAndCheckCeiling(collectionId, payment, amountMinor)
        return insert(collectionId, 1, reason, payment, amountMinor, note)
    }

    fun list(actor: Actor, status: RefundStatus?): List<RefundView> {
        authorization.require(actor, Permission.MANAGE_REFUNDS, ResourceRef.PLATFORM)
        return jdbc.sql("select * from payments.refunds where (:s::text is null or status = :s) order by created_at limit $LIST_LIMIT")
            .param("s", status?.name).query { rs, _ -> map(rs) }.list()
    }

    /** All refunds of one payment, oldest first. Internal: callers authorise access to the payment themselves. */
    fun forCollection(collectionId: UUID): List<RefundView> =
        jdbc.sql("select * from payments.refunds where collection_id = :c order by created_at, attempt").param("c", collectionId).query { rs, _ -> map(rs) }.list()

    /** Approve (pays the refund back now) or reject a proposed refund. A note explaining the decision is required. */
    fun decide(actor: Actor, refundId: UUID, approve: Boolean, note: String): RefundView {
        val submission = tx.execute { prepareDecision(actor, refundId, approve, note) } ?: return view(refundId)
        val outcome = try {
            providers.get(submission.provider).requestRefund(submission.request)
        } catch (ex: ProviderOutcomeUnknownException) {
            log.warn("Refund {} outcome unknown; the reconciler will query the provider", refundId, ex)
            null
        }
        tx.executeWithoutResult {
            when (outcome) {
                is Submission.Accepted -> transition(refundId, RefundStatus.SUBMITTED, from = RefundStatus.SUBMITTING, providerReference = outcome.providerReference)
                is Submission.Rejected -> fail(locked(refundId), outcome.reason)
                null -> transition(refundId, RefundStatus.UNKNOWN, from = RefundStatus.SUBMITTING)
            }
        }
        return view(refundId)
    }

    /** A FAILED refund can be proposed again (e.g. after the payer confirmed their number); it needs a new decision. */
    @Transactional
    fun repropose(actor: Actor, refundId: UUID, note: String): RefundView {
        authorization.require(actor, Permission.MANAGE_REFUNDS, ResourceRef.PLATFORM)
        requireNote(note)
        val failed = locked(refundId)
        if (failed.status != RefundStatus.FAILED) throw DomainException(ErrorCode.CONFLICT, "Only a failed refund can be proposed again; this one is ${failed.status}")
        val payment = checkout.collectedPayment(failed.collectionId) ?: throw DomainException(ErrorCode.CONFLICT, "Nothing was collected for this payment")
        lockAndCheckCeiling(failed.collectionId, payment, failed.amountMinor)
        val next = jdbc.sql("select coalesce(max(attempt), 0) + 1 from payments.refunds where collection_id = :c and reason = :r")
            .param("c", failed.collectionId).param("r", failed.reason.name).query(Int::class.java).single()
        val again = insert(failed.collectionId, next, failed.reason, payment, failed.amountMinor, failed.note)
        audit.succeeded(actor.accountId, "REFUND_REPROPOSED", "REFUND", again.id.toString(), "after failed ${failed.id}: ${note.trim()}")
        return again
    }

    /** Applies the provider's state; shared by webhooks and the reconciler. Idempotent. Null for an unknown refund. */
    @Transactional
    fun apply(reference: UUID, status: ProviderStatus): RefundStatus? {
        val refund = jdbc.sql("select * from payments.refunds where id = :id for update").param("id", reference).query { rs, _ -> map(rs) }
            .optional().orElse(null) ?: return null
        jdbc.sql("update payments.refunds set last_checked_at = now() where id = :id").param("id", reference).update()
        if (refund.status !in IN_FLIGHT) return refund.status
        return when (status) {
            is ProviderStatus.Succeeded -> succeeded(refund, status)
            is ProviderStatus.Failed -> fail(refund, status.reason).let { RefundStatus.FAILED }
            ProviderStatus.NotFound -> fail(refund, "provider has no record of the refund").let { RefundStatus.FAILED }
            ProviderStatus.Pending -> {
                if (refund.status != RefundStatus.SUBMITTED) transition(reference, RefundStatus.SUBMITTED)
                RefundStatus.SUBMITTED
            }
        }
    }

    private data class Prepared(val provider: String, val request: RefundRequest)

    private fun prepareDecision(actor: Actor, refundId: UUID, approve: Boolean, note: String): Prepared? {
        authorization.require(actor, Permission.MANAGE_REFUNDS, ResourceRef.PLATFORM)
        requireNote(note)
        val refund = locked(refundId)
        if (refund.status != RefundStatus.PROPOSED) throw DomainException(ErrorCode.CONFLICT, "Refund is ${refund.status}; only a proposed refund can be decided")
        if (!approve) {
            jdbc.sql("update payments.refunds set status = 'REJECTED', decided_by = :by, decision_note = :n, decided_at = now(), updated_at = now() where id = :id")
                .param("by", actor.accountId).param("n", note.trim()).param("id", refundId).update()
            audit.succeeded(actor.accountId, "REFUND_REJECTED", "REFUND", refundId.toString(), note.trim())
            return null
        }
        val destination = checkout.refundDestination(refund.collectionId)
            ?: throw DomainException(ErrorCode.CONFLICT, "The payer's number was not kept for this payment; refund it manually and record it in the ledger")
        val currency = CurrencyCode.of(refund.currency)
        val transit = ledger.post(
            JournalRequest(
                "REFUND:$refundId", "refund-transit:$refundId", "Refund ${refund.reason} via ${refund.provider}", actor.accountId.toString(),
                listOf(
                    JournalLine(account("TICKET_FUNDS_HELD:$currency", AccountType.LIABILITY, currency), currency, Side.DEBIT, refund.amountMinor),
                    JournalLine(transitAccount(refund.provider, currency), currency, Side.CREDIT, refund.amountMinor),
                ),
            ),
        )
        jdbc.sql(
            """
            update payments.refunds set status = 'SUBMITTING', decided_by = :by, decision_note = :n, decided_at = now(), transit_journal_id = :j, updated_at = now()
             where id = :id
            """,
        ).param("by", actor.accountId).param("n", note.trim()).param("j", transit.id).param("id", refundId).update()
        audit.succeeded(actor.accountId, "REFUND_APPROVED", "REFUND", refundId.toString(), "${refund.amountMinor} ${refund.currency}: ${note.trim()}")
        return Prepared(refund.provider, RefundRequest(refundId, refund.collectionId, refund.amountMinor, currency, destination, refund.note))
    }

    private fun succeeded(refund: RefundView, status: ProviderStatus.Succeeded): RefundStatus {
        if (status.amountMinor != refund.amountMinor || status.currency.code != refund.currency) {
            log.error("Refund {} reported {} {} but {} {} was sent", refund.id, status.amountMinor, status.currency, refund.amountMinor, refund.currency)
            transition(refund.id, RefundStatus.UNKNOWN, failureReason = "provider reported ${status.amountMinor} ${status.currency}; needs finance review")
            return RefundStatus.UNKNOWN
        }
        val currency = CurrencyCode.of(refund.currency)
        val settle = ledger.post(
            JournalRequest(
                "REFUND_SETTLED:${refund.id}", "refund-settle:${refund.id}", "Refund paid by ${refund.provider}", "provider:${refund.provider}",
                listOf(
                    JournalLine(transitAccount(refund.provider, currency), currency, Side.DEBIT, refund.amountMinor),
                    JournalLine(account("PAYMENT_CLEARING:${refund.provider}:$currency", AccountType.ASSET, currency), currency, Side.CREDIT, refund.amountMinor),
                ),
            ),
        )
        jdbc.sql("update payments.refunds set status = 'SUCCEEDED', settle_journal_id = :j, provider_reference = :pr, updated_at = now() where id = :id")
            .param("j", settle.id).param("pr", status.providerReference).param("id", refund.id).update()
        audit.succeeded(null, "REFUND_SUCCEEDED", "REFUND", refund.id.toString())
        publish(refund, succeeded = true)
        return RefundStatus.SUCCEEDED
    }

    private fun fail(refund: RefundView, reason: String) {
        val transitId = jdbc.sql("select transit_journal_id from payments.refunds where id = :id").param("id", refund.id).query(UUID::class.java).optional().orElse(null)
        val reversal = transitId?.let { ledger.reverse(it, "Refund ${refund.id} failed: $reason", "system", "refund-reversal:${refund.id}") }
        jdbc.sql("update payments.refunds set status = 'FAILED', failure_reason = :r, reversal_journal_id = :j, updated_at = now() where id = :id")
            .param("r", reason.take(MAX_TEXT)).param("j", reversal?.id).param("id", refund.id).update()
        audit.succeeded(null, "REFUND_FAILED", "REFUND", refund.id.toString(), reason.take(MAX_TEXT))
        publish(refund, succeeded = false)
    }

    private fun publish(refund: RefundView, succeeded: Boolean) {
        val purpose = checkout.collectedPayment(refund.collectionId)?.purpose ?: return
        events.publishEvent(RefundSettled(refund.id, refund.collectionId, purpose, refund.reason, succeeded))
    }

    /**
     * Serialises refunds of one payment and refuses any that would return more than was collected. The lock is taken
     * on the collection, not on payments.refunds, because the rows being counted may not exist yet; every path that
     * creates a refund must come through here, or the ceiling stops being enforced.
     */
    private fun lockAndCheckCeiling(collectionId: UUID, payment: CollectedPayment, amountMinor: Long) {
        jdbc.sql("select id from payments.collections where id = :id for update").param("id", collectionId).query().singleRow()
        val committed = jdbc.sql("select coalesce(sum(amount_minor), 0) from payments.refunds where collection_id = :c and status not in ('REJECTED', 'FAILED')")
            .param("c", collectionId).query(Long::class.java).single()
        if (committed + amountMinor > payment.collectedMinor) {
            throw DomainException(ErrorCode.CONFLICT, "Refunds would exceed the ${payment.collectedMinor} ${payment.currency} collected")
        }
    }

    private fun insert(collectionId: UUID, attempt: Int, reason: RefundReason, payment: CollectedPayment, amountMinor: Long, note: String): RefundView {
        val id = UUID.randomUUID()
        jdbc.sql(
            """
            insert into payments.refunds (id, collection_id, attempt, provider, currency, amount_minor, reason, note, status)
            values (:id, :c, :a, :p, :cur, :amt, :r, :n, 'PROPOSED')
            """,
        )
            .param("id", id).param("c", collectionId).param("a", attempt).param("p", payment.provider).param("cur", payment.currency)
            .param("amt", amountMinor).param("r", reason.name).param("n", note.trim().take(NOTE_LIMIT)).update()
        audit.succeeded(null, "REFUND_PROPOSED", "REFUND", id.toString(), "$reason $amountMinor ${payment.currency} for payment $collectionId")
        return view(id)
    }

    private fun firstAttempt(collectionId: UUID, reason: RefundReason): RefundView? =
        jdbc.sql("select * from payments.refunds where collection_id = :c and reason = :r and attempt = 1")
            .param("c", collectionId).param("r", reason.name).query { rs, _ -> map(rs) }.optional().orElse(null)

    private fun transition(id: UUID, status: RefundStatus, from: RefundStatus? = null, providerReference: String? = null, failureReason: String? = null) {
        jdbc.sql(
            """
            update payments.refunds set status = :s, provider_reference = coalesce(:pr, provider_reference),
                   failure_reason = coalesce(:fr, failure_reason), updated_at = now()
             where id = :id and (:from::text is null or status = :from)
            """,
        ).param("s", status.name).param("pr", providerReference).param("fr", failureReason).param("id", id).param("from", from?.name).update()
    }

    private fun requireNote(note: String) {
        if (note.isBlank() || note.length > MAX_TEXT) throw DomainException(ErrorCode.VALIDATION_FAILED, "A note (up to $MAX_TEXT characters) explaining the decision is required")
    }

    private fun view(id: UUID): RefundView = jdbc.sql("select * from payments.refunds where id = :id").param("id", id).query { rs, _ -> map(rs) }
        .optional().orElseThrow { NotFoundException("Refund") }

    private fun locked(id: UUID): RefundView = jdbc.sql("select * from payments.refunds where id = :id for update").param("id", id).query { rs, _ -> map(rs) }
        .optional().orElseThrow { NotFoundException("Refund") }

    private fun account(code: String, type: AccountType, currency: CurrencyCode) = ledger.openOrGet(code, code, type, currency).id

    private fun transitAccount(provider: String, currency: CurrencyCode) = account("REFUND_TRANSIT:$provider:$currency", AccountType.LIABILITY, currency)

    private fun map(rs: ResultSet) = RefundView(
        rs.getObject("id", UUID::class.java), rs.getObject("collection_id", UUID::class.java), rs.getInt("attempt"),
        RefundReason.valueOf(rs.getString("reason")), rs.getLong("amount_minor"), rs.getString("currency").trim(), rs.getString("provider"),
        rs.getString("note"), RefundStatus.valueOf(rs.getString("status")), rs.getString("decision_note"), rs.getString("failure_reason"),
        rs.getTimestamp("created_at").toInstant(),
    )

    private companion object {
        val IN_FLIGHT = setOf(RefundStatus.SUBMITTING, RefundStatus.SUBMITTED, RefundStatus.UNKNOWN)
        const val NOTE_LIMIT = 160
        const val MAX_TEXT = 500
        const val LIST_LIMIT = 200
    }
}
