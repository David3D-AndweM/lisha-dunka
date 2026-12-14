package com.lishadunka.payments

import com.lishadunka.shared.CurrencyCode
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * What every payment adapter must do for the saga, reconciler and webhook inbox to be correct (BP-08, INV-05).
 * A real adapter (D-05) passes by subclassing this against the provider's sandbox and implementing [Harness].
 */
abstract class PaymentProviderContract {
    /** Drives the provider (or its sandbox) into the states the contract needs. */
    interface Harness {
        val provider: PaymentProvider
        val currency: CurrencyCode
        /** A payer/destination the provider accepts and leaves pending. */
        fun acceptedParty(): String
        /** A payer/destination the provider refuses at submission. */
        fun refusedParty(): String
        /** Makes the provider complete [reference] successfully, as it eventually would on its own. */
        fun completeCollection(reference: UUID)
        /** A genuine callback for the provider's current state of [reference], as sent at [at]. */
        fun callback(subject: WebhookSubject, reference: UUID, at: Instant): Pair<Map<String, String>, ByteArray>
        /** Longest clock difference the adapter tolerates on a callback. */
        val callbackTolerance: Duration
    }

    protected abstract fun harness(): Harness

    private val h by lazy { harness() }
    private val now: Instant = Instant.now()

    private fun collect(reference: UUID = UUID.randomUUID(), party: String = h.acceptedParty(), amount: Long = 2_500) =
        reference to h.provider.requestCollection(CollectionRequest(reference, amount, h.currency, party, "contract test"))

    @Test
    fun `a reference the provider never received reports NotFound, so the reconciler can fail it safely`() {
        assertEquals(ProviderStatus.NotFound, h.provider.collectionStatus(UUID.randomUUID()))
        assertEquals(ProviderStatus.NotFound, h.provider.payoutStatus(UUID.randomUUID()))
    }

    @Test
    fun `resubmitting the same reference never creates a second charge`() {
        val (reference, first) = collect()
        assertIs<Submission.Accepted>(first)
        assertIs<Submission.Accepted>(h.provider.requestCollection(CollectionRequest(reference, 2_500, h.currency, h.acceptedParty(), "retry")))
        h.completeCollection(reference)

        // A retry after completion (a lost response, a restart) must be recognised, not start a new charge.
        assertIs<Submission.Accepted>(h.provider.requestCollection(CollectionRequest(reference, 2_500, h.currency, h.acceptedParty(), "late retry")))
        val settled = assertIs<ProviderStatus.Succeeded>(h.provider.collectionStatus(reference), "a completed request stays completed")
        assertEquals(2_500, settled.amountMinor, "one charge for the original amount")
    }

    @Test
    fun `an accepted request is known to the provider straight away`() {
        val (reference, _) = collect()
        assertTrue(h.provider.collectionStatus(reference) != ProviderStatus.NotFound)
    }

    @Test
    fun `a refusal is reported as Rejected, not thrown as an unknown outcome`() {
        assertIs<Submission.Rejected>(collect(party = h.refusedParty()).second)
    }

    @Test
    fun `a completed collection reports the amount and currency actually collected`() {
        val (reference, _) = collect(amount = 7_300)
        h.completeCollection(reference)
        val status = assertIs<ProviderStatus.Succeeded>(h.provider.collectionStatus(reference))
        assertEquals(7_300, status.amountMinor)
        assertEquals(h.currency, status.currency)
        assertTrue(status.providerReference.isNotBlank())
    }

    @Test
    fun `a genuine callback is accepted and names the request it is about`() {
        val (reference, _) = collect()
        h.completeCollection(reference)
        val (headers, body) = h.callback(WebhookSubject.COLLECTION, reference, now)
        val event = h.provider.verifyWebhook(headers, body, now)
        assertEquals(reference, event.reference)
        assertEquals(WebhookSubject.COLLECTION, event.subject)
        assertTrue(event.eventId.isNotBlank(), "an event id is needed to deduplicate redeliveries")
    }

    @Test
    fun `a callback whose body was altered is refused`() {
        val (reference, _) = collect()
        h.completeCollection(reference)
        val (headers, body) = h.callback(WebhookSubject.COLLECTION, reference, now)
        val tampered = String(body).replace("2500", "2501").toByteArray()
        check(!tampered.contentEquals(body)) { "harness callback must contain the amount" }
        assertFailsWith<WebhookRejectedException> { h.provider.verifyWebhook(headers, tampered, now) }
    }

    @Test
    fun `an unsigned callback is refused`() {
        val (reference, _) = collect()
        val (_, body) = h.callback(WebhookSubject.COLLECTION, reference, now)
        assertFailsWith<WebhookRejectedException> { h.provider.verifyWebhook(emptyMap(), body, now) }
    }

    @Test
    fun `a replayed old callback is refused`() {
        val (reference, _) = collect()
        val sentAt = now.minus(h.callbackTolerance).minusSeconds(60)
        val (headers, body) = h.callback(WebhookSubject.COLLECTION, reference, sentAt)
        assertFailsWith<WebhookRejectedException> { h.provider.verifyWebhook(headers, body, now) }
    }
}

class SandboxPaymentProviderContractTest : PaymentProviderContract() {
    override fun harness() = object : Harness {
        private val tolerance = Duration.ofMinutes(5)
        private val sandbox = SandboxPaymentProvider("contract-test-webhook-secret-0123456789", tolerance)
        override val provider: PaymentProvider = sandbox
        override val currency = CurrencyCode.of("ZMW")
        override val callbackTolerance = tolerance
        override fun acceptedParty() = "0977000000"
        override fun refusedParty() = "0977000005"
        override fun completeCollection(reference: UUID) { sandbox.settle(WebhookSubject.COLLECTION, reference, Instant.now()) }
        override fun callback(subject: WebhookSubject, reference: UUID, at: Instant) =
            sandbox.signedWebhook(subject, reference, "evt-${UUID.randomUUID()}", at)
    }
}
