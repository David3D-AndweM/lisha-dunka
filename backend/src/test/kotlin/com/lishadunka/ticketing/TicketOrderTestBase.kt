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

/** Shared fixtures for ticket-order tests: an event with a held reservation, placing orders, provider callbacks. */
abstract class TicketOrderTestBase : IntegrationTest() {

    @Autowired lateinit var ticketing: TicketingService
    @Autowired lateinit var reservations: ReservationService
    @Autowired lateinit var orders: OrderService
    @Autowired lateinit var providers: PaymentProviders
    @Autowired lateinit var reconciler: PaymentReconciler
    @Autowired lateinit var checkoutService: com.lishadunka.payments.CheckoutService
    @Autowired lateinit var payoutService: com.lishadunka.payments.PayoutService
    @Autowired lateinit var paymentsProperties: com.lishadunka.payments.PaymentsProperties
    @Autowired lateinit var txTemplate: org.springframework.transaction.support.TransactionTemplate

    protected val sandbox get() = providers.get("sandbox") as SandboxPaymentProvider

    protected data class Held(val buyer: Actor, val organizer: Actor, val eventId: UUID, val ticketTypeId: UUID, val reservation: Reservation)

    protected fun held(quantity: Int = 2, priceMinor: Long = 25_000, capacity: Int = 5): Held {
        val organizer = actorOf(newUser())
        val organizerId = ticketing.createOrganizer(organizer, "Lusaka Live")
        val eventId = ticketing.createEvent(organizer, organizerId, "Independence Concert", "Heroes Stadium", Instant.now().plus(30, ChronoUnit.DAYS))
        val typeId = ticketing.addTicketType(organizer, eventId, NewTicketType("General", priceMinor, CurrencyCode.of("ZMW"), capacity, 4))
        ticketing.openSales(organizer, eventId)
        val buyer = actorOf(newUser())
        return Held(buyer, organizer, eventId, typeId, reservations.reserve(buyer, eventId, typeId, quantity, "r-${UUID.randomUUID()}"))
    }

    protected fun place(h: Held, payer: String = "0977000000", key: String = "o-${UUID.randomUUID()}") =
        orders.place(h.buyer, h.reservation.id, "sandbox", payer, key)

    protected fun available(typeId: UUID) =
        jdbc.sql("select available from ticketing.ticket_types where id = :id").param("id", typeId).query(Int::class.java).single()

    protected fun tickets(reservationId: UUID) =
        jdbc.sql("select count(*) from ticketing.tickets where reservation_id = :id").param("id", reservationId).query(Int::class.java).single()

    protected fun expire(reservationId: UUID) =
        jdbc.sql("update ticketing.reservations set expires_at = now() - interval '1 second' where id = :id").param("id", reservationId).update()

    protected fun ageCollection(id: UUID) =
        jdbc.sql("update payments.collections set updated_at = now() - interval '10 minutes', last_checked_at = null where id = :id").param("id", id).update()

    protected fun deliverWebhook(orderId: UUID, eventId: String = "evt-${UUID.randomUUID()}", subject: WebhookSubject = WebhookSubject.COLLECTION) {
        val (headers, body) = sandbox.signedWebhook(subject, orderId, eventId, Instant.now())
        mockMvc.post("/api/v1/webhooks/sandbox") {
            headers.forEach { (k, v) -> header(k, v) }
            contentType = MediaType.APPLICATION_JSON
            content = body
        }.andExpect { status { isOk() } }
    }

    protected fun collection(orderId: UUID): Pair<String, CollectionStatus> =
        jdbc.sql("select purpose, status from payments.collections where id = :id").param("id", orderId)
            .query { rs, _ -> rs.getString(1) to CollectionStatus.valueOf(rs.getString(2)) }.single()
}
