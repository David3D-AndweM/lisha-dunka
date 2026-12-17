package com.lishadunka.payments

import com.lishadunka.shared.DomainException
import com.lishadunka.shared.ErrorCode
import com.lishadunka.shared.Hashing
import com.lishadunka.shared.NotFoundException
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant
import java.util.HexFormat
import java.util.UUID

enum class WebhookOutcome { APPLIED, DUPLICATE, UNKNOWN_REFERENCE }

/**
 * Provider callbacks (INV-09, EV-09): authenticate (signature + timestamp window), de-duplicate by event id, then
 * apply through the same transition used by the reconciler. Inbox insert and state change share one transaction,
 * so a failure leaves no inbox row and the provider's retry is processed rather than dropped as a duplicate.
 */
@Service
class PaymentWebhookService(
    private val jdbc: JdbcClient,
    private val providers: PaymentProviders,
    private val checkout: CheckoutService,
    private val payouts: PayoutService,
    private val tx: TransactionTemplate,
    private val clock: Clock,
    private val properties: PaymentsProperties,
    private val refunds: RefundService,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun receive(providerId: String, headers: Map<String, String>, body: ByteArray): WebhookOutcome {
        val provider = providers.find(providerId) ?: throw NotFoundException("Provider")
        if (body.size > MAX_BODY_BYTES) throw DomainException(ErrorCode.VALIDATION_FAILED, "Payload too large")
        val event = try {
            provider.verifyWebhook(headers, body, clock.instant())
        } catch (ex: WebhookRejectedException) {
            log.warn("Rejected {} webhook: {}", providerId, ex.message)
            throw DomainException(ErrorCode.UNAUTHENTICATED, "Webhook could not be authenticated")
        } catch (ex: RuntimeException) {
            // The message only: the body is attacker-supplied and is not echoed into logs.
            log.warn("Malformed {} webhook: {}", providerId, ex.javaClass.simpleName)
            throw DomainException(ErrorCode.VALIDATION_FAILED, "Malformed webhook")
        }
        val (confirmed, status) = if (event.requiresStatusConfirmation) {
            confirm(provider, providerId, event) ?: return WebhookOutcome.UNKNOWN_REFERENCE
        } else {
            event to event.status
        }

        val outcome = try {
            applyOnce(providerId, confirmed, status, body)
        } catch (ex: RuntimeException) {
            // Everything (inbox row, payment state, ticket effects) rolled back. Answer 5xx so the provider retries;
            // a 4xx would tell it to stop, leaving the payment to the reconciler alone.
            log.error("{} webhook {} could not be applied; asking the provider to retry", providerId, event.eventId, ex)
            throw DomainException(ErrorCode.DEPENDENCY_UNAVAILABLE, "Webhook could not be processed; please retry")
        }
        log.info("{} webhook {} for {} {}: {}", providerId, confirmed.eventId, event.subject, Hashing.sha256Hex(event.reference.toString()).take(8), outcome)
        return outcome
    }

    /**
     * Unsigned callbacks (e.g. MTN) are untrusted: they only name a request. Unknown references are dropped before
     * any provider call or write; the status comes from the provider's API; "no record" is not treated as failure
     * while the request is younger than recheck-after (the reconciler decides that later); and the inbox key is
     * derived from the confirmed state, so a forged callback cannot claim the genuine one's event id.
     * Returns null for a reference that is not ours with this provider.
     */
    private fun confirm(provider: PaymentProvider, providerId: String, event: WebhookEvent): Pair<WebhookEvent, ProviderStatus>? {
        fun createdIn(table: String): Instant? = jdbc.sql("select created_at from $table where id = :id and provider = :p")
            .param("id", event.reference).param("p", providerId).query { rs, _ -> rs.getTimestamp(1).toInstant() }.optional().orElse(null)
        // A transfer callback cannot tell a payout from a refund (both are transfers); our records can.
        val (subject, createdAt) = when (event.subject) {
            WebhookSubject.COLLECTION -> createdIn("payments.collections")?.let { WebhookSubject.COLLECTION to it }
            WebhookSubject.PAYOUT, WebhookSubject.REFUND ->
                createdIn("payments.payouts")?.let { WebhookSubject.PAYOUT to it } ?: createdIn("payments.refunds")?.let { WebhookSubject.REFUND to it }
        } ?: return null
        val queried = try {
            when (subject) {
                WebhookSubject.COLLECTION -> provider.collectionStatus(event.reference)
                WebhookSubject.PAYOUT -> provider.payoutStatus(event.reference)
                WebhookSubject.REFUND -> provider.refundStatus(event.reference)
            }
        } catch (ex: ProviderOutcomeUnknownException) {
            log.warn("{} status query for a callback failed: {}", providerId, ex.message)
            throw DomainException(ErrorCode.DEPENDENCY_UNAVAILABLE, "Provider status unavailable; please retry")
        }
        val young = createdAt.isAfter(clock.instant().minus(properties.recheckAfter))
        val status = if (queried == ProviderStatus.NotFound && young) ProviderStatus.Pending else queried
        val state = when (status) {
            is ProviderStatus.Succeeded -> "SUCCEEDED:${status.providerReference}"
            is ProviderStatus.Failed -> "FAILED"
            ProviderStatus.NotFound -> "NOT_FOUND"
            ProviderStatus.Pending -> "PENDING:${UUID.randomUUID()}" // nothing to deduplicate: applying Pending is a no-op
        }
        return event.copy(eventId = "confirmed:$subject:${event.reference}:$state", subject = subject, status = status) to status
    }

    private fun applyOnce(providerId: String, event: WebhookEvent, status: ProviderStatus, body: ByteArray): WebhookOutcome =
        requireNotNull(tx.execute {
            val inserted = jdbc.sql("insert into payments.webhook_inbox (provider, event_id, payload_hash, outcome) values (:p, :e, :h, 'PROCESSING') on conflict do nothing")
                .param("p", providerId).param("e", event.eventId).param("h", HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(body)))
                .update()
            if (inserted == 0) return@execute WebhookOutcome.DUPLICATE
            val applied = when (event.subject) {
                WebhookSubject.COLLECTION -> checkout.apply(event.reference, status)
                WebhookSubject.PAYOUT -> payouts.apply(event.reference, status)
                WebhookSubject.REFUND -> refunds.apply(event.reference, status)
            }
            if (applied == null) WebhookOutcome.UNKNOWN_REFERENCE else WebhookOutcome.APPLIED
        })

    private companion object {
        const val MAX_BODY_BYTES = 64 * 1024
    }
}

/**
 * Resolves collections and payouts whose outcome is unknown or still pending by querying the provider
 * (BP-08: "query provider state before retrying"). Nothing is ever resubmitted. Items are only touched after
 * [PaymentsProperties.recheckAfter], which must exceed adapter call timeouts so an in-flight submission is never
 * mistaken for one the provider never received.
 */
@Component
class PaymentReconciler(
    private val jdbc: JdbcClient,
    private val providers: PaymentProviders,
    private val checkout: CheckoutService,
    private val payouts: PayoutService,
    private val properties: PaymentsProperties,
    private val clock: Clock,
    private val refunds: RefundService,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${lisha.payments.reconcile-interval-ms:60000}", initialDelayString = "\${lisha.payments.reconcile-interval-ms:60000}")
    fun reconcile(): Int = reconcileCollections() + reconcilePayouts() + reconcileRefunds()

    fun reconcileCollections(): Int = due(COLLECTIONS, "('INITIATED', 'PENDING', 'UNKNOWN')").count { (id, providerId) ->
        resolve(COLLECTIONS, id, providerId) { provider -> checkout.apply(id, provider.collectionStatus(id)) }
    }

    fun reconcilePayouts(): Int = due(PAYOUTS, "('SUBMITTING', 'SUBMITTED', 'UNKNOWN')").count { (id, providerId) ->
        resolve(PAYOUTS, id, providerId) { provider -> payouts.apply(id, provider.payoutStatus(id)) }
    }

    fun reconcileRefunds(): Int = due(REFUNDS, "('SUBMITTING', 'SUBMITTED', 'UNKNOWN')").count { (id, providerId) ->
        resolve(REFUNDS, id, providerId) { provider -> refunds.apply(id, provider.refundStatus(id)) }
    }

    private companion object {
        const val COLLECTIONS = "payments.collections"
        const val PAYOUTS = "payments.payouts"
        const val REFUNDS = "payments.refunds"
    }

    private fun due(table: String, statuses: String): List<Pair<UUID, String>> =
        jdbc.sql("select id, provider from $table where status in $statuses and coalesce(last_checked_at, updated_at) < :cutoff order by updated_at limit 200")
            .param("cutoff", Timestamp.from(clock.instant().minus(properties.recheckAfter)))
            .query { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getString(2) }
            .list()

    /** Each item stands alone: one that cannot be applied is logged and pushed back, and the round goes on. */
    private fun resolve(table: String, id: UUID, providerId: String, action: (PaymentProvider) -> Any?): Boolean {
        val provider = providers.find(providerId) ?: return false.also { log.error("No adapter configured for provider {} (item {})", providerId, id) }
        return try {
            action(provider)
            true
        } catch (ex: ProviderOutcomeUnknownException) {
            log.warn("Provider {} still unreachable for {}", providerId, id)
            false
        } catch (ex: RuntimeException) {
            // The item's own transaction rolled back (including its last_checked_at), so record the attempt separately;
            // otherwise it would stay first in the queue and starve everything behind it.
            log.error("Could not apply provider state for {} {}; will retry after the recheck interval", table, id, ex)
            jdbc.sql("update $table set last_checked_at = now() where id = :id").param("id", id).update()
            false
        }
    }
}
