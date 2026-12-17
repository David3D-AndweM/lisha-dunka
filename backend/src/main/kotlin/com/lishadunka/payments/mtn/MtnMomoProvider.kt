package com.lishadunka.payments.mtn

import com.lishadunka.payments.CollectionRequest
import com.lishadunka.payments.PaymentProvider
import com.lishadunka.payments.PayoutRequest
import com.lishadunka.payments.ProviderOutcomeUnknownException
import com.lishadunka.payments.ProviderStatus
import com.lishadunka.payments.RefundRequest
import com.lishadunka.payments.Submission
import com.lishadunka.payments.WebhookEvent
import com.lishadunka.payments.WebhookRejectedException
import com.lishadunka.payments.WebhookSubject
import com.lishadunka.shared.CurrencyCode
import org.slf4j.LoggerFactory
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.IOException
import java.math.BigDecimal
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.Currency
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * MTN MoMo Open API adapter (D-05: direct MNO integration). Collections use the Collection product
 * (request-to-pay), payouts the Disbursement product (transfer); each product has its own subscription key and
 * API user. Our collection/payout id is sent as X-Reference-Id, so a retried submission is answered 409 by MTN
 * instead of creating a second charge.
 *
 * MTN callbacks are not signed, so they only prompt a status query (`requiresStatusConfirmation`); the core never
 * acts on what a callback claims.
 *
 * Built from public descriptions of the API and tested against an in-process model of it. It must be certified
 * against MTN's own sandbox and go-live review (see docs/adr/0002) before it is enabled for real money.
 */
class MtnMomoProvider(
    private val properties: MtnMomoProperties,
    private val clock: Clock = Clock.systemUTC(),
    /** Only for tests against the in-process fake (plain http on loopback, `sandbox` environment). Not configurable. */
    allowPlainHttpForTests: Boolean = false,
) : PaymentProvider {
    override val id = ID

    init {
        properties.check(allowPlainHttpForTests)
    }

    private val log = LoggerFactory.getLogger(javaClass)
    private val json = JsonMapper.builder().build()
    private val http = HttpClient.newBuilder().connectTimeout(properties.connectTimeout).followRedirects(HttpClient.Redirect.NEVER).build()
    private val collection = Product("collection", properties.collection)
    private val disbursement = Product("disbursement", properties.disbursement)

    override fun requestCollection(request: CollectionRequest): Submission = collection.submit(
        "/collection/v1_0/requesttopay", request.reference,
        mapOf(
            "amount" to toMajor(request.amountMinor, request.currency), "currency" to request.currency.code, "externalId" to request.reference.toString(),
            "payer" to mapOf("partyIdType" to "MSISDN", "partyId" to request.payer),
            "payerMessage" to request.description.take(MESSAGE_LIMIT), "payeeNote" to request.description.take(MESSAGE_LIMIT),
        ),
    )

    override fun collectionStatus(reference: UUID): ProviderStatus = collection.status("/collection/v1_0/requesttopay/$reference")

    override fun requestPayout(request: PayoutRequest): Submission = disbursement.submit(
        "/disbursement/v1_0/transfer", request.reference,
        mapOf(
            "amount" to toMajor(request.amountMinor, request.currency), "currency" to request.currency.code, "externalId" to request.reference.toString(),
            "payee" to mapOf("partyIdType" to "MSISDN", "partyId" to request.destination),
            "payerMessage" to request.description.take(MESSAGE_LIMIT), "payeeNote" to request.description.take(MESSAGE_LIMIT),
        ),
    )

    override fun payoutStatus(reference: UUID): ProviderStatus = disbursement.status("/disbursement/v1_0/transfer/$reference")

    /**
     * A refund is paid as a Disbursement transfer back to the payer's number, with the refund note as the message.
     * (MTN is also described as offering a dedicated refund operation; confirm during certification which MTN
     * Zambia expects. Either way our refund id is the X-Reference-Id, so a retry cannot pay twice.)
     */
    override fun requestRefund(request: RefundRequest): Submission = disbursement.submit(
        "/disbursement/v1_0/transfer", request.reference,
        mapOf(
            "amount" to toMajor(request.amountMinor, request.currency), "currency" to request.currency.code, "externalId" to request.reference.toString(),
            "payee" to mapOf("partyIdType" to "MSISDN", "partyId" to request.destination),
            "payerMessage" to request.note.take(MESSAGE_LIMIT), "payeeNote" to request.note.take(MESSAGE_LIMIT),
        ),
    )

    override fun refundStatus(reference: UUID): ProviderStatus = disbursement.status("/disbursement/v1_0/transfer/$reference")

    /**
     * Parses the callback only to learn which request it concerns; its claimed status is ignored. A transfer callback
     * cannot say whether it was a payout or a refund; the core resolves that from its own records.
     */
    override fun verifyWebhook(headers: Map<String, String>, body: ByteArray, now: Instant): WebhookEvent {
        val node = json.readTree(body)
        val externalId = node.text("externalId") ?: throw WebhookRejectedException("missing externalId")
        val reference = runCatching { UUID.fromString(externalId) }.getOrElse { throw WebhookRejectedException("externalId is not one of our references") }
        val subject = when {
            node.has("payer") -> WebhookSubject.COLLECTION
            node.has("payee") -> WebhookSubject.PAYOUT
            else -> throw WebhookRejectedException("callback names neither payer nor payee")
        }
        val eventId = listOfNotNull("mtn", externalId, node.text("status"), node.text("financialTransactionId")).joinToString(":")
        return WebhookEvent(eventId, subject, reference, ProviderStatus.Pending, requiresStatusConfirmation = true)
    }

    /** One MTN product (collection or disbursement): its own credentials and cached access token. */
    private inner class Product(private val name: String, private val credentials: MtnMomoProperties.Product) {
        // A ReentrantLock, not `synchronized`: the token fetch blocks on HTTP, and synchronized pins virtual threads.
        private val tokenLock = ReentrantLock()
        private var token: String? = null
        private var tokenExpiresAt: Instant = Instant.EPOCH

        fun submit(path: String, reference: UUID, body: Map<String, Any?>): Submission {
            val response = send(
                request(path).header("X-Reference-Id", reference.toString()).header("X-Callback-Url", properties.callbackUrl)
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body))),
                "submit $name",
            )
            return when (response.statusCode()) {
                ACCEPTED -> Submission.Accepted(null)
                CONFLICT -> Submission.Accepted(null) // MTN already has this X-Reference-Id: our earlier attempt arrived.
                NOT_FOUND -> {
                    // A 404 on submit is a route problem (wrong base URL or environment), not a customer problem.
                    log.error("MTN {} answered 404: check lisha.payments.mtn.base-url and target-environment", name)
                    Submission.Rejected("provider route not found")
                }
                BAD_REQUEST, UNPROCESSABLE -> Submission.Rejected(reason(response.body()) ?: "refused (${response.statusCode()})")
                else -> unknown("submit $name", response)
            }
        }

        fun status(path: String): ProviderStatus {
            val response = send(request(path).GET(), "status $name")
            return when (response.statusCode()) {
                OK -> try {
                    parseStatus(json.readTree(response.body()))
                } catch (ex: IllegalArgumentException) {
                    log.error("MTN {} status for {} could not be read: {}", name, path.substringAfterLast('/'), ex.message)
                    throw ProviderOutcomeUnknownException("MTN $name status unreadable", ex)
                }
                NOT_FOUND -> ProviderStatus.NotFound
                else -> unknown("status $name", response)
            }
        }

        private fun parseStatus(node: JsonNode): ProviderStatus = when (node.text("status")) {
            "SUCCESSFUL" -> {
                val currency = CurrencyCode.of(requireNotNull(node.text("currency")) { "MTN status without currency" })
                ProviderStatus.Succeeded(
                    providerReference = requireNotNull(node.text("financialTransactionId")) { "success without a transaction id" },
                    amountMinor = toMinor(requireNotNull(node.text("amount")) { "MTN status without amount" }, currency),
                    currency = currency,
                    occurredAt = clock.instant(),
                )
            }
            "FAILED", "REJECTED", "TIMEOUT" -> ProviderStatus.Failed(reasonOf(node) ?: node.text("status").orEmpty())
            else -> ProviderStatus.Pending
        }

        private fun request(path: String): HttpRequest.Builder = HttpRequest.newBuilder(URI.create(properties.baseUrl.trimEnd('/') + path))
            .timeout(properties.readTimeout)
            .header("Authorization", "Bearer ${accessToken()}")
            .header("X-Target-Environment", properties.targetEnvironment)
            .header("Ocp-Apim-Subscription-Key", credentials.subscriptionKey)

        private fun accessToken(): String = tokenLock.withLock {
            token?.takeIf { clock.instant().isBefore(tokenExpiresAt) }?.let { return it }
            val basic = Base64.getEncoder().encodeToString("${credentials.apiUser}:${credentials.apiKey}".toByteArray())
            val response = send(
                HttpRequest.newBuilder(URI.create(properties.baseUrl.trimEnd('/') + "/$name/token/")).timeout(properties.readTimeout)
                    .header("Authorization", "Basic $basic").header("Ocp-Apim-Subscription-Key", credentials.subscriptionKey)
                    .POST(HttpRequest.BodyPublishers.noBody()),
                "token $name",
            )
            if (response.statusCode() != OK) unknown("token $name", response)
            val node = json.readTree(response.body())
            val value = node.text("access_token") ?: throw ProviderOutcomeUnknownException("MTN $name token response without access_token")
            val seconds = node.get("expires_in")?.takeIf { it.isNumber }?.asLong()?.takeIf { it > TOKEN_MARGIN.seconds } ?: DEFAULT_TOKEN_SECONDS
            token = value
            tokenExpiresAt = clock.instant().plusSeconds(seconds).minus(TOKEN_MARGIN)
            value
        }

        private fun unknown(what: String, response: HttpResponse<String>): Nothing {
            if (response.statusCode() == UNAUTHORIZED) tokenLock.withLock { token = null }
            log.error("MTN {} answered {}; outcome unknown", what, response.statusCode())
            throw ProviderOutcomeUnknownException("MTN $what answered ${response.statusCode()}")
        }
    }

    private fun send(request: HttpRequest.Builder, what: String): HttpResponse<String> = try {
        http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    } catch (ex: IOException) {
        throw ProviderOutcomeUnknownException("MTN $what: ${ex.javaClass.simpleName}", ex)
    } catch (ex: InterruptedException) {
        Thread.currentThread().interrupt()
        throw ProviderOutcomeUnknownException("MTN $what interrupted", ex)
    }

    private fun reason(body: String?): String? = body?.takeIf { it.isNotBlank() }?.let { runCatching { json.readTree(it) }.getOrNull() }?.let(::reasonOf)

    private fun reasonOf(node: JsonNode): String? {
        val reason = node.get("reason")
        return when {
            reason != null && reason.isObject -> reason.text("code") ?: reason.text("message")
            reason != null && !reason.isNull -> reason.asString()
            else -> listOfNotNull(node.text("code"), node.text("message")).joinToString(": ").ifEmpty { null }
        }
    }

    /** A present, non-blank scalar value; blanks, nulls and objects count as missing. */
    private fun JsonNode.text(field: String): String? = get(field)?.takeIf { it.isValueNode && !it.isNull }?.asString()?.takeUnless { it.isBlank() }

    companion object {
        const val ID = "mtn"
        private const val OK = 200
        private const val ACCEPTED = 202
        private const val BAD_REQUEST = 400
        private const val UNAUTHORIZED = 401
        private const val NOT_FOUND = 404
        private const val CONFLICT = 409
        private const val UNPROCESSABLE = 422
        private const val MESSAGE_LIMIT = 160
        private const val DEFAULT_TOKEN_SECONDS = 3600L
        private val TOKEN_MARGIN: Duration = Duration.ofSeconds(60)

        private fun digits(currency: CurrencyCode): Int = Currency.getInstance(currency.code).defaultFractionDigits.also {
            require(it >= 0) { "${currency.code} has no minor unit" }
        }

        /** Minor units to MTN's decimal string, e.g. 2550 ZMW -> "25.50". */
        fun toMajor(minor: Long, currency: CurrencyCode): String = BigDecimal.valueOf(minor, digits(currency)).toPlainString()

        /** MTN's decimal string to minor units; refuses (never rounds) more decimals than the currency has. */
        fun toMinor(amount: String, currency: CurrencyCode): Long {
            val value = amount.toBigDecimalOrNull() ?: throw IllegalArgumentException("amount '$amount' is not a number")
            require(value.signum() >= 0) { "amount $amount is negative" }
            return try {
                value.setScale(digits(currency)).unscaledValue().longValueExact()
            } catch (ex: ArithmeticException) {
                throw IllegalArgumentException("amount $amount has more precision than ${currency.code} allows", ex)
            }
        }
    }
}
