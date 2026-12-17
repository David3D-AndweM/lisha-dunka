package com.lishadunka.ticketing

import com.lishadunka.identity.Actor
import com.lishadunka.shared.DomainException
import com.lishadunka.shared.ErrorCode
import com.lishadunka.shared.Hashing
import com.lishadunka.shared.NotFoundException
import com.lishadunka.shared.idempotencyKeyReused
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.security.SecureRandom
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID

@ConfigurationProperties("lisha.ticketing")
data class TicketingProperties(
    val reservationTtl: Duration = Duration.ofMinutes(10),
    /** How long a hold is kept once the buyer has started paying (a slow mobile-money approval can take many minutes). */
    val paymentWindow: Duration = Duration.ofMinutes(30),
    val expirySweepIntervalMs: Long = 30_000,
)

enum class ReservationStatus { HELD, CONFIRMED, RELEASED }

data class Reservation(
    val id: UUID,
    val ticketTypeId: UUID,
    val quantity: Int,
    val totalMinor: Long,
    val currency: String,
    val status: ReservationStatus,
    val expiresAt: Instant,
)

/**
 * Inventory reservation (TDS §12.2, INV-10). The decrement is a single conditional UPDATE, so concurrent
 * buyers can never oversell; a CHECK constraint keeps inventory within [0, capacity] as a last line of defence.
 * A reservation is not a ticket: tickets are issued only after confirmed payment.
 */
@Service
class ReservationService(
    private val jdbc: JdbcClient,
    private val properties: TicketingProperties,
    private val clock: Clock,
) {
    private val random = SecureRandom()

    @Transactional
    fun reserve(actor: Actor, eventId: UUID, ticketTypeId: UUID, quantity: Int, idempotencyKey: String): Reservation {
        require(quantity in 1..50) { "quantity must be within 1..50" }
        val requestHash = Hashing.sha256Hex("$eventId|$ticketTypeId|$quantity")
        existing(actor.accountId, idempotencyKey)?.let { (reservation, hash) ->
            if (hash != requestHash) throw idempotencyKeyReused()
            return reservation
        }

        val now = clock.instant()
        val priced = jdbc.sql(
            """
            update ticketing.ticket_types tt set available = available - :q
             where tt.id = :id and tt.event_id = :event and tt.available >= :q and tt.max_per_order >= :q
               and exists (select 1 from ticketing.events e where e.id = tt.event_id and e.status = 'ON_SALE' and e.starts_at > :now)
            returning price_minor, currency
            """,
        )
            .param("q", quantity).param("id", ticketTypeId).param("event", eventId).param("now", Timestamp.from(now))
            .query { rs, _ -> rs.getLong("price_minor") to rs.getString("currency").trim() }
            .optional()
            .orElseThrow { explainRejection(eventId, ticketTypeId, quantity, now) }

        val reservation = Reservation(
            UUID.randomUUID(), ticketTypeId, quantity, Math.multiplyExact(priced.first, quantity.toLong()), priced.second,
            ReservationStatus.HELD, now.plus(properties.reservationTtl),
        )
        jdbc.sql(
            """
            insert into ticketing.reservations (id, ticket_type_id, account_id, quantity, total_minor, currency, status, expires_at, idempotency_key, request_hash, created_at)
            values (:id, :type, :account, :q, :total, :currency, 'HELD', :expires, :key, :hash, :now)
            """,
        )
            .param("id", reservation.id).param("type", ticketTypeId).param("account", actor.accountId).param("q", quantity)
            .param("total", reservation.totalMinor).param("currency", reservation.currency).param("expires", Timestamp.from(reservation.expiresAt))
            .param("key", idempotencyKey).param("hash", requestHash).param("now", Timestamp.from(now))
            .update()
        return reservation
    }

    /**
     * Releases expired holds exactly once: the status guard and SKIP LOCKED make concurrent sweepers safe, and
     * inventory is returned in the same statement that closes the reservation.
     */
    @Scheduled(fixedDelayString = "\${lisha.ticketing.expiry-sweep-interval-ms:30000}", initialDelayString = "\${lisha.ticketing.expiry-sweep-interval-ms:30000}")
    @Transactional
    fun releaseExpired(): Int {
        // One sweeper at a time across instances: two sweeps restoring stock to the same ticket types in different
        // orders could deadlock. A busy lock means another instance is sweeping; this round is skipped.
        val acquired = jdbc.sql("select pg_try_advisory_xact_lock(:key)").param("key", EXPIRY_SWEEP_LOCK).query(Boolean::class.java).single()
        if (!acquired) return 0
        return jdbc.sql(
            """
            with expired as (
                update ticketing.reservations r set status = 'RELEASED', closed_at = now()
                 where r.id in (select id from ticketing.reservations where status = 'HELD' and expires_at <= :now
                                 order by expires_at limit 1000 for update skip locked)
                returning r.ticket_type_id, r.quantity
            ), totals as (
                select ticket_type_id, sum(quantity) as quantity from expired group by ticket_type_id
            ), restored as (
                update ticketing.ticket_types t set available = t.available + totals.quantity
                  from totals where t.id = totals.ticket_type_id
                returning t.id
            )
            select count(*) from expired
            """,
        )
            .param("now", Timestamp.from(clock.instant()))
            .query(Int::class.java)
            .single()
    }

    /**
     * Issues the tickets for a held reservation. Idempotent; a payment that arrives after the hold expired is
     * rejected so the late-payment refund/review policy can apply (BP-10). Order payments use [confirmIfHeld].
     */
    @Transactional
    fun confirm(reservationId: UUID): List<String> =
        confirmIfHeld(reservationId) ?: throw DomainException(ErrorCode.RESERVATION_EXPIRED, "Reservation expired before payment was confirmed")

    /**
     * Issues the tickets if the hold is still valid and returns their codes (the same codes on every call); null if
     * the hold expired or was released. Returning rather than throwing keeps the caller's transaction usable, so a
     * late payment can be recorded for review in the same transaction.
     */
    @Transactional
    fun confirmIfHeld(reservationId: UUID): List<String>? {
        val (status, expiresAt, quantity) = jdbc.sql("select status, expires_at, quantity from ticketing.reservations where id = :id for update")
            .param("id", reservationId)
            .query { rs, _ -> Triple(ReservationStatus.valueOf(rs.getString("status")), rs.getTimestamp("expires_at").toInstant(), rs.getInt("quantity")) }
            .optional()
            .orElseThrow { NotFoundException("Reservation") }

        when {
            status == ReservationStatus.CONFIRMED -> return ticketCodes(reservationId)
            status == ReservationStatus.RELEASED || !clock.instant().isBefore(expiresAt) -> return null
        }

        return issue(reservationId, quantity)
    }

    /**
     * For a payment that is valid but late (ADR 0003): issue the tickets if the seats can still be had. A hold that
     * expired but was not yet swept still owns its seats; a released one takes them again only if enough remain,
     * in one guarded update, so nothing is oversold. Returns the codes, or null if the seats are gone.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun confirmLate(reservationId: UUID): List<String>? {
        val (status, quantity, typeId) = jdbc.sql("select status, quantity, ticket_type_id from ticketing.reservations where id = :id for update")
            .param("id", reservationId)
            .query { rs, _ -> Triple(ReservationStatus.valueOf(rs.getString(1)), rs.getInt(2), rs.getObject(3, UUID::class.java)) }
            .optional().orElseThrow { NotFoundException("Reservation") }
        return when (status) {
            ReservationStatus.CONFIRMED -> ticketCodes(reservationId)
            ReservationStatus.HELD -> issue(reservationId, quantity) // its seats were never returned
            ReservationStatus.RELEASED -> {
                val taken = jdbc.sql("update ticketing.ticket_types set available = available - :q where id = :t and available >= :q")
                    .param("q", quantity).param("t", typeId).update()
                if (taken == 1) issue(reservationId, quantity) else null
            }
        }
    }

    private fun issue(reservationId: UUID, quantity: Int): List<String> {
        jdbc.sql("update ticketing.reservations set status = 'CONFIRMED', closed_at = now() where id = :id").param("id", reservationId).update()
        repeat(quantity) {
            jdbc.sql("insert into ticketing.tickets (id, reservation_id, ticket_type_id, code) select :id, r.id, r.ticket_type_id, :code from ticketing.reservations r where r.id = :r")
                .param("id", UUID.randomUUID()).param("code", newTicketCode()).param("r", reservationId).update()
        }
        return ticketCodes(reservationId)
    }

    /**
     * Locks the buyer's reservation for ordering. Someone else's reservation is reported as not found; a hold that
     * expired or was released cannot be ordered.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun holdFor(actor: Actor, reservationId: UUID): Reservation {
        val reservation = jdbc.sql(
            "select id, ticket_type_id, quantity, total_minor, currency, status, expires_at from ticketing.reservations where id = :id and account_id = :a for update",
        )
            .param("id", reservationId).param("a", actor.accountId)
            .query { rs, _ ->
                Reservation(
                    rs.getObject("id", UUID::class.java), rs.getObject("ticket_type_id", UUID::class.java), rs.getInt("quantity"),
                    rs.getLong("total_minor"), rs.getString("currency").trim(), ReservationStatus.valueOf(rs.getString("status")),
                    rs.getTimestamp("expires_at").toInstant(),
                )
            }
            .optional()
            .orElseThrow { NotFoundException("Reservation") }
        if (reservation.status == ReservationStatus.CONFIRMED) throw DomainException(ErrorCode.CONFLICT, "Reservation is already confirmed")
        if (reservation.status != ReservationStatus.HELD || !clock.instant().isBefore(reservation.expiresAt)) {
            throw DomainException(ErrorCode.RESERVATION_EXPIRED, "Reservation has expired")
        }
        return reservation
    }

    /** Keeps a held reservation for the payment window once payment has started; never shortens a hold. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun extendForPayment(reservationId: UUID) {
        jdbc.sql("update ticketing.reservations set expires_at = greatest(expires_at, :until) where id = :id and status = 'HELD'")
            .param("until", Timestamp.from(clock.instant().plus(properties.paymentWindow))).param("id", reservationId).update()
    }

    /** Returns a held reservation's stock now (terminal payment failure). Exactly once: later calls and the expiry sweep do nothing. */
    @Transactional
    fun release(reservationId: UUID): Boolean =
        jdbc.sql(
            """
            with released as (
                update ticketing.reservations set status = 'RELEASED', closed_at = now() where id = :id and status = 'HELD'
                returning ticket_type_id, quantity
            )
            update ticketing.ticket_types t set available = t.available + released.quantity from released where t.id = released.ticket_type_id
            """,
        )
            .param("id", reservationId)
            .update() > 0

    private companion object {
        /** Advisory lock key for the expiry sweep ("lisha.ticketing.expiry-sweep"). */
        const val EXPIRY_SWEEP_LOCK = 7_301_442_019L
    }

    private fun ticketCodes(reservationId: UUID): List<String> =
        jdbc.sql("select code from ticketing.tickets where reservation_id = :id order by issued_at, code")
            .param("id", reservationId).query(String::class.java).list().filterNotNull()

    /** 128 bits of randomness, URL-safe: opaque and non-sequential QR payload. */
    private fun newTicketCode(): String = ByteArray(16).also(random::nextBytes).let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }

    private fun existing(accountId: UUID, key: String): Pair<Reservation, String>? =
        jdbc.sql(
            "select id, ticket_type_id, quantity, total_minor, currency, status, expires_at, request_hash from ticketing.reservations where account_id = :a and idempotency_key = :k",
        )
            .param("a", accountId).param("k", key)
            .query { rs, _ ->
                Reservation(
                    rs.getObject("id", UUID::class.java), rs.getObject("ticket_type_id", UUID::class.java), rs.getInt("quantity"),
                    rs.getLong("total_minor"), rs.getString("currency").trim(), ReservationStatus.valueOf(rs.getString("status")),
                    rs.getTimestamp("expires_at").toInstant(),
                ) to rs.getString("request_hash")
            }
            .optional()
            .orElse(null)

    private fun explainRejection(eventId: UUID, ticketTypeId: UUID, quantity: Int, now: Instant): DomainException {
        data class State(val available: Int, val maxPerOrder: Int, val eventStatus: String, val startsAt: Instant)
        val state = jdbc.sql(
            "select tt.available, tt.max_per_order, e.status, e.starts_at from ticketing.ticket_types tt join ticketing.events e on e.id = tt.event_id where tt.id = :id and e.id = :event",
        )
            .param("id", ticketTypeId).param("event", eventId)
            .query { rs, _ -> State(rs.getInt(1), rs.getInt(2), rs.getString(3), rs.getTimestamp(4).toInstant()) }
            .optional()
            .orElse(null) ?: return NotFoundException("Ticket type")
        return when {
            state.eventStatus != "ON_SALE" || !state.startsAt.isAfter(now) -> DomainException(ErrorCode.CONFLICT, "Tickets are not on sale")
            quantity > state.maxPerOrder -> DomainException(ErrorCode.VALIDATION_FAILED, "At most ${state.maxPerOrder} tickets per order")
            else -> DomainException(ErrorCode.INSUFFICIENT_INVENTORY, "Not enough tickets available")
        }
    }
}
