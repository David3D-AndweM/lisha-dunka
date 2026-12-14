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
            log.warn("Malformed {} webhook", providerId, ex)
            throw DomainException(ErrorCode.VALIDATION_FAILED, "Malformed webhook")
        }
        // Unsigned-callback providers: trust only what the provider's API confirms.
        val status = if (event.requiresStatusConfirmation) {
            when (event.subject) {
                WebhookSubject.COLLECTION -> provider.collectionStatus(event.reference)
                WebhookSubject.PAYOUT -> provider.payoutStatus(event.reference)
            }
        } else {
            event.status
        }

        val outcome = try {
            applyOnce(providerId, event, status, body)
        } catch (ex: RuntimeException) {
            // Everything (inbox row, payment state, ticket effects) rolled back. Answer 5xx so the provider retries;
            // a 4xx would tell it to stop, leaving the payment to the reconciler alone.
            log.error("{} webhook {} could not be applied; asking the provider to retry", providerId, event.eventId, ex)
            throw DomainException(ErrorCode.DEPENDENCY_UNAVAILABLE, "Webhook could not be processed; please retry")
        }
        log.info("{} webhook {} for {} {}: {}", providerId, event.eventId, event.subject, Hashing.sha256Hex(event.reference.toString()).take(8), outcome)
        return outcome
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
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${lisha.payments.reconcile-interval-ms:60000}", initialDelayString = "\${lisha.payments.reconcile-interval-ms:60000}")
    fun reconcile(): Int = reconcileCollections() + reconcilePayouts()

    fun reconcileCollections(): Int = due(COLLECTIONS, "('INITIATED', 'PENDING', 'UNKNOWN')").count { (id, providerId) ->
        resolve(COLLECTIONS, id, providerId) { provider -> checkout.apply(id, provider.collectionStatus(id)) }
    }

    fun reconcilePayouts(): Int = due(PAYOUTS, "('SUBMITTING', 'SUBMITTED', 'UNKNOWN')").count { (id, providerId) ->
        resolve(PAYOUTS, id, providerId) { provider -> payouts.apply(id, provider.payoutStatus(id)) }
    }

    private companion object {
        const val COLLECTIONS = "payments.collections"
        const val PAYOUTS = "payments.payouts"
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
