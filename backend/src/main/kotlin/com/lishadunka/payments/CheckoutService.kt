package com.lishadunka.payments

import com.lishadunka.identity.Actor
import com.lishadunka.identity.AuditLog
import com.lishadunka.monetization.CaptureCommand
import com.lishadunka.monetization.Plan
import com.lishadunka.monetization.RevenueService
import com.lishadunka.monetization.RevenueSource
import com.lishadunka.shared.DomainException
import com.lishadunka.shared.ErrorCode
import com.lishadunka.shared.ForbiddenException
import com.lishadunka.shared.Hashing
import com.lishadunka.shared.idempotencyKeyReused
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

enum class CollectionStatus { INITIATED, PENDING, UNKNOWN, SUCCEEDED, FAILED, AMOUNT_MISMATCH }

data class CollectionView(
    val id: UUID,
    val planCode: String,
    val provider: String,
    val amountMinor: Long,
    val currency: String,
    val payerHint: String,
    val status: CollectionStatus,
    val failureReason: String?,
)

/**
 * Subscription checkout (TDS §12.1). The price comes from the plan, never the client. Our collection id is the
 * provider reference, so retries cannot double-charge. A timeout leaves the collection UNKNOWN for the reconciler;
 * it is never resubmitted under a new reference. Success is applied exactly once and records the revenue capture,
 * which in turn grants the entitlement.
 */
@Service
class CheckoutService(
    private val jdbc: JdbcClient,
    private val providers: PaymentProviders,
    private val revenue: RevenueService,
    private val audit: AuditLog,
    private val tx: TransactionTemplate,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun checkout(actor: Actor, planCode: String, providerId: String, payer: String, idempotencyKey: String): CollectionView {
        val normalizedPayer = payer.trim().replace(" ", "")
        require(PAYER.matches(normalizedPayer)) { "payer must be 6-32 characters of digits, letters, '+', '-' or '_'" }
        val provider = providers.find(providerId) ?: throw DomainException(ErrorCode.VALIDATION_FAILED, "Payment provider '$providerId' is not available")
        val plan = revenue.activePlan(planCode)
        val payerHash = Hashing.sha256Hex("payer:$normalizedPayer")
        val requestHash = Hashing.sha256Hex("${plan.code}|$providerId|$payerHash")

        val started = requireNotNull(tx.execute { start(actor, plan, providerId, payerHash, normalizedPayer, idempotencyKey, requestHash) })
        val id = when (started) {
            is Started.Replay -> return started.view
            is Started.Created -> started.id
        }

        val outcome = try {
            provider.requestCollection(CollectionRequest(id, plan.priceMinor, plan.currency, normalizedPayer, "Lisha Dunka ${plan.code}"))
        } catch (ex: ProviderOutcomeUnknownException) {
            log.warn("Collection {} outcome unknown; reconciler will query the provider", id, ex)
            null
        }
        tx.executeWithoutResult {
            when (outcome) {
                is Submission.Accepted -> setStatus(id, CollectionStatus.PENDING, null, outcome.providerReference, onlyFrom = setOf(CollectionStatus.INITIATED))
                is Submission.Rejected -> setStatus(id, CollectionStatus.FAILED, outcome.reason, null, onlyFrom = setOf(CollectionStatus.INITIATED))
                null -> setStatus(id, CollectionStatus.UNKNOWN, null, null, onlyFrom = setOf(CollectionStatus.INITIATED))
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
        val row = jdbc.sql("select status, account_id, plan_code, provider, territory, currency, amount_minor from payments.collections where id = :id for update")
            .param("id", reference)
            .query { rs, _ -> Row(CollectionStatus.valueOf(rs.getString(1)), rs.getObject(2, UUID::class.java), rs.getString(3), rs.getString(4), rs.getString(5).trim(), rs.getString(6).trim(), rs.getLong(7)) }
            .optional().orElse(null) ?: return null
        jdbc.sql("update payments.collections set last_checked_at = now() where id = :id").param("id", reference).update()
        if (row.status == CollectionStatus.SUCCEEDED || row.status == CollectionStatus.AMOUNT_MISMATCH) return row.status

        return when (status) {
            is ProviderStatus.Succeeded -> {
                if (status.amountMinor != row.amountMinor || status.currency.code != row.currency) {
                    log.error("Collection {} reported {} {} but {} {} was expected", reference, status.amountMinor, status.currency, row.amountMinor, row.currency)
                    setStatus(reference, CollectionStatus.AMOUNT_MISMATCH, "provider reported ${status.amountMinor} ${status.currency}", status.providerReference)
                    audit.succeeded(null, "COLLECTION_AMOUNT_MISMATCH", "COLLECTION", reference.toString(), "needs finance review")
                    return CollectionStatus.AMOUNT_MISMATCH
                }
                revenue.recordCapture(
                    CaptureCommand(row.provider, status.providerReference, RevenueSource.SUBSCRIPTION, row.accountId, row.planCode, row.territory,
                        status.currency, status.amountMinor, 0, status.occurredAt),
                    "provider:${row.provider}",
                )
                setStatus(reference, CollectionStatus.SUCCEEDED, null, status.providerReference)
                audit.succeeded(null, "COLLECTION_SUCCEEDED", "COLLECTION", reference.toString())
                CollectionStatus.SUCCEEDED
            }
            is ProviderStatus.Failed -> setStatus(reference, CollectionStatus.FAILED, status.reason, null).let { CollectionStatus.FAILED }
            ProviderStatus.NotFound -> setStatus(reference, CollectionStatus.FAILED, "provider has no record of the request", null).let { CollectionStatus.FAILED }
            ProviderStatus.Pending -> {
                if (row.status == CollectionStatus.UNKNOWN || row.status == CollectionStatus.INITIATED) setStatus(reference, CollectionStatus.PENDING, null, null)
                CollectionStatus.PENDING
            }
        }
    }

    private data class Row(val status: CollectionStatus, val accountId: UUID, val planCode: String, val provider: String, val territory: String, val currency: String, val amountMinor: Long)

    private sealed interface Started {
        data class Created(val id: UUID) : Started
        data class Replay(val view: CollectionView) : Started
    }

    private fun start(actor: Actor, plan: Plan, providerId: String, payerHash: String, payer: String, key: String, requestHash: String): Started {
        existing(actor.accountId, key)?.let { (view, hash) ->
            if (hash != requestHash) throw idempotencyKeyReused()
            return Started.Replay(view)
        }
        val id = UUID.randomUUID()
        jdbc.sql(
            """
            insert into payments.collections (id, account_id, plan_code, provider, territory, currency, amount_minor, payer_hash, payer_hint,
                status, idempotency_key, request_hash)
            values (:id, :a, :plan, :p, :t, :c, :amt, :ph, :hint, 'INITIATED', :key, :rh)
            """,
        )
            .param("id", id).param("a", actor.accountId).param("plan", plan.code).param("p", providerId).param("t", plan.territory)
            .param("c", plan.currency.code).param("amt", plan.priceMinor).param("ph", payerHash).param("hint", "…" + payer.takeLast(4))
            .param("key", key).param("rh", requestHash)
            .update()
        audit.succeeded(actor.accountId, "START_CHECKOUT", "COLLECTION", id.toString(), "${plan.code} via $providerId")
        return Started.Created(id)
    }

    private fun setStatus(id: UUID, status: CollectionStatus, reason: String?, providerReference: String?, onlyFrom: Set<CollectionStatus>? = null) {
        val guard = onlyFrom?.let { " and status in (${it.joinToString { s -> "'${s.name}'" }})" }.orEmpty()
        jdbc.sql("update payments.collections set status = :s, failure_reason = coalesce(:r, failure_reason), provider_reference = coalesce(:pr, provider_reference), updated_at = now() where id = :id$guard")
            .param("s", status.name).param("r", reason).param("pr", providerReference).param("id", id).update()
    }

    private fun existing(accountId: UUID, key: String): Pair<CollectionView, String>? =
        jdbc.sql("select id, request_hash from payments.collections where account_id = :a and idempotency_key = :k")
            .param("a", accountId).param("k", key)
            .query { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getString(2) }
            .optional().orElse(null)
            ?.let { (id, hash) -> view(id) to hash }

    private fun view(id: UUID): CollectionView =
        jdbc.sql("select id, plan_code, provider, amount_minor, currency, payer_hint, status, failure_reason from payments.collections where id = :id")
            .param("id", id)
            .query { rs, _ ->
                CollectionView(rs.getObject(1, UUID::class.java), rs.getString(2), rs.getString(3), rs.getLong(4), rs.getString(5).trim(), rs.getString(6),
                    CollectionStatus.valueOf(rs.getString(7)), rs.getString(8))
            }
            .single()

    private companion object {
        val PAYER = Regex("^[A-Za-z0-9+_-]{6,32}$")
    }
}
