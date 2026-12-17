package com.lishadunka.payments

import com.lishadunka.identity.Role
import com.lishadunka.monetization.EntitlementService
import com.lishadunka.monetization.RevenueService
import com.lishadunka.monetization.StreamQuality
import com.lishadunka.shared.CurrencyCode
import com.lishadunka.shared.DomainException
import com.lishadunka.shared.ErrorCode
import com.lishadunka.support.IntegrationTest
import com.lishadunka.support.RevenueFixtures
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.web.servlet.post
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** Checkout and provider callbacks against every failure mode the sandbox can simulate (INV-09, EV-09). */
class CheckoutAndWebhookTest : IntegrationTest() {

    @Autowired lateinit var checkout: CheckoutService
    @Autowired lateinit var reconciler: PaymentReconciler
    @Autowired lateinit var providers: PaymentProviders
    @Autowired lateinit var revenue: RevenueService
    @Autowired lateinit var entitlements: EntitlementService
    @Autowired lateinit var revenueFixtures: RevenueFixtures

    private val sandbox get() = providers.get("sandbox") as SandboxPaymentProvider
    private val zmw = CurrencyCode.of("ZMW")

    private fun plan(): String {
        val code = "PREMIUM_${UUID.randomUUID().toString().take(6).uppercase()}"
        revenue.createPlan(revenueFixtures.platformActor(Role.FINANCE_CONTROLLER), code, "Premium", "ZM", zmw, 9_900, 30, StreamQuality.HIGH)
        return code
    }

    private fun postWebhook(headers: Map<String, String>, body: ByteArray) = mockMvc.post("/api/v1/webhooks/sandbox") {
        headers.forEach { (k, v) -> header(k, v) }
        contentType = org.springframework.http.MediaType.APPLICATION_JSON
        content = body
    }

    private fun revenueEntries(collectionId: UUID) =
        jdbc.sql("select count(*) from monetization.revenue_entries where provider = 'sandbox' and provider_reference = :r").param("r", "sbx-$collectionId").query(Int::class.java).single()

    /** Makes an unresolved item eligible for the reconciler (it waits past the adapter timeout window). */
    private fun ageCollection(id: UUID) =
        jdbc.sql("update payments.collections set updated_at = now() - interval '10 minutes', last_checked_at = null where id = :id").param("id", id).update()

    @Test
    fun `signed success webhook completes checkout once and grants the plan`() {
        val user = actorOf(newUser())
        val started = checkout.checkout(user, plan(), "sandbox", "0977000000", "chk-${UUID.randomUUID()}")
        assertEquals(CollectionStatus.PENDING, started.status)
        assertEquals(9_900, started.amountMinor)
        assertEquals("…0000", started.payerHint)
        assertNull(entitlements.maxQuality(user.accountId, Instant.now()))

        sandbox.settle(WebhookSubject.COLLECTION, started.id, Instant.now().minusSeconds(1))
        val (headers, body) = sandbox.signedWebhook(WebhookSubject.COLLECTION, started.id, "evt-${UUID.randomUUID()}", Instant.now())
        postWebhook(headers, body).andExpect { status { isOk() }; jsonPath("$.outcome") { value("APPLIED") } }
        postWebhook(headers, body).andExpect { status { isOk() }; jsonPath("$.outcome") { value("DUPLICATE") } }

        assertEquals(CollectionStatus.SUCCEEDED, checkout.viewFor(user, started.id).status)
        assertEquals(StreamQuality.HIGH, entitlements.maxQuality(user.accountId, Instant.now()))
        assertEquals(1, revenueEntries(started.id))
    }

    @Test
    fun `a subscription payment books the VAT it contains (16 percent, price VAT-inclusive)`() {
        val user = actorOf(newUser())
        val started = checkout.checkout(user, plan(), "sandbox", "0977000000", "chk-${UUID.randomUUID()}")
        sandbox.settle(WebhookSubject.COLLECTION, started.id, Instant.now().minusSeconds(1))
        val (headers, body) = sandbox.signedWebhook(WebhookSubject.COLLECTION, started.id, "evt-${UUID.randomUUID()}", Instant.now())
        postWebhook(headers, body).andExpect { status { isOk() } }

        val (gross, tax) = jdbc.sql("select gross_minor, tax_minor from monetization.revenue_entries where provider_reference = :r")
            .param("r", "sbx-${started.id}").query { rs, _ -> rs.getLong(1) to rs.getLong(2) }.single()
        assertEquals(9_900, gross)
        assertEquals(1_366, tax, "9900 - round(9900 / 1.16)")
    }

    @Test
    fun `forged, stale and unknown-provider webhooks are refused`() {
        val started = checkout.checkout(actorOf(newUser()), plan(), "sandbox", "0977000001", "chk-${UUID.randomUUID()}")
        sandbox.settle(WebhookSubject.COLLECTION, started.id, Instant.now())
        val (headers, body) = sandbox.signedWebhook(WebhookSubject.COLLECTION, started.id, "evt-${UUID.randomUUID()}", Instant.now())

        val tampered = String(body).replace("9900", "1").toByteArray()
        postWebhook(headers, tampered).andExpect { status { isUnauthorized() } }
        val (staleHeaders, staleBody) = sandbox.signedWebhook(WebhookSubject.COLLECTION, started.id, "evt-${UUID.randomUUID()}", Instant.now().minusSeconds(600))
        postWebhook(staleHeaders, staleBody).andExpect { status { isUnauthorized() } }
        postWebhook(emptyMap(), body).andExpect { status { isUnauthorized() } }
        mockMvc.post("/api/v1/webhooks/nosuchprovider") { content = body }.andExpect { status { isNotFound() } }

        assertEquals(0, revenueEntries(started.id))
    }

    @Test
    fun `a rejected payer fails immediately without revenue`() {
        val started = checkout.checkout(actorOf(newUser()), plan(), "sandbox", "0977000005", "chk-${UUID.randomUUID()}")
        assertEquals(CollectionStatus.FAILED, started.status)
        assertEquals("account not found", started.failureReason)
    }

    @Test
    fun `a timeout after the provider accepted is resolved by querying, and applied exactly once`() {
        val user = actorOf(newUser())
        val started = checkout.checkout(user, plan(), "sandbox", "0977000006", "chk-${UUID.randomUUID()}")
        assertEquals(CollectionStatus.UNKNOWN, started.status, "a timeout is not a failure")

        ageCollection(started.id)
        reconciler.reconcileCollections()
        assertEquals(CollectionStatus.PENDING, checkout.viewFor(user, started.id).status)

        sandbox.settle(WebhookSubject.COLLECTION, started.id, Instant.now().minusSeconds(1))
        ageCollection(started.id)
        reconciler.reconcileCollections()
        ageCollection(started.id)
        reconciler.reconcileCollections()

        assertEquals(CollectionStatus.SUCCEEDED, checkout.viewFor(user, started.id).status)
        assertEquals(1, revenueEntries(started.id), "repeated reconciliation must not record revenue twice")
    }

    @Test
    fun `a timeout before the provider received the request resolves to failed`() {
        val user = actorOf(newUser())
        val started = checkout.checkout(user, plan(), "sandbox", "0977000007", "chk-${UUID.randomUUID()}")
        assertEquals(CollectionStatus.UNKNOWN, started.status)

        ageCollection(started.id)
        reconciler.reconcileCollections()

        assertEquals(CollectionStatus.FAILED, checkout.viewFor(user, started.id).status)
        assertNull(entitlements.maxQuality(user.accountId, Instant.now()))
    }

    @Test
    fun `a provider reporting a different amount is held for review and grants nothing`() {
        val user = actorOf(newUser())
        val started = checkout.checkout(user, plan(), "sandbox", "0977000002", "chk-${UUID.randomUUID()}")
        sandbox.settle(WebhookSubject.COLLECTION, started.id, Instant.now(), amountMinor = 100)
        val (headers, body) = sandbox.signedWebhook(WebhookSubject.COLLECTION, started.id, "evt-${UUID.randomUUID()}", Instant.now())

        postWebhook(headers, body).andExpect { status { isOk() } }

        assertEquals(CollectionStatus.AMOUNT_MISMATCH, checkout.viewFor(user, started.id).status)
        assertNull(entitlements.maxQuality(user.accountId, Instant.now()))
        assertEquals(0, revenueEntries(started.id))
    }

    @Test
    fun `checkout retries are idempotent and other users cannot see the checkout`() {
        val user = actorOf(newUser())
        val planCode = plan()
        val key = "chk-${UUID.randomUUID()}"
        val first = checkout.checkout(user, planCode, "sandbox", "0977000003", key)

        assertEquals(first.id, checkout.checkout(user, planCode, "sandbox", "0977000003", key).id)
        assertEquals(ErrorCode.IDEMPOTENCY_KEY_REUSED, assertFailsWith<DomainException> { checkout.checkout(user, plan(), "sandbox", "0977000003", key) }.code)
        assertEquals(ErrorCode.FORBIDDEN, assertFailsWith<DomainException> { checkout.viewFor(actorOf(newUser()), first.id) }.code)
        assertEquals(ErrorCode.VALIDATION_FAILED, assertFailsWith<DomainException> { checkout.checkout(user, planCode, "notconfigured", "0977000003", "k-${UUID.randomUUID()}") }.code)
    }
}
