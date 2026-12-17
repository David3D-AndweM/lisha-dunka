package com.lishadunka.payments

import com.lishadunka.finance.TaxCode
import com.lishadunka.finance.TaxService
import com.lishadunka.identity.Actor
import com.lishadunka.identity.AuditLog
import com.lishadunka.monetization.CaptureCommand
import com.lishadunka.monetization.RevenueService
import com.lishadunka.monetization.RevenueSource
import com.lishadunka.shared.CurrencyCode
import com.lishadunka.shared.DomainException
import com.lishadunka.shared.ErrorCode
import com.lishadunka.shared.ForbiddenException
import com.lishadunka.shared.Hashing
import com.lishadunka.shared.idempotencyKeyReused
import org.slf4j.LoggerFactory
import org.springframework.context.ApplicationEventPublisher
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

enum class CollectionStatus { INITIATED, PENDING, UNKNOWN, SUCCEEDED, FAILED, AMOUNT_MISMATCH }

/** What a collection pays for. Only subscriptions are booked as platform revenue (ticket money awaits TDS D-09). */
enum class CollectionPurpose { SUBSCRIPTION, TICKET_ORDER }

data class CollectionView(
    val id: UUID,
    val purpose: CollectionPurpose,
    /** Set for subscriptions only. */
    val planCode: String?,
    val provider: String,
    val amountMinor: Long,
    val currency: String,
    val payerHint: String,
    val status: CollectionStatus,
    val failureReason: String?,
)

/**
 * Published in the transaction that moves a collection to SUCCEEDED, FAILED or AMOUNT_MISMATCH, so a listener's
 * effects (ticket issuance, stock release) commit or roll back together with the payment state. May be published
 * again for the same collection (a repeated failure, or a success after a failure): listeners must be idempotent.
 */
/** [collectedMinor] and [collectedCurrency] are what the provider actually collected (SUCCEEDED and AMOUNT_MISMATCH). */
data class CollectionSettled(
    val collectionId: UUID,
    val purpose: CollectionPurpose,
    val status: CollectionStatus,
    val reason: String?,
    val collectedMinor: Long? = null,
    val collectedCurrency: String? = null,
)

/** What a refund needs to know about the payment it returns. */
data class CollectedPayment(val provider: String, val purpose: CollectionPurpose, val currency: String, val collectedMinor: Long)

/**
 * Checkout (TDS §12.1, §12.2). The amount comes from the plan or the ticket reservation, never the client. Our
 * collection id is the provider reference, so retries cannot double-charge. A timeout leaves the collection UNKNOWN
 * for the reconciler; it is never resubmitted under a new reference. Success is applied exactly once.
 */
@Service
class CheckoutService(
    private val jdbc: JdbcClient,
    private val providers: PaymentProviders,
    private val revenue: RevenueService,
    private val audit: AuditLog,
    private val events: ApplicationEventPublisher,
    private val tx: TransactionTemplate,
    private val fingerprints: PaymentFingerprints,
    private val tax: TaxService,
    private val cipher: FieldCipher,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** Subscription checkout: creates the collection, then asks the provider outside any transaction. */
    fun checkout(actor: Actor, planCode: String, providerId: String, payer: String, idempotencyKey: String): CollectionView {
        val normalizedPayer = normalizePayer(payer)
        requireProvider(providerId)
        val plan = revenue.activePlan(planCode)
        val payerHash = fingerprints.payer(normalizedPayer)
        val requestHash = Hashing.sha256Hex("${plan.code}|$providerId|$payerHash")
        val started = requireNotNull(
            tx.execute {
                existing(actor.accountId, idempotencyKey)?.let { (view, hash) ->
                    if (hash != requestHash) throw idempotencyKeyReused()
                    return@execute Started.Replay(view)
                }
                val id = UUID.randomUUID()
                insert(id, actor, NewCollection(CollectionPurpose.SUBSCRIPTION, plan.code, plan.territory, plan.currency, plan.priceMinor), providerId,
                    payerHash, normalizedPayer, idempotencyKey, requestHash)
                audit.succeeded(actor.accountId, "START_CHECKOUT", "COLLECTION", id.toString(), "${plan.code} via $providerId")
                Started.Created(id)
            },
        )
        val created = when (started) {
            is Started.Replay -> return started.view
            is Started.Created -> started.id
        }
        return submit(created, normalizedPayer)
    }

    /**
     * Creates the collection for a ticket order inside the caller's transaction, with the order id as reference, so
     * the order and its payment exist together or not at all. The caller then calls [submit] after committing.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun prepareTicketCollection(actor: Actor, orderId: UUID, amountMinor: Long, currency: CurrencyCode, providerId: String, payer: String) {
        require(amountMinor > 0) { "a collection needs a positive amount" }
        val normalizedPayer = normalizePayer(payer)
        requireProvider(providerId)
        val payerHash = fingerprints.payer(normalizedPayer)
        insert(orderId, actor, NewCollection(CollectionPurpose.TICKET_ORDER, null, null, currency, amountMinor), providerId, payerHash, normalizedPayer,
            "order:$orderId", Hashing.sha256Hex("$orderId|$providerId|$payerHash"))
        audit.succeeded(actor.accountId, "START_CHECKOUT", "COLLECTION", orderId.toString(), "ticket order via $providerId")
    }

    /**
     * Sends an INITIATED collection to its provider. Never call inside a transaction: provider calls must not hold
     * database locks. Anything other than INITIATED is returned unchanged (a retry never resubmits).
     */
    @Transactional(propagation = Propagation.NEVER)
    fun submit(id: UUID, payer: String): CollectionView {
        val current = view(id)
        if (current.status != CollectionStatus.INITIATED) return current
        val provider = requireProvider(current.provider)
        val description = if (current.purpose == CollectionPurpose.SUBSCRIPTION) "Lisha Dunka ${current.planCode}" else "Lisha Dunka tickets"
        val outcome = try {
            provider.requestCollection(CollectionRequest(id, current.amountMinor, CurrencyCode.of(current.currency), normalizePayer(payer), description))
        } catch (ex: ProviderOutcomeUnknownException) {
            log.warn("Collection {} outcome unknown; reconciler will query the provider", id, ex)
            null
        }
        tx.executeWithoutResult {
            val initiated = setOf(CollectionStatus.INITIATED)
            when (outcome) {
                is Submission.Accepted -> setStatus(id, CollectionStatus.PENDING, null, outcome.providerReference, onlyFrom = initiated)
                is Submission.Rejected -> settle(id, current.purpose, CollectionStatus.FAILED, outcome.reason, null, onlyFrom = initiated)
                null -> setStatus(id, CollectionStatus.UNKNOWN, null, null, onlyFrom = initiated)
            }
        }
        return view(id)
    }

    fun viewFor(actor: Actor, id: UUID): CollectionView {
        val owner = jdbc.sql("select account_id from payments.collections where id = :id").param("id", id).query(UUID::class.java).optional().orElse(null)
        if (owner != actor.accountId) throw ForbiddenException()
        return view(id)
    }

    /**
     * The single state transition for collections, used by webhooks and the reconciler alike. Idempotent: a
     * terminal success is never re-applied. A provider-reported success always wins over an earlier failure,
     * because the provider is authoritative about whether money moved.
     */
    @Transactional
    fun apply(reference: UUID, status: ProviderStatus): CollectionStatus? {
        val row = jdbc.sql(
            "select status, account_id, plan_code, provider, territory, currency, amount_minor, purpose from payments.collections where id = :id for update",
        )
            .param("id", reference)
            .query { rs, _ ->
                Row(CollectionStatus.valueOf(rs.getString(1)), rs.getObject(2, UUID::class.java), rs.getString(3), rs.getString(4), rs.getString(5)?.trim(),
                    rs.getString(6).trim(), rs.getLong(7), CollectionPurpose.valueOf(rs.getString(8)))
            }
            .optional().orElse(null) ?: return null
        jdbc.sql("update payments.collections set last_checked_at = now() where id = :id").param("id", reference).update()
        if (row.status == CollectionStatus.SUCCEEDED || row.status == CollectionStatus.AMOUNT_MISMATCH) return row.status

        return when (status) {
            is ProviderStatus.Succeeded -> succeeded(reference, row, status)
            is ProviderStatus.Failed -> settle(reference, row.purpose, CollectionStatus.FAILED, status.reason, null)
            ProviderStatus.NotFound -> settle(reference, row.purpose, CollectionStatus.FAILED, "provider has no record of the request", null)
            ProviderStatus.Pending -> {
                if (row.status == CollectionStatus.UNKNOWN || row.status == CollectionStatus.INITIATED) setStatus(reference, CollectionStatus.PENDING, null, null)
                CollectionStatus.PENDING
            }
        }
    }

    /**
     * A ticket sale is complete (tickets issued): the VAT contained in the order total moves from held funds to tax
     * payable (ADR 0003: prices are VAT-inclusive). Idempotent per order.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun recognizeTicketSale(orderId: UUID, currency: CurrencyCode, orderTotalMinor: Long, at: java.time.Instant) {
        val vat = TaxService.vatIncluded(orderTotalMinor, tax.rateAt(TaxCode.VAT, at))
        if (vat > 0) revenue.recordTicketSaleVat(orderId, currency, vat)
    }

    /** The payment a refund returns: who took it and what was actually collected. Null if nothing was collected. */
    fun collectedPayment(collectionId: UUID): CollectedPayment? =
        jdbc.sql("select provider, purpose, collected_currency, collected_minor from payments.collections where id = :id and collected_minor is not null")
            .param("id", collectionId)
            .query { rs, _ -> CollectedPayment(rs.getString(1), CollectionPurpose.valueOf(rs.getString(2)), rs.getString(3).trim(), rs.getLong(4)) }
            .optional().orElse(null)

    /** The payer's number, for paying a refund back. Null for payments taken before numbers were kept (V21). */
    fun refundDestination(collectionId: UUID): String? =
        jdbc.sql("select payer_ciphertext from payments.collections where id = :id").param("id", collectionId)
            .query(String::class.java).optional().orElse(null)?.let(cipher::decrypt)

    private fun succeeded(reference: UUID, row: Row, status: ProviderStatus.Succeeded): CollectionStatus {
        jdbc.sql("update payments.collections set collected_minor = :m, collected_currency = :c where id = :id")
            .param("m", status.amountMinor).param("c", status.currency.code).param("id", reference).update()
        if (row.purpose == CollectionPurpose.TICKET_ORDER && status.amountMinor > 0) {
            // Money that arrived is booked whatever happens to the order (issued, late, or under review).
            revenue.recordTicketFundsReceived(row.provider, status.providerReference, status.currency, status.amountMinor, "provider:${row.provider}")
        }
        if (status.amountMinor != row.amountMinor || status.currency.code != row.currency) {
            log.error("Collection {} reported {} {} but {} {} was expected", reference, status.amountMinor, status.currency, row.amountMinor, row.currency)
            settle(reference, row.purpose, CollectionStatus.AMOUNT_MISMATCH, "provider reported ${status.amountMinor} ${status.currency}", status.providerReference,
                collected = status)
            audit.succeeded(null, "COLLECTION_AMOUNT_MISMATCH", "COLLECTION", reference.toString(), "needs finance review")
            return CollectionStatus.AMOUNT_MISMATCH
        }
        if (row.purpose == CollectionPurpose.SUBSCRIPTION) {
            revenue.recordCapture(
                CaptureCommand(row.provider, status.providerReference, RevenueSource.SUBSCRIPTION, row.accountId, requireNotNull(row.planCode),
                    requireNotNull(row.territory), status.currency, status.amountMinor,
                    // Prices are VAT-inclusive (ADR 0003); the rate in force when the money was received applies.
                    TaxService.vatIncluded(status.amountMinor, tax.rateAt(TaxCode.VAT, status.occurredAt)), status.occurredAt),
                "provider:${row.provider}",
            )
        }
        settle(reference, row.purpose, CollectionStatus.SUCCEEDED, null, status.providerReference, collected = status)
        audit.succeeded(null, "COLLECTION_SUCCEEDED", "COLLECTION", reference.toString())
        return CollectionStatus.SUCCEEDED
    }

    private data class Row(
        val status: CollectionStatus,
        val accountId: UUID,
        val planCode: String?,
        val provider: String,
        val territory: String?,
        val currency: String,
        val amountMinor: Long,
        val purpose: CollectionPurpose,
    )

    private sealed interface Started {
        data class Created(val id: UUID) : Started
        data class Replay(val view: CollectionView) : Started
    }

    private data class NewCollection(val purpose: CollectionPurpose, val planCode: String?, val territory: String?, val currency: CurrencyCode, val amountMinor: Long)

    private fun insert(id: UUID, actor: Actor, c: NewCollection, providerId: String, payerHash: String, payer: String, key: String, requestHash: String) {
        jdbc.sql(
            """
            insert into payments.collections (id, account_id, purpose, plan_code, provider, territory, currency, amount_minor, payer_hash, payer_hint,
                payer_ciphertext, status, idempotency_key, request_hash)
            values (:id, :a, :purpose, :plan, :p, :t, :c, :amt, :ph, :hint, :pc, 'INITIATED', :key, :rh)
            """,
        )
            .param("id", id).param("a", actor.accountId).param("purpose", c.purpose.name).param("plan", c.planCode).param("p", providerId)
            .param("t", c.territory).param("c", c.currency.code).param("amt", c.amountMinor).param("ph", payerHash).param("hint", "…" + payer.takeLast(4))
            .param("pc", cipher.encrypt(payer)).param("key", key).param("rh", requestHash)
            .update()
    }

    /** Moves a collection to a final state and tells listeners, in this transaction. Returns [status]. */
    private fun settle(
        id: UUID,
        purpose: CollectionPurpose,
        status: CollectionStatus,
        reason: String?,
        providerReference: String?,
        onlyFrom: Set<CollectionStatus>? = null,
        collected: ProviderStatus.Succeeded? = null,
    ): CollectionStatus {
        if (setStatus(id, status, reason, providerReference, onlyFrom) > 0) {
            events.publishEvent(CollectionSettled(id, purpose, status, reason, collected?.amountMinor, collected?.currency?.code))
        }
        return status
    }

    private fun setStatus(id: UUID, status: CollectionStatus, reason: String?, providerReference: String?, onlyFrom: Set<CollectionStatus>? = null): Int {
        val guard = onlyFrom?.let { " and status in (${it.joinToString { s -> "'${s.name}'" }})" }.orEmpty()
        return jdbc.sql(
            "update payments.collections set status = :s, failure_reason = coalesce(:r, failure_reason), provider_reference = coalesce(:pr, provider_reference), updated_at = now() where id = :id$guard",
        )
            .param("s", status.name).param("r", reason).param("pr", providerReference).param("id", id).update()
    }

    private fun requireProvider(providerId: String): PaymentProvider =
        providers.find(providerId) ?: throw DomainException(ErrorCode.VALIDATION_FAILED, "Payment provider '$providerId' is not available")

    private fun existing(accountId: UUID, key: String): Pair<CollectionView, String>? =
        jdbc.sql("select id, request_hash from payments.collections where account_id = :a and idempotency_key = :k")
            .param("a", accountId).param("k", key)
            .query { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getString(2) }
            .optional().orElse(null)
            ?.let { (id, hash) -> view(id) to hash }

    private fun view(id: UUID): CollectionView =
        jdbc.sql("select id, purpose, plan_code, provider, amount_minor, currency, payer_hint, status, failure_reason from payments.collections where id = :id")
            .param("id", id)
            .query { rs, _ ->
                CollectionView(rs.getObject(1, UUID::class.java), CollectionPurpose.valueOf(rs.getString(2)), rs.getString(3), rs.getString(4), rs.getLong(5),
                    rs.getString(6).trim(), rs.getString(7), CollectionStatus.valueOf(rs.getString(8)), rs.getString(9))
            }
            .single()

    companion object {
        private val PAYER = Regex("^[A-Za-z0-9+_-]{6,32}$")

        /** The canonical payer form; throws IllegalArgumentException (a 400) when it is not a plausible wallet or account. */
        fun normalizePayer(payer: String): String =
            payer.trim().replace(" ", "").also { require(PAYER.matches(it)) { "payer must be 6-32 characters of digits, letters, '+', '-' or '_'" } }
    }
}
