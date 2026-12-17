package com.lishadunka.payments

import com.lishadunka.shared.CurrencyCode
import java.time.Instant
import java.util.UUID

/**
 * Provider-neutral payment port (TDS §10.4). Core logic never sees provider payloads; adapters translate.
 *
 * Contract every adapter must honour:
 * - [reference] is our id and is sent to the provider as its idempotency/external id. Re-sending the same reference
 *   must never create a second charge or payout.
 * - Network timeouts and 5xx responses throw [ProviderOutcomeUnknownException]. The core then queries status; it never
 *   resubmits with a new reference (BP-08: "timeout is an unknown state").
 * - A definite refusal (invalid account, insufficient funds) returns [Submission.Rejected].
 * - [verifyWebhook] authenticates the callback (signature and timestamp). Providers whose callbacks are not
 *   cryptographically signed must return events with `requiresStatusConfirmation = true`, so the core confirms by
 *   querying the provider before acting.
 */
interface PaymentProvider {
    val id: String

    fun requestCollection(request: CollectionRequest): Submission

    fun collectionStatus(reference: UUID): ProviderStatus

    fun requestPayout(request: PayoutRequest): Submission

    fun payoutStatus(reference: UUID): ProviderStatus

    /** Pays [RefundRequest.amountMinor] back to the payer of an earlier collection. Same outcome rules as a payout. */
    fun requestRefund(request: RefundRequest): Submission

    fun refundStatus(reference: UUID): ProviderStatus

    /** Returns the authenticated event, or throws [WebhookRejectedException]. */
    fun verifyWebhook(headers: Map<String, String>, body: ByteArray, now: Instant): WebhookEvent
}

data class CollectionRequest(val reference: UUID, val amountMinor: Long, val currency: CurrencyCode, val payer: String, val description: String)

data class RefundRequest(
    val reference: UUID,
    val collectionReference: UUID,
    val amountMinor: Long,
    val currency: CurrencyCode,
    val destination: String,
    val note: String,
)

data class PayoutRequest(val reference: UUID, val amountMinor: Long, val currency: CurrencyCode, val destination: String, val description: String)

sealed interface Submission {
    data class Accepted(val providerReference: String?) : Submission
    data class Rejected(val reason: String) : Submission
}

sealed interface ProviderStatus {
    data object Pending : ProviderStatus
    data class Succeeded(val providerReference: String, val amountMinor: Long, val currency: CurrencyCode, val occurredAt: Instant) : ProviderStatus
    data class Failed(val reason: String) : ProviderStatus
    /** The provider has no record: the request never arrived. Safe to treat as failed. */
    data object NotFound : ProviderStatus
}

enum class WebhookSubject { COLLECTION, PAYOUT, REFUND }

data class WebhookEvent(
    val eventId: String,
    val subject: WebhookSubject,
    val reference: UUID,
    val status: ProviderStatus,
    val requiresStatusConfirmation: Boolean,
)

class ProviderOutcomeUnknownException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

class WebhookRejectedException(message: String) : RuntimeException(message)

/** Looks up the configured adapter for a provider id. */
class PaymentProviders(providers: List<PaymentProvider>) {
    private val byId = providers.associateBy { it.id }

    fun get(id: String): PaymentProvider = byId[id] ?: throw IllegalArgumentException("payment provider '$id' is not configured")

    fun find(id: String): PaymentProvider? = byId[id]
}
