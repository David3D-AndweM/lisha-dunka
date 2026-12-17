package com.lishadunka.payments

import com.lishadunka.shared.CurrencyCode
import tools.jackson.databind.json.JsonMapper
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Deterministic stand-in for a mobile-money/card provider, used for development and for testing the failure modes
 * that matter most. Behaviour is chosen by the last digit of the payer/destination:
 *
 *   0-4  accepted, stays PENDING until [settle] or [fail] is called (as a real provider would, asynchronously)
 *   5    rejected immediately (e.g. invalid wallet)
 *   6    request reaches the provider, but our call times out  -> outcome unknown, provider has it as PENDING
 *   7    our call times out before reaching the provider       -> outcome unknown, provider has no record
 *
 * Webhooks are signed `X-Sandbox-Signature: t=<epoch>,v1=<hex HMAC-SHA256(secret, "<t>.<body>")>`, a common scheme
 * among signed-webhook providers. It models no specific real provider.
 */
class SandboxPaymentProvider(private val webhookSecret: String, private val tolerance: Duration) : PaymentProvider {
    override val id = "sandbox"

    private data class Record(val amountMinor: Long, val currency: CurrencyCode, val status: ProviderStatus)

    private val collections = ConcurrentHashMap<UUID, Record>()
    private val payouts = ConcurrentHashMap<UUID, Record>()
    private val refunds = ConcurrentHashMap<UUID, Record>()

    private fun store(subject: WebhookSubject) = when (subject) {
        WebhookSubject.COLLECTION -> collections
        WebhookSubject.PAYOUT -> payouts
        WebhookSubject.REFUND -> refunds
    }
    private val json = JsonMapper.builder().build()

    init {
        require(webhookSecret.length >= MIN_SECRET) { "sandbox webhook secret must be at least $MIN_SECRET characters" }
    }

    override fun requestCollection(request: CollectionRequest) = submit(collections, request.reference, request.amountMinor, request.currency, request.payer)

    override fun collectionStatus(reference: UUID): ProviderStatus = collections[reference]?.status ?: ProviderStatus.NotFound

    override fun requestPayout(request: PayoutRequest) = submit(payouts, request.reference, request.amountMinor, request.currency, request.destination)

    override fun payoutStatus(reference: UUID): ProviderStatus = payouts[reference]?.status ?: ProviderStatus.NotFound

    override fun requestRefund(request: RefundRequest) = submit(refunds, request.reference, request.amountMinor, request.currency, request.destination)

    override fun refundStatus(reference: UUID): ProviderStatus = refunds[reference]?.status ?: ProviderStatus.NotFound

    private fun submit(store: ConcurrentHashMap<UUID, Record>, reference: UUID, amount: Long, currency: CurrencyCode, party: String): Submission {
        store[reference]?.let { return Submission.Accepted("sbx-$reference") } // idempotent on our reference
        return when (party.last()) {
            '5' -> Submission.Rejected("account not found")
            '6' -> {
                store[reference] = Record(amount, currency, ProviderStatus.Pending)
                throw ProviderOutcomeUnknownException("sandbox: read timeout after provider accepted")
            }
            '7' -> throw ProviderOutcomeUnknownException("sandbox: connect timeout before provider received the request")
            else -> {
                store[reference] = Record(amount, currency, ProviderStatus.Pending)
                Submission.Accepted("sbx-$reference")
            }
        }
    }

    /** Simulates the provider completing a request. [amountMinor] lets tests simulate a provider reporting a different amount. */
    fun settle(subject: WebhookSubject, reference: UUID, at: Instant, amountMinor: Long? = null): ProviderStatus.Succeeded {
        val store = store(subject)
        val record = requireNotNull(store[reference]) { "sandbox has no request $reference" }
        val succeeded = ProviderStatus.Succeeded("sbx-$reference", amountMinor ?: record.amountMinor, record.currency, at)
        store[reference] = record.copy(status = succeeded)
        return succeeded
    }

    fun fail(subject: WebhookSubject, reference: UUID, reason: String) {
        store(subject).computeIfPresent(reference) { _, r -> r.copy(status = ProviderStatus.Failed(reason)) }
    }

    /** Builds a signed callback for the current provider-side state of [reference]. */
    fun signedWebhook(subject: WebhookSubject, reference: UUID, eventId: String, timestamp: Instant): Pair<Map<String, String>, ByteArray> {
        val status = store(subject)[reference]?.status ?: ProviderStatus.NotFound
        val body = json.writeValueAsBytes(
            buildMap {
                put("eventId", eventId); put("subject", subject.name); put("reference", reference.toString())
                when (status) {
                    is ProviderStatus.Succeeded -> {
                        put("status", "SUCCEEDED"); put("providerReference", status.providerReference)
                        put("amountMinor", status.amountMinor); put("currency", status.currency.code); put("occurredAt", status.occurredAt.toString())
                    }
                    is ProviderStatus.Failed -> { put("status", "FAILED"); put("reason", status.reason) }
                    else -> put("status", "PENDING")
                }
            },
        )
        val t = timestamp.epochSecond
        return mapOf(SIGNATURE_HEADER to "t=$t,v1=${hmac("$t.", body)}") to body
    }

    override fun verifyWebhook(headers: Map<String, String>, body: ByteArray, now: Instant): WebhookEvent {
        val header = headers.entries.firstOrNull { it.key.equals(SIGNATURE_HEADER, ignoreCase = true) }?.value
            ?: throw WebhookRejectedException("missing signature")
        val parts = header.split(',').mapNotNull { it.split('=', limit = 2).takeIf { p -> p.size == 2 }?.let { p -> p[0].trim() to p[1].trim() } }.toMap()
        val t = parts["t"]?.toLongOrNull() ?: throw WebhookRejectedException("missing timestamp")
        val signature = parts["v1"] ?: throw WebhookRejectedException("missing v1 signature")
        if (!MessageDigest.isEqual(hmac("$t.", body).toByteArray(), signature.toByteArray())) throw WebhookRejectedException("bad signature")
        if (Duration.between(Instant.ofEpochSecond(t), now).abs() > tolerance) throw WebhookRejectedException("timestamp outside tolerance")

        val node = json.readTree(body)
        fun text(field: String) = node.get(field)?.takeUnless { it.isNull }?.asString() ?: throw WebhookRejectedException("missing $field")
        val status = when (text("status")) {
            "SUCCEEDED" -> ProviderStatus.Succeeded(text("providerReference"), node.get("amountMinor").asLong(), CurrencyCode.of(text("currency")), Instant.parse(text("occurredAt")))
            "FAILED" -> ProviderStatus.Failed(text("reason"))
            else -> ProviderStatus.Pending
        }
        return WebhookEvent(text("eventId"), WebhookSubject.valueOf(text("subject")), UUID.fromString(text("reference")), status, requiresStatusConfirmation = false)
    }

    private fun hmac(prefix: String, body: ByteArray): String {
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(webhookSecret.toByteArray(), "HmacSHA256")) }
        mac.update(prefix.toByteArray())
        return HexFormat.of().formatHex(mac.doFinal(body))
    }

    companion object {
        const val SIGNATURE_HEADER = "X-Sandbox-Signature"
        private const val MIN_SECRET = 32
    }
}
