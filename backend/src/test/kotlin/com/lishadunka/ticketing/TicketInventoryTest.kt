package com.lishadunka.ticketing

import com.lishadunka.identity.Actor
import com.lishadunka.shared.CurrencyCode
import com.lishadunka.shared.DomainException
import com.lishadunka.shared.ErrorCode
import com.lishadunka.support.IntegrationTest
import org.springframework.beans.factory.annotation.Autowired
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

/** EV-10: no oversell under contention, exactly-once expiry, late payment handling and single-use check-in. */
class TicketInventoryTest : IntegrationTest() {

    @Autowired lateinit var ticketing: TicketingService
    @Autowired lateinit var reservations: ReservationService

    private data class OnSale(val organizer: Actor, val eventId: UUID, val ticketTypeId: UUID)

    private fun eventOnSale(capacity: Int, maxPerOrder: Int = 4): OnSale {
        val organizer = actorOf(newUser())
        val organizerId = ticketing.createOrganizer(organizer, "Lusaka Live")
        val eventId = ticketing.createEvent(organizer, organizerId, "Independence Concert", "Heroes Stadium", Instant.now().plus(30, ChronoUnit.DAYS))
        val typeId = ticketing.addTicketType(organizer, eventId, NewTicketType("General", 25_000, CurrencyCode.of("ZMW"), capacity, maxPerOrder))
        ticketing.openSales(organizer, eventId)
        return OnSale(organizer, eventId, typeId)
    }

    private fun available(typeId: UUID) =
        jdbc.sql("select available from ticketing.ticket_types where id = :id").param("id", typeId).query(Int::class.java).single()

    private fun expire(reservationId: UUID) {
        jdbc.sql("update ticketing.reservations set expires_at = now() - interval '1 second' where id = :id").param("id", reservationId).update()
    }

    @Test
    fun `concurrent buyers can never oversell inventory`() {
        val sale = eventOnSale(capacity = 10)
        val buyers = (1..60).map { actorOf(newUser()) }
        val pool = Executors.newFixedThreadPool(24)
        val start = CountDownLatch(1)
        val outcomes = buyers.map { buyer ->
            pool.submit<Result<Reservation>> {
                start.await()
                runCatching { reservations.reserve(buyer, sale.eventId, sale.ticketTypeId, 1, "buy-${buyer.accountId}") }
            }
        }
        start.countDown()
        val results = outcomes.map { it.get(60, TimeUnit.SECONDS) }
        pool.shutdown()

        assertEquals(10, results.count { it.isSuccess })
        assertTrue(results.filter { it.isFailure }.all { (it.exceptionOrNull() as? DomainException)?.code == ErrorCode.INSUFFICIENT_INVENTORY })
        assertEquals(0, available(sale.ticketTypeId))
    }

    @Test
    fun `server computes the total and a retried reservation is idempotent`() {
        val sale = eventOnSale(capacity = 5)
        val buyer = actorOf(newUser())

        val key = "key-${UUID.randomUUID()}"

        val first = reservations.reserve(buyer, sale.eventId, sale.ticketTypeId, 2, key)
        val retry = reservations.reserve(buyer, sale.eventId, sale.ticketTypeId, 2, key)

        assertEquals(first.id, retry.id)
        assertEquals(50_000, first.totalMinor)
        assertEquals("ZMW", first.currency)
        assertEquals(3, available(sale.ticketTypeId), "retry must not decrement inventory again")
        val reused = assertFailsWith<DomainException> { reservations.reserve(buyer, sale.eventId, sale.ticketTypeId, 1, key) }
        assertEquals(ErrorCode.IDEMPOTENCY_KEY_REUSED, reused.code)
    }

    @Test
    fun `expired holds release inventory exactly once and late payment is rejected`() {
        val sale = eventOnSale(capacity = 3)
        val buyer = actorOf(newUser())
        val held = reservations.reserve(buyer, sale.eventId, sale.ticketTypeId, 3, "k-${UUID.randomUUID()}")
        assertEquals(0, available(sale.ticketTypeId))

        expire(held.id)
        val ex = assertFailsWith<DomainException> { reservations.confirm(held.id) }
        assertEquals(ErrorCode.RESERVATION_EXPIRED, ex.code)

        assertTrue(reservations.releaseExpired() >= 1)
        reservations.releaseExpired()
        assertEquals(3, available(sale.ticketTypeId))
    }

    @Test
    fun `confirmation issues opaque tickets once and check-in is single use`() {
        val sale = eventOnSale(capacity = 5)
        val buyer = actorOf(newUser())
        val held = reservations.reserve(buyer, sale.eventId, sale.ticketTypeId, 2, "k-${UUID.randomUUID()}")

        val codes = reservations.confirm(held.id)
        assertEquals(codes, reservations.confirm(held.id), "duplicate payment callback has no second effect")
        assertEquals(2, codes.toSet().size)
        assertTrue(codes.all { it.length == 22 })

        ticketing.checkIn(sale.organizer, codes[0])
        val replay = assertFailsWith<DomainException> { ticketing.checkIn(sale.organizer, codes[0]) }
        assertEquals(ErrorCode.CONFLICT, replay.code)
        val outsider = assertFailsWith<DomainException> { ticketing.checkIn(actorOf(newUser()), codes[1]) }
        assertEquals(ErrorCode.FORBIDDEN, outsider.code)
    }

    @Test
    fun `orders above the per-order limit, ticket types from another event, and closed sales are rejected`() {
        val sale = eventOnSale(capacity = 10, maxPerOrder = 2)
        val other = eventOnSale(capacity = 10)
        val buyer = actorOf(newUser())

        assertEquals(ErrorCode.VALIDATION_FAILED, assertFailsWith<DomainException> { reservations.reserve(buyer, sale.eventId, sale.ticketTypeId, 3, "a-${UUID.randomUUID()}") }.code)
        assertEquals(ErrorCode.NOT_FOUND, assertFailsWith<DomainException> { reservations.reserve(buyer, other.eventId, sale.ticketTypeId, 1, "b-${UUID.randomUUID()}") }.code)
        assertEquals(10, available(sale.ticketTypeId))

        val organizer = actorOf(newUser())
        val draftEvent = ticketing.createEvent(organizer, ticketing.createOrganizer(organizer, "Org"), "Draft", "Venue", Instant.now().plus(1, ChronoUnit.DAYS))
        val draftType = ticketing.addTicketType(organizer, draftEvent, NewTicketType("GA", 100, CurrencyCode.of("ZMW"), 5, 2))
        assertEquals(ErrorCode.CONFLICT, assertFailsWith<DomainException> { reservations.reserve(buyer, draftEvent, draftType, 1, "c-${UUID.randomUUID()}") }.code)
    }

    @Test
    fun `only the organizer can add ticket types`() {
        val sale = eventOnSale(capacity = 1)
        val ex = assertFailsWith<DomainException> {
            ticketing.addTicketType(actorOf(newUser()), sale.eventId, NewTicketType("VIP", 1, CurrencyCode.of("ZMW"), 1, 1))
        }
        assertEquals(ErrorCode.FORBIDDEN, ex.code)
    }
}
