package com.lishadunka.ticketing

import com.lishadunka.identity.Role
import com.lishadunka.payments.RefundReason
import com.lishadunka.payments.RefundService
import com.lishadunka.payments.RefundStatus
import com.lishadunka.payments.WebhookSubject
import com.lishadunka.shared.DomainException
import com.lishadunka.shared.ErrorCode
import com.lishadunka.shared.ForbiddenException
import com.lishadunka.support.RevenueFixtures
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * ADR 0003 (BP-10): a late payment is valid (tickets if seats remain, otherwise a full refund); an underpayment is
 * refunded in full; an overpayment issues the tickets and refunds the excess. The system proposes every refund with
 * its amount and note; a finance user decides. Ticket sales carry VAT (16%, price inclusive).
 */
class TicketRefundTest : TicketOrderTestBase() {
    @Autowired lateinit var refunds: RefundService
    @Autowired lateinit var fixtures: RevenueFixtures
    @Autowired lateinit var grants: com.lishadunka.identity.GrantService

    private fun pay(orderId: UUID, amountMinor: Long? = null) {
        sandbox.settle(WebhookSubject.COLLECTION, orderId, Instant.now(), amountMinor)
        deliverWebhook(orderId)
    }

    private fun journalLines(businessReference: String): List<Triple<String, String, Long>> =
        jdbc.sql(
            """
            select a.code, l.side, l.amount_minor from finance.journal_transactions t
              join finance.journal_lines l on l.transaction_id = t.id
              join finance.ledger_accounts a on a.id = l.account_id
             where t.business_reference = :ref order by l.side desc, a.code
            """,
        ).param("ref", businessReference).query { rs, _ -> Triple(rs.getString(1), rs.getString(2), rs.getLong(3)) }.list()

    // --- late payments are valid ---

    @Test
    fun `a payment confirmed after the hold expired and was released still gets tickets while seats remain`() {
        val h = held(quantity = 2)
        val order = place(h)
        expire(h.reservation.id)
        reservations.releaseExpired()
        assertEquals(5, available(h.ticketTypeId))

        pay(order.id)

        val paid = orders.viewFor(h.buyer, order.id)
        assertEquals(OrderStatus.PAID, paid.status)
        assertEquals(2, paid.ticketCodes.size)
        assertEquals(3, available(h.ticketTypeId), "the seats are taken again")
        assertTrue(refunds.forCollection(order.id).isEmpty())
    }

    @Test
    fun `a payment confirmed after expiry but before the sweep keeps its seats, and the sweep leaves them alone`() {
        val h = held(quantity = 2)
        val order = place(h)
        expire(h.reservation.id)
        pay(order.id)
        reservations.releaseExpired()

        assertEquals(OrderStatus.PAID, orders.viewFor(h.buyer, order.id).status)
        assertEquals(2, tickets(h.reservation.id))
        assertEquals(3, available(h.ticketTypeId))
    }

    @Test
    fun `a success reported after a failure is honoured too`() {
        val h = held(quantity = 2)
        val order = place(h)
        sandbox.fail(WebhookSubject.COLLECTION, order.id, "timeout at wallet")
        deliverWebhook(order.id)
        assertEquals(5, available(h.ticketTypeId))

        pay(order.id)

        assertEquals(OrderStatus.PAID, orders.viewFor(h.buyer, order.id).status)
        assertEquals(3, available(h.ticketTypeId))
    }

    @Test
    fun `a late payment when the seats have been sold is proposed for a full refund, and nothing is oversold`() {
        val h = held(quantity = 2, capacity = 2)
        val order = place(h)
        expire(h.reservation.id)
        reservations.releaseExpired()
        val rival = actorOf(newUser())
        reservations.reserve(rival, h.eventId, h.ticketTypeId, 2, "r-${UUID.randomUUID()}")
        assertEquals(0, available(h.ticketTypeId))

        pay(order.id)

        val view = orders.viewFor(h.buyer, order.id)
        assertEquals(OrderStatus.REFUND_PENDING, view.status)
        assertEquals(0, tickets(h.reservation.id))
        assertEquals(0, available(h.ticketTypeId))
        val refund = refunds.forCollection(order.id).single()
        assertEquals(RefundReason.LATE_NO_STOCK, refund.reason)
        assertEquals(50_000, refund.amountMinor)
        assertEquals(RefundStatus.PROPOSED, refund.status)
        assertTrue("sold out" in refund.note, refund.note)
    }

    // --- amounts that do not match ---

    @Test
    fun `an underpayment is not fulfilled, the seats go back, and the whole amount is proposed for refund`() {
        val h = held(quantity = 2)
        val order = place(h)
        pay(order.id, amountMinor = 30_000)

        val view = orders.viewFor(h.buyer, order.id)
        assertEquals(OrderStatus.REFUND_PENDING, view.status)
        assertEquals("Your payment did not match the amount due and will be refunded", view.failureReason)
        assertEquals(5, available(h.ticketTypeId))
        val refund = refunds.forCollection(order.id).single()
        assertEquals(RefundReason.UNDERPAYMENT, refund.reason)
        assertEquals(30_000, refund.amountMinor)
        assertTrue("K300.00" in refund.note && "K500.00" in refund.note, refund.note)
    }

    @Test
    fun `an overpayment issues the tickets and proposes the excess for refund with a note naming the order`() {
        val h = held(quantity = 2)
        val order = place(h)
        pay(order.id, amountMinor = 50_750)

        val view = orders.viewFor(h.buyer, order.id)
        assertEquals(OrderStatus.PAID, view.status)
        assertEquals(2, view.ticketCodes.size)
        val refund = refunds.forCollection(order.id).single()
        assertEquals(RefundReason.OVERPAYMENT_EXCESS, refund.reason)
        assertEquals(750, refund.amountMinor)
        assertTrue("Overpayment refund" in refund.note && order.id.toString().take(8) in refund.note, refund.note)
    }

    @Test
    fun `money received is held at the amount collected, whatever the outcome`() {
        val h = held()
        val order = place(h)
        pay(order.id, amountMinor = 30_000)
        assertEquals(
            listOf(Triple("PAYMENT_CLEARING:sandbox:ZMW", "D", 30_000L), Triple("TICKET_FUNDS_HELD:ZMW", "C", 30_000L)),
            journalLines("TICKET_FUNDS:sandbox:sbx-${order.id}"),
        )
    }

    // --- VAT on ticket sales ---

    @Test
    fun `a ticket sale moves the VAT in the order total from held funds to tax payable, once`() {
        val h = held(quantity = 2)
        val order = place(h)
        pay(order.id)
        deliverWebhook(order.id)

        assertEquals(
            listOf(Triple("TICKET_FUNDS_HELD:ZMW", "D", 6_897L), Triple("TAX_PAYABLE:ZMW", "C", 6_897L)),
            journalLines("TICKET_SALE_VAT:${order.id}"),
            "50000 - round(50000 / 1.16)",
        )
    }

    @Test
    fun `an unfulfilled order carries no VAT`() {
        val h = held(quantity = 2)
        val order = place(h)
        pay(order.id, amountMinor = 30_000)
        assertTrue(journalLines("TICKET_SALE_VAT:${order.id}").isEmpty())
    }

    // --- finance decides ---

    @Test
    fun `finance sees proposed refunds and an approved refund is paid back to the payer, then the order is refunded`() {
        val h = held(quantity = 2)
        val order = place(h)
        pay(order.id, amountMinor = 30_000)
        val operator = fixtures.platformActor(Role.FINANCE_OPERATOR)
        val proposed = refunds.list(operator, RefundStatus.PROPOSED).single { it.collectionId == order.id }

        val approved = refunds.decide(operator, proposed.id, approve = true, note = "underpaid at wallet; refund in full")
        assertEquals(RefundStatus.SUBMITTED, approved.status)
        assertEquals(
            listOf(Triple("TICKET_FUNDS_HELD:ZMW", "D", 30_000L), Triple("REFUND_TRANSIT:sandbox:ZMW", "C", 30_000L)),
            journalLines("REFUND:${proposed.id}"),
        )

        sandbox.settle(WebhookSubject.REFUND, proposed.id, Instant.now())
        deliverWebhook(proposed.id, subject = WebhookSubject.REFUND)

        assertEquals(RefundStatus.SUCCEEDED, refunds.forCollection(order.id).single().status)
        assertEquals(OrderStatus.REFUNDED, orders.viewFor(h.buyer, order.id).status)
        assertEquals(
            listOf(Triple("REFUND_TRANSIT:sandbox:ZMW", "D", 30_000L), Triple("PAYMENT_CLEARING:sandbox:ZMW", "C", 30_000L)),
            journalLines("REFUND_SETTLED:${proposed.id}"),
        )
    }

    @Test
    fun `a refund the provider fails is reversed in the ledger and can be proposed again`() {
        val h = held(quantity = 2)
        val order = place(h)
        pay(order.id, amountMinor = 30_000)
        val operator = fixtures.platformActor(Role.FINANCE_OPERATOR)
        val refund = refunds.forCollection(order.id).single()
        refunds.decide(operator, refund.id, approve = true, note = "refund")
        sandbox.fail(WebhookSubject.REFUND, refund.id, "wallet closed")
        jdbc.sql("update payments.refunds set updated_at = now() - interval '10 minutes', last_checked_at = null where id = :id").param("id", refund.id).update()
        reconciler.reconcileRefunds()

        assertEquals(RefundStatus.FAILED, refunds.forCollection(order.id).single().status)
        assertEquals(OrderStatus.REFUND_PENDING, orders.viewFor(h.buyer, order.id).status)
        val again = refunds.repropose(operator, refund.id, "payer gave a new wallet number by phone")
        assertEquals(RefundStatus.PROPOSED, again.status)
        assertEquals(30_000, again.amountMinor)
    }

    @Test
    fun `a rejected refund records who decided and why, and moves no money`() {
        val h = held(quantity = 2)
        val order = place(h)
        pay(order.id, amountMinor = 50_750)
        val operator = fixtures.platformActor(Role.FINANCE_OPERATOR)
        val refund = refunds.forCollection(order.id).single()

        val rejected = refunds.decide(operator, refund.id, approve = false, note = "buyer asked to keep it as credit")
        assertEquals(RefundStatus.REJECTED, rejected.status)
        assertTrue(journalLines("REFUND:${refund.id}").isEmpty())
        assertFailsWith<DomainException> { refunds.decide(operator, refund.id, approve = true, note = "changed my mind") }
    }

    @Test
    fun `only finance can decide, a note is required, and refunds never exceed what was collected`() {
        val h = held(quantity = 2)
        val order = place(h)
        pay(order.id, amountMinor = 30_000)
        val refund = refunds.forCollection(order.id).single()

        assertFailsWith<ForbiddenException> { refunds.decide(h.buyer, refund.id, approve = true, note = "me") }
        assertFailsWith<ForbiddenException> { refunds.list(h.organizer, RefundStatus.PROPOSED) }
        val operator = fixtures.platformActor(Role.FINANCE_OPERATOR)
        assertEquals(ErrorCode.VALIDATION_FAILED, assertFailsWith<DomainException> { refunds.decide(operator, refund.id, approve = true, note = " ") }.code)
        assertEquals(ErrorCode.CONFLICT, assertFailsWith<DomainException> { refunds.repropose(operator, refund.id, "not failed") }.code)
    }

    @Test
    fun `finance can work the queue over HTTP`() {
        val h = held(quantity = 2)
        val order = place(h)
        pay(order.id, amountMinor = 30_000)
        val user = newUser(strongAuth = true)
        grants.grantPlatformRoleBySystem(actorOf(user).accountId, Role.FINANCE_OPERATOR, "test")
        val refund = refunds.forCollection(order.id).single()

        mockMvc.get("/api/v1/finance/refunds") { with(asUser(user)); param("status", "PROPOSED") }
            .andExpect { status { isOk() }; jsonPath("$[?(@.id == '${refund.id}')].amountMinor") { value(30_000) } }
        mockMvc.post("/api/v1/finance/refunds/${refund.id}/decision") {
            with(asUser(user)); contentType = MediaType.APPLICATION_JSON; content = """{"approve":true,"note":"refund in full"}"""
        }.andExpect { status { isOk() }; header { string("Cache-Control", "no-store") } }
        mockMvc.get("/api/v1/finance/refunds") { with(asUser(newUser(strongAuth = true))); param("status", "PROPOSED") }
            .andExpect { status { isForbidden() } }
        assertEquals(RefundStatus.SUBMITTED, refunds.forCollection(order.id).single().status)
    }

    @Test
    fun `refunds of one payment can never add up to more than was collected`() {
        val h = held(quantity = 2)
        val order = place(h)
        pay(order.id, amountMinor = 50_750) // 750 excess already proposed
        val ex = assertFailsWith<DomainException> {
            txTemplate.execute { refunds.propose(order.id, RefundReason.LATE_NO_STOCK, 50_001, "would exceed") }
        }
        assertEquals(ErrorCode.CONFLICT, ex.code)
        txTemplate.execute { refunds.propose(order.id, RefundReason.LATE_NO_STOCK, 50_000, "exactly the rest") }
    }

    @Test
    fun `paying back an overpayment's excess leaves the order paid, with its tickets`() {
        val h = held(quantity = 2)
        val order = place(h)
        pay(order.id, amountMinor = 50_750)
        val refund = refunds.forCollection(order.id).single()
        refunds.decide(fixtures.platformActor(Role.FINANCE_OPERATOR), refund.id, approve = true, note = "excess back to payer")
        sandbox.settle(WebhookSubject.REFUND, refund.id, Instant.now())
        deliverWebhook(refund.id, subject = WebhookSubject.REFUND)

        assertEquals(RefundStatus.SUCCEEDED, refunds.forCollection(order.id).single().status)
        val view = orders.viewFor(h.buyer, order.id)
        assertEquals(OrderStatus.PAID, view.status)
        assertEquals(2, view.ticketCodes.size)
    }


    @Test
    fun `concurrent proposals for the same payment cannot together exceed what was collected`() {
        val h = held(quantity = 2)
        val order = place(h)
        pay(order.id) // exactly 50000 collected, nothing refunded yet
        val pool = java.util.concurrent.Executors.newFixedThreadPool(6)
        val go = java.util.concurrent.CountDownLatch(1)

        // Each proposal asks for 40% of the payment, under a different reason, so only two can ever be allowed.
        val results = RefundReason.entries.flatMap { reason ->
            (1..2).map {
                pool.submit<Result<Unit>> {
                    go.await()
                    runCatching { txTemplate.executeWithoutResult { refunds.propose(order.id, reason, 20_000, "concurrent $reason") } }
                }
            }
        }
        go.countDown()
        val outcomes = results.map { it.get(60, java.util.concurrent.TimeUnit.SECONDS) }
        pool.shutdown()

        assertTrue(outcomes.any { it.isFailure }, "the ceiling must refuse some of them")
        val committed = refunds.forCollection(order.id).filter { it.status != RefundStatus.REJECTED && it.status != RefundStatus.FAILED }.sumOf { it.amountMinor }
        assertTrue(committed <= 50_000, "committed refunds were $committed of 50000 collected")
    }

}
