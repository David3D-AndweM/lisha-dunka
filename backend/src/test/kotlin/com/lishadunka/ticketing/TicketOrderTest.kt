package com.lishadunka.ticketing

import com.lishadunka.identity.Actor
import com.lishadunka.payments.CollectionStatus
import com.lishadunka.payments.PaymentProviders
import com.lishadunka.payments.PaymentReconciler
import com.lishadunka.payments.SandboxPaymentProvider
import com.lishadunka.payments.WebhookSubject
import com.lishadunka.shared.CurrencyCode
import com.lishadunka.shared.DomainException
import com.lishadunka.shared.ErrorCode
import com.lishadunka.support.IntegrationTest
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.put
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * TDS §12.2 / BP-10 / EV-10: a reservation becomes tickets only through a confirmed payment. The order is a saga:
 * the order and its payment collection are created together, the provider is called outside any transaction, and the
 * payment's final state drives issuance or release of stock. Late and different-amount payments, and refunds, are
 * covered by TicketRefundTest (ADR 0003). Duplicate callbacks have no second effect.
 */
class TicketOrderTest : TicketOrderTestBase() {
    @Autowired lateinit var refundService: com.lishadunka.payments.RefundService


    @Test
    fun `a confirmed payment issues the tickets exactly once, for the server-computed total`() {
        val h = held(quantity = 2)
        val order = place(h)
        assertEquals(OrderStatus.PAYMENT_PENDING, order.status)
        assertEquals(50_000, order.amountMinor)
        assertEquals("ZMW", order.currency)
        assertEquals("TICKET_ORDER" to CollectionStatus.PENDING, collection(order.id))
        assertEquals(0, tickets(h.reservation.id), "a reservation is not a ticket")

        sandbox.settle(WebhookSubject.COLLECTION, order.id, Instant.now().minusSeconds(1))
        val eventId = "evt-${UUID.randomUUID()}"
        deliverWebhook(order.id, eventId)
        deliverWebhook(order.id, eventId) // duplicate delivery
        deliverWebhook(order.id) // a second event for the same payment
        ageCollection(order.id)
        reconciler.reconcileCollections()

        val paid = orders.viewFor(h.buyer, order.id)
        assertEquals(OrderStatus.PAID, paid.status)
        assertEquals(2, paid.ticketCodes.toSet().size)
        assertEquals(2, tickets(h.reservation.id))
        assertEquals(3, available(h.ticketTypeId), "issued tickets keep their stock")
    }

    /** Lines of the ticket-funds journal(s) for a collection: (account code, side, amount). */
    private fun ticketFundsLines(orderId: UUID): List<Triple<String, String, Long>> =
        jdbc.sql(
            """
            select a.code, l.side, l.amount_minor from finance.journal_transactions t
              join finance.journal_lines l on l.transaction_id = t.id
              join finance.ledger_accounts a on a.id = l.account_id
             where t.business_reference = :ref order by l.side desc, a.code
            """,
        ).param("ref", "TICKET_FUNDS:sandbox:sbx-$orderId").query { rs, _ -> Triple(rs.getString(1), rs.getString(2), rs.getLong(3)) }.list()

    @Test
    fun `money paid for tickets is held for organisers as a liability, never booked as platform revenue (D-09 option A)`() {
        val h = held()
        val order = place(h)
        sandbox.settle(WebhookSubject.COLLECTION, order.id, Instant.now().minusSeconds(1))
        deliverWebhook(order.id)
        deliverWebhook(order.id) // redelivery
        reconciler.reconcileCollections()

        assertEquals(OrderStatus.PAID, orders.viewFor(h.buyer, order.id).status)
        assertEquals(
            listOf(Triple("PAYMENT_CLEARING:sandbox:ZMW", "D", order.amountMinor), Triple("TICKET_FUNDS_HELD:ZMW", "C", order.amountMinor)),
            ticketFundsLines(order.id),
            "booked exactly once",
        )
        val revenue = jdbc.sql("select count(*) from monetization.revenue_entries where provider_reference = :r").param("r", "sbx-${order.id}")
            .query(Int::class.java).single()
        assertEquals(0, revenue)
    }

    @Test
    fun `a refused payment books nothing`() {
        val h = held()
        val order = place(h)
        sandbox.fail(WebhookSubject.COLLECTION, order.id, "insufficient funds")
        deliverWebhook(order.id)

        assertEquals(OrderStatus.PAYMENT_FAILED, orders.viewFor(h.buyer, order.id).status)
        assertEquals(emptyList(), ticketFundsLines(order.id))
    }

    @Test
    fun `a payment the provider refuses at once fails the order and returns the stock immediately`() {
        val h = held(quantity = 3)
        assertEquals(2, available(h.ticketTypeId))

        val order = place(h, payer = "0977000005")

        assertEquals(OrderStatus.PAYMENT_FAILED, order.status)
        assertEquals("account not found", order.failureReason)
        assertEquals(5, available(h.ticketTypeId))
        reservations.releaseExpired()
        assertEquals(5, available(h.ticketTypeId), "stock is returned exactly once")
    }

    @Test
    fun `a payment that fails later returns the stock exactly once`() {
        val h = held(quantity = 2)
        val order = place(h)

        sandbox.fail(WebhookSubject.COLLECTION, order.id, "insufficient funds")
        deliverWebhook(order.id)
        deliverWebhook(order.id)
        expire(h.reservation.id)
        reservations.releaseExpired()

        val failed = orders.viewFor(h.buyer, order.id)
        assertEquals(OrderStatus.PAYMENT_FAILED, failed.status)
        assertEquals("insufficient funds", failed.failureReason)
        assertEquals(5, available(h.ticketTypeId))
        assertEquals(0, tickets(h.reservation.id))
    }

    @Test
    fun `a request the provider never received resolves to failed and returns the stock`() {
        val h = held(quantity = 1)
        val order = place(h, payer = "0977000007")
        assertEquals(OrderStatus.PAYMENT_PENDING, order.status, "a timeout is not a failure")
        assertEquals(4, available(h.ticketTypeId))

        ageCollection(order.id)
        reconciler.reconcileCollections()

        assertEquals(OrderStatus.PAYMENT_FAILED, orders.viewFor(h.buyer, order.id).status)
        assertEquals(5, available(h.ticketTypeId))
    }

    @Test
    fun `a free reservation is confirmed without a payment`() {
        val h = held(quantity = 2, priceMinor = 0)
        val order = orders.place(h.buyer, h.reservation.id, null, null, "o-${UUID.randomUUID()}")

        assertEquals(OrderStatus.PAID, order.status)
        assertEquals(0, order.amountMinor)
        assertEquals(2, order.ticketCodes.size)
        assertEquals(0, jdbc.sql("select count(*) from payments.collections where id = :id").param("id", order.id).query(Int::class.java).single())
    }

    @Test
    fun `a paid reservation needs a provider and payer`() {
        val h = held()
        val ex = assertFailsWith<DomainException> { orders.place(h.buyer, h.reservation.id, null, null, "o-${UUID.randomUUID()}") }
        assertEquals(ErrorCode.VALIDATION_FAILED, ex.code)
        assertEquals(3, available(h.ticketTypeId), "nothing changed")
    }

    @Test
    fun `retries are idempotent, a reservation is ordered once, and only its holder may order or view it`() {
        val h = held()
        val key = "o-${UUID.randomUUID()}"
        val first = place(h, key = key)
        assertEquals(first.id, place(h, key = key).id)

        assertEquals(ErrorCode.CONFLICT, assertFailsWith<DomainException> { place(h) }.code, "second order for one reservation")
        assertEquals(ErrorCode.IDEMPOTENCY_KEY_REUSED, assertFailsWith<DomainException> { place(h, payer = "0977000001", key = key) }.code)

        val stranger = actorOf(newUser())
        assertEquals(ErrorCode.NOT_FOUND, assertFailsWith<DomainException> { orders.place(stranger, h.reservation.id, "sandbox", "0977000000", "s-${UUID.randomUUID()}") }.code)
        assertEquals(ErrorCode.NOT_FOUND, assertFailsWith<DomainException> { orders.viewFor(stranger, first.id) }.code)
    }

    @Test
    fun `an expired or released reservation cannot be ordered`() {
        val h = held()
        expire(h.reservation.id)
        assertEquals(ErrorCode.RESERVATION_EXPIRED, assertFailsWith<DomainException> { place(h) }.code)
        reservations.releaseExpired()
        assertEquals(ErrorCode.RESERVATION_EXPIRED, assertFailsWith<DomainException> { place(h) }.code)
        assertEquals(0, jdbc.sql("select count(*) from ticketing.orders where reservation_id = :id").param("id", h.reservation.id).query(Int::class.java).single())
    }

    @Test
    fun `the HTTP API places an order with an idempotency key and shows tickets only to the buyer`() {
        val organizer = actorOf(newUser())
        val organizerId = ticketing.createOrganizer(organizer, "Lusaka Live")
        val eventId = ticketing.createEvent(organizer, organizerId, "Gig", "Venue", Instant.now().plus(3, ChronoUnit.DAYS))
        val typeId = ticketing.addTicketType(organizer, eventId, NewTicketType("GA", 10_000, CurrencyCode.of("ZMW"), 5, 2))
        ticketing.openSales(organizer, eventId)
        val user = newUser()
        val reservation = reservations.reserve(actorOf(user), eventId, typeId, 1, "r-${UUID.randomUUID()}")
        val body = """{"reservationId":"${reservation.id}","provider":"sandbox","payer":"0977000000"}"""

        mockMvc.post("/api/v1/orders") { with(asUser(user)); contentType = MediaType.APPLICATION_JSON; content = body }
            .andExpect { status { isBadRequest() } } // no Idempotency-Key
        val location = mockMvc.post("/api/v1/orders") {
            with(asUser(user)); header("Idempotency-Key", "http-${UUID.randomUUID()}"); contentType = MediaType.APPLICATION_JSON; content = body
        }.andExpect {
            status { isCreated() }
            jsonPath("$.status") { value("PAYMENT_PENDING") }
            jsonPath("$.amountMinor") { value(10_000) }
        }.andReturn().response.contentAsString.let { requireNotNull(Regex("\"id\":\"([0-9a-f-]{36})\"").find(it)).groupValues[1] }

        mockMvc.get("/api/v1/orders/$location") { with(asUser(user)) }.andExpect {
            status { isOk() }
            jsonPath("$.ticketCodes.length()") { value(0) }
            header { string("Cache-Control", "no-store") } // ticket codes are bearer credentials
        }
        mockMvc.get("/api/v1/orders/$location") { with(asUser(newUser())) }.andExpect { status { isNotFound() } }
    }

    private fun expiresAt(reservationId: UUID): Instant =
        jdbc.sql("select expires_at from ticketing.reservations where id = :id").param("id", reservationId).query(java.sql.Timestamp::class.java).single().toInstant()

    @Test
    fun `placing an order keeps the hold for the payment window, so a slow approval is not a late payment`() {
        val h = held()
        jdbc.sql("update ticketing.reservations set expires_at = now() + interval '5 seconds' where id = :id").param("id", h.reservation.id).update()

        place(h)

        assertTrue(expiresAt(h.reservation.id).isAfter(Instant.now().plus(14, ChronoUnit.MINUTES)), "hold extended to the payment window")
        reservations.releaseExpired()
        assertEquals(3, available(h.ticketTypeId), "the sweep leaves an order awaiting payment alone")
    }

    @Test
    fun `if ticketing cannot apply a payment outcome, the payment state rolls back and the webhook asks the provider to retry`() {
        val h = held(quantity = 2)
        val order = place(h)
        // Corrupt the stock so returning it violates the inventory bounds and the listener throws.
        jdbc.sql("update ticketing.ticket_types set available = capacity where id = :id").param("id", h.ticketTypeId).update()
        sandbox.fail(WebhookSubject.COLLECTION, order.id, "insufficient funds")
        val (headers, body) = sandbox.signedWebhook(WebhookSubject.COLLECTION, order.id, "evt-${UUID.randomUUID()}", Instant.now())
        fun post() = mockMvc.post("/api/v1/webhooks/sandbox") {
            headers.forEach { (k, v) -> header(k, v) }
            contentType = MediaType.APPLICATION_JSON
            content = body
        }

        post().andExpect { status { isServiceUnavailable() } }
        assertEquals("TICKET_ORDER" to CollectionStatus.PENDING, collection(order.id), "payment state rolled back with the failed listener")
        assertEquals(OrderStatus.PAYMENT_PENDING, orders.viewFor(h.buyer, order.id).status)

        jdbc.sql("update ticketing.ticket_types set available = 3 where id = :id").param("id", h.ticketTypeId).update()
        post().andExpect { status { isOk() }; jsonPath("$.outcome") { value("APPLIED") } } // same event id: not swallowed as a duplicate
        assertEquals(OrderStatus.PAYMENT_FAILED, orders.viewFor(h.buyer, order.id).status)
        assertEquals(5, available(h.ticketTypeId))
    }

    @Test
    fun `concurrent retries with one idempotency key return the same order`() {
        val h = held()
        val key = "o-${UUID.randomUUID()}"
        val pool = Executors.newFixedThreadPool(4)
        val go = CountDownLatch(1)
        val results = (1..4).map { pool.submit<UUID> { go.await(); place(h, key = key).id } }
        go.countDown()
        val ids = results.map { it.get(30, TimeUnit.SECONDS) }
        pool.shutdown()
        assertEquals(1, ids.toSet().size)
    }

    @Test
    fun `one idempotency key used concurrently for two reservations is refused cleanly for the second`() {
        val first = held()
        val second = reservations.reserve(first.buyer, jdbc.sql("select event_id from ticketing.ticket_types where id = :id").param("id", first.ticketTypeId)
            .query(UUID::class.java).single(), first.ticketTypeId, 1, "r-${UUID.randomUUID()}")
        val key = "o-${UUID.randomUUID()}"
        val pool = Executors.newFixedThreadPool(2)
        val go = CountDownLatch(1)
        val outcomes = listOf(first.reservation.id, second.id).map { r ->
            pool.submit<Result<TicketOrder>> { go.await(); runCatching { orders.place(first.buyer, r, "sandbox", "0977000000", key) } }
        }
        go.countDown()
        val results = outcomes.map { it.get(30, TimeUnit.SECONDS) }
        pool.shutdown()

        assertEquals(1, results.count { it.isSuccess })
        assertEquals(ErrorCode.IDEMPOTENCY_KEY_REUSED, (results.single { it.isFailure }.exceptionOrNull() as? DomainException)?.code)
    }

    @Test
    fun `ordering a reservation that is already confirmed is a conflict, not an expiry`() {
        val h = held(priceMinor = 0)
        orders.place(h.buyer, h.reservation.id, null, null, "o-${UUID.randomUUID()}")
        assertEquals(ErrorCode.CONFLICT, assertFailsWith<DomainException> { orders.place(h.buyer, h.reservation.id, null, null, "o-${UUID.randomUUID()}") }.code)
    }


    @Test
    fun `one order that cannot be applied does not stop the reconciler resolving the others`() {
        val poisoned = held(quantity = 2)
        val poisonedOrder = place(poisoned)
        jdbc.sql("update ticketing.ticket_types set available = capacity where id = :id").param("id", poisoned.ticketTypeId).update()
        sandbox.fail(WebhookSubject.COLLECTION, poisonedOrder.id, "insufficient funds")
        val healthy = held(quantity = 1)
        val healthyOrder = place(healthy)
        sandbox.settle(WebhookSubject.COLLECTION, healthyOrder.id, Instant.now())
        // The poisoned order is older, so it is first in the reconciler's queue.
        jdbc.sql("update payments.collections set updated_at = now() - interval '20 minutes', last_checked_at = null where id = :id").param("id", poisonedOrder.id).update()
        ageCollection(healthyOrder.id)

        reconciler.reconcileCollections()

        assertEquals(OrderStatus.PAID, orders.viewFor(healthy.buyer, healthyOrder.id).status)
        assertEquals(OrderStatus.PAYMENT_PENDING, orders.viewFor(poisoned.buyer, poisonedOrder.id).status)
        val checked = jdbc.sql("select last_checked_at is not null from payments.collections where id = :id").param("id", poisonedOrder.id)
            .query(Boolean::class.java).single()
        assertTrue(checked, "a failing item is pushed back, so it cannot pin the head of the queue")
    }


    @Test
    fun `nothing stored about the payer can be recomputed from their phone number alone`() {
        val h = held()
        val order = place(h, payer = "0977000000")
        val unkeyed = com.lishadunka.shared.Hashing.sha256Hex("payer:0977000000")
        val (payerHash, collectionRequest) = jdbc.sql("select payer_hash, request_hash from payments.collections where id = :id").param("id", order.id)
            .query { rs, _ -> rs.getString(1) to rs.getString(2) }.single()
        val orderRequest = jdbc.sql("select request_hash from ticketing.orders where id = :id").param("id", order.id).query(String::class.java).single()

        assertTrue(payerHash.startsWith("v1:") && unkeyed !in payerHash)
        assertTrue(collectionRequest != com.lishadunka.shared.Hashing.sha256Hex("${order.id}|sandbox|$unkeyed"))
        assertTrue(orderRequest != com.lishadunka.shared.Hashing.sha256Hex("${h.reservation.id}|sandbox|$unkeyed"))
    }


    @Test
    fun `a provider callback sent with PUT (as MTN does) is handled like one sent with POST`() {
        val h = held()
        val order = place(h)
        sandbox.settle(WebhookSubject.COLLECTION, order.id, Instant.now().minusSeconds(1))
        val (headers, body) = sandbox.signedWebhook(WebhookSubject.COLLECTION, order.id, "evt-${UUID.randomUUID()}", Instant.now())
        mockMvc.put("/api/v1/webhooks/sandbox") {
            headers.forEach { (k, v) -> header(k, v) }
            contentType = MediaType.APPLICATION_JSON
            content = body
        }.andExpect { status { isOk() } }

        assertEquals(OrderStatus.PAID, orders.viewFor(h.buyer, order.id).status)
    }


    /** Behaves like MTN: callbacks carry no signature, so they only name a request; status comes from queries. */
    private inner class UnsignedSandbox(private val failQueries: Boolean = false) : com.lishadunka.payments.PaymentProvider by sandbox {
        val statusQueries = java.util.concurrent.atomic.AtomicInteger()
        override fun collectionStatus(reference: UUID): com.lishadunka.payments.ProviderStatus {
            statusQueries.incrementAndGet()
            if (failQueries) throw com.lishadunka.payments.ProviderOutcomeUnknownException("provider down")
            return sandbox.collectionStatus(reference)
        }
        override fun verifyWebhook(headers: Map<String, String>, body: ByteArray, now: Instant): com.lishadunka.payments.WebhookEvent {
            val node = tools.jackson.databind.json.JsonMapper.builder().build().readTree(body)
            return com.lishadunka.payments.WebhookEvent(node.get("eventId").asString(), WebhookSubject.COLLECTION, UUID.fromString(node.get("reference").asString()),
                com.lishadunka.payments.ProviderStatus.Pending, requiresStatusConfirmation = true)
        }
    }

    private fun unsignedWebhooks(provider: UnsignedSandbox) = com.lishadunka.payments.PaymentWebhookService(
        jdbc, PaymentProviders(listOf(provider)), checkoutService, payoutService, txTemplate, java.time.Clock.systemUTC(), paymentsProperties, refundService,
    )

    private fun forged(reference: UUID, eventId: String = "evt-${UUID.randomUUID()}") =
        """{"eventId":"$eventId","reference":"$reference","status":"SUCCEEDED"}""".toByteArray()

    private fun inboxRows(): Int = jdbc.sql("select count(*) from payments.webhook_inbox").query(Int::class.java).single()

    @Test
    fun `an unsigned callback for a reference we never issued costs no provider call and no inbox row`() {
        val provider = UnsignedSandbox()
        val before = inboxRows()
        val outcome = unsignedWebhooks(provider).receive("sandbox", emptyMap(), forged(UUID.randomUUID()))

        assertEquals(com.lishadunka.payments.WebhookOutcome.UNKNOWN_REFERENCE, outcome)
        assertEquals(0, provider.statusQueries.get())
        assertEquals(before, inboxRows())
    }

    @Test
    fun `an unsigned callback cannot fail a young payment just because the provider has no record of it yet`() {
        val h = held()
        val order = place(h, payer = "0977000007") // our call timed out before reaching the provider: it has no record
        unsignedWebhooks(UnsignedSandbox()).receive("sandbox", emptyMap(), forged(order.id))

        assertEquals(OrderStatus.PAYMENT_PENDING, orders.viewFor(h.buyer, order.id).status, "only the reconciler, after recheck-after, may conclude it never arrived")
    }

    @Test
    fun `a forged callback cannot use up the event id of the genuine one`() {
        val h = held()
        val order = place(h)
        val webhooks = unsignedWebhooks(UnsignedSandbox())
        webhooks.receive("sandbox", emptyMap(), forged(order.id, eventId = "mtn-like-id"))   // while still pending
        sandbox.settle(WebhookSubject.COLLECTION, order.id, Instant.now().minusSeconds(1))
        webhooks.receive("sandbox", emptyMap(), forged(order.id, eventId = "mtn-like-id"))   // the genuine one, same claimed id

        assertEquals(OrderStatus.PAID, orders.viewFor(h.buyer, order.id).status)
    }

    @Test
    fun `when the provider cannot be asked, the callback is answered retry-later`() {
        val h = held()
        val order = place(h)
        val ex = assertFailsWith<DomainException> { unsignedWebhooks(UnsignedSandbox(failQueries = true)).receive("sandbox", emptyMap(), forged(order.id)) }
        assertEquals(ErrorCode.DEPENDENCY_UNAVAILABLE, ex.code)
    }

}
