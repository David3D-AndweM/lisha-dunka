package com.lishadunka.payments.mtn

import com.lishadunka.payments.CollectionRequest
import com.lishadunka.payments.PaymentProvider
import com.lishadunka.payments.PaymentProviderContract
import com.lishadunka.payments.PayoutRequest
import com.lishadunka.payments.ProviderOutcomeUnknownException
import com.lishadunka.payments.ProviderStatus
import com.lishadunka.payments.Submission
import com.lishadunka.payments.WebhookSubject
import com.lishadunka.shared.CurrencyCode
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

private const val USER = "0b5a4c6e-1111-4c1d-9a39-000000000001"
private const val KEY = "test-api-key-not-a-secret"
private const val SUBSCRIPTION = "test-subscription-key"

private fun properties(fake: FakeMtnMomo) = MtnMomoProperties(
    enabled = true,
    baseUrl = fake.baseUrl,
    targetEnvironment = "sandbox",
    callbackUrl = "https://api.example.test/api/v1/webhooks/mtn",
    readTimeout = Duration.ofSeconds(3),
    collection = MtnMomoProperties.Product(SUBSCRIPTION, USER, KEY),
    disbursement = MtnMomoProperties.Product(SUBSCRIPTION, USER, KEY),
)

/** The fake serves plain http on loopback; production configuration can never do this. */
private fun adapter(props: MtnMomoProperties) = MtnMomoProvider(props, allowPlainHttpForTests = true)

class MtnMomoProviderTest {
    private val fake = FakeMtnMomo(USER, KEY, SUBSCRIPTION)
    private val mtn = adapter(properties(fake))
    private val zmw = CurrencyCode.of("ZMW")

    @AfterTest fun stop() = fake.close()

    private fun collect(reference: UUID = UUID.randomUUID(), amount: Long = 2_550, payer: String = "260966000000") =
        reference to mtn.requestCollection(CollectionRequest(reference, amount, zmw, payer, "Premium monthly"))

    @Test
    fun `a request to pay carries our reference, the environment, the callback and a major-unit amount`() {
        val (reference, submission) = collect()
        assertIs<Submission.Accepted>(submission)
        val sent = fake.requests.single { it.path == "/collection/v1_0/requesttopay" }
        assertEquals(reference.toString(), sent.headers["x-reference-id"])
        assertEquals("sandbox", sent.headers["x-target-environment"])
        assertEquals("https://api.example.test/api/v1/webhooks/mtn", sent.headers["x-callback-url"])
        assertEquals("25.50", fake.collections.getValue(reference.toString()).amount)
        assertEquals(reference.toString(), fake.collections.getValue(reference.toString()).externalId)
    }

    @Test
    fun `the access token is reused until it nears expiry`() {
        repeat(3) { collect() }
        assertEquals(1, fake.tokensIssued.get())
    }

    @Test
    fun `a reused reference (409) means the provider already has the request, so it is accepted, not charged again`() {
        val (reference, _) = collect()
        assertIs<Submission.Accepted>(collect(reference).second)
        assertEquals(1, fake.collections.size)
    }

    @Test
    fun `a 400 is a refusal with the provider's code`() {
        val refused = assertIs<Submission.Rejected>(collect(payer = "260966000005").second)
        assertTrue("PAYER_NOT_FOUND" in refused.reason, refused.reason)
    }

    @Test
    fun `a server error or a timeout leaves the outcome unknown, so it is queried, never resubmitted`() {
        fake.failNextWith = 503
        assertFailsWith<ProviderOutcomeUnknownException> { collect() }

        val impatient = adapter(properties(fake).copy(readTimeout = Duration.ofMillis(300)))
        impatient.collectionStatus(UUID.randomUUID()) // fetch the token before stalling
        fake.stallNext = true
        val reference = UUID.randomUUID()
        assertFailsWith<ProviderOutcomeUnknownException> {
            impatient.requestCollection(CollectionRequest(reference, 2_550, zmw, "260966000000", "Premium monthly"))
        }
    }

    @Test
    fun `statuses map to the core's states, with MTN's transaction id and the amount in minor units`() {
        val (reference, _) = collect()
        assertEquals(ProviderStatus.Pending, mtn.collectionStatus(reference))
        fake.complete("collection", reference)
        val ok = assertIs<ProviderStatus.Succeeded>(mtn.collectionStatus(reference))
        assertEquals(2_550, ok.amountMinor)
        assertEquals(zmw, ok.currency)
        assertTrue(ok.providerReference.startsWith("ftid-"))

        val (failedRef, _) = collect()
        fake.fail("collection", failedRef, "LOW_BALANCE_OR_PAYEE_LIMIT_REACHED_OR_NOT_ALLOWED")
        assertEquals(ProviderStatus.Failed("LOW_BALANCE_OR_PAYEE_LIMIT_REACHED_OR_NOT_ALLOWED"), mtn.collectionStatus(failedRef))
        assertEquals(ProviderStatus.NotFound, mtn.collectionStatus(UUID.randomUUID()))
    }

    @Test
    fun `a status query that fails is an unknown outcome, not a failure`() {
        val (reference, _) = collect()
        fake.failNextWith = 500
        assertFailsWith<ProviderOutcomeUnknownException> { mtn.collectionStatus(reference) }
    }

    @Test
    fun `payouts use the disbursement product and its own token`() {
        val reference = UUID.randomUUID()
        assertIs<Submission.Accepted>(mtn.requestPayout(PayoutRequest(reference, 100_000, zmw, "260977000000", "Royalties")))
        assertEquals("1000.00", fake.transfers.getValue(reference.toString()).amount)
        assertTrue(fake.requests.any { it.path == "/disbursement/token/" })
        fake.complete("disbursement", reference)
        assertEquals(100_000, assertIs<ProviderStatus.Succeeded>(mtn.payoutStatus(reference)).amountMinor)
    }

    @Test
    fun `a refund is a transfer back to the payer carrying the refund note`() {
        val reference = UUID.randomUUID()
        val refund = com.lishadunka.payments.RefundRequest(reference, UUID.randomUUID(), 750, zmw, "260966000000", "Overpayment refund for order 1a2b3c4d")
        assertIs<Submission.Accepted>(mtn.requestRefund(refund))
        val sent = fake.requests.last { it.path == "/disbursement/v1_0/transfer" }
        assertTrue("Overpayment refund for order 1a2b3c4d" in sent.body, sent.body)
        assertEquals("7.50", fake.transfers.getValue(reference.toString()).amount)
        fake.complete("disbursement", reference)
        assertEquals(750, assertIs<ProviderStatus.Succeeded>(mtn.refundStatus(reference)).amountMinor)
    }

    @Test
    fun `a callback names the request and its kind, and always needs confirmation`() {
        val (reference, _) = collect()
        fake.complete("collection", reference)
        val event = mtn.verifyWebhook(emptyMap(), fake.callbackBody("collection", reference), Instant.now())
        assertEquals(reference, event.reference)
        assertEquals(WebhookSubject.COLLECTION, event.subject)
        assertTrue(event.requiresStatusConfirmation)
        assertEquals(ProviderStatus.Pending, event.status, "the callback's claimed status is not trusted")

        val payout = UUID.randomUUID()
        mtn.requestPayout(PayoutRequest(payout, 5_000, zmw, "260977000000", "Royalties"))
        assertEquals(WebhookSubject.PAYOUT, mtn.verifyWebhook(emptyMap(), fake.callbackBody("disbursement", payout), Instant.now()).subject)
    }

    @Test
    fun `an amount with more decimals than the currency allows is refused rather than rounded`() {
        assertFailsWith<IllegalArgumentException> { MtnMomoProvider.toMinor("25.505", zmw) }
        assertEquals(2_550, MtnMomoProvider.toMinor("25.5", zmw))
        assertEquals("0.05", MtnMomoProvider.toMajor(5, zmw))
    }

    @Test
    fun `a success with a blank transaction id or an unreadable amount is an unknown outcome, never a payment`() {
        val (blank, _) = collect()
        fake.complete("collection", blank, ftid = " ")
        assertFailsWith<ProviderOutcomeUnknownException> { mtn.collectionStatus(blank) }

        val (garbled, _) = collect()
        fake.complete("collection", garbled, reportedAmount = "25.5x")
        assertFailsWith<ProviderOutcomeUnknownException> { mtn.collectionStatus(garbled) }
    }

    @Test
    fun `configuration refuses plain http and missing credentials`() {
        val ok = properties(fake)
        assertFailsWith<IllegalArgumentException> { ok.check() }
        assertFailsWith<IllegalArgumentException> { ok.copy(baseUrl = "https://momo.example.test", collection = ok.collection.copy(apiKey = "")).check() }
        ok.copy(baseUrl = "https://momo.example.test").check()
        assertTrue("test-api-key" !in ok.toString(), "secrets are not printed")
    }
}

class MtnMomoContractTest : PaymentProviderContract() {
    private val fakes = mutableListOf<FakeMtnMomo>()

    @AfterTest fun stop() = fakes.forEach(FakeMtnMomo::close)

    override fun harness() = object : Harness {
        private val fake = FakeMtnMomo(USER, KEY, SUBSCRIPTION).also { fakes += it }
        override val provider: PaymentProvider = adapter(properties(fake))
        override val currency = CurrencyCode.of("ZMW")
        override val callbackTolerance: Duration = Duration.ofMinutes(5)
        override val signsCallbacks = false
        override val amountInCallback = "25.00"
        override fun acceptedParty() = "260966000000"
        override fun refusedParty() = "260966000005"
        override fun completeCollection(reference: UUID) = fake.complete("collection", reference)
        override fun callback(subject: WebhookSubject, reference: UUID, at: Instant) =
            emptyMap<String, String>() to fake.callbackBody(if (subject == WebhookSubject.COLLECTION) "collection" else "disbursement", reference)
    }
}
