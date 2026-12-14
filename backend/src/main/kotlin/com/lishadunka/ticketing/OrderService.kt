package com.lishadunka.ticketing

import com.lishadunka.identity.Actor
import com.lishadunka.identity.AuditLog
import com.lishadunka.payments.CheckoutService
import com.lishadunka.payments.CollectionPurpose
import com.lishadunka.payments.CollectionSettled
import com.lishadunka.payments.CollectionStatus
import com.lishadunka.payments.PaymentFingerprints
import com.lishadunka.shared.CurrencyCode
import com.lishadunka.shared.DomainException
import com.lishadunka.shared.ErrorCode
import com.lishadunka.shared.Hashing
import com.lishadunka.shared.NotFoundException
import com.lishadunka.shared.idempotencyKeyReused
import org.slf4j.LoggerFactory
import org.springframework.context.event.EventListener
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

/**
 * - PAYMENT_PENDING: waiting for the provider.
 * - PAID: tickets issued.
 * - PAYMENT_FAILED: no money moved; the stock was returned.
 * - LATE_PAYMENT_REVIEW: money moved but the hold had already lapsed, so no tickets (BP-10: refund or manual review).
 * - AMOUNT_REVIEW: the provider reported a different amount; no tickets until finance resolves it.
 */
enum class OrderStatus { PAYMENT_PENDING, PAID, PAYMENT_FAILED, LATE_PAYMENT_REVIEW, AMOUNT_REVIEW }

data class TicketOrder(
    val id: UUID,
    val reservationId: UUID,
    val amountMinor: Long,
    val currency: String,
    val status: OrderStatus,
    val failureReason: String?,
    /** Present once PAID; each code is the ticket's opaque QR payload. */
    val ticketCodes: List<String>,
)

/**
 * Ticket purchase saga (TDS §12.2, BP-10): reservation → order + payment collection (one transaction) → provider call
 * (no transaction) → the collection's final state drives the order, through [onCollectionSettled] in the same
 * transaction as the payment state. Tickets exist only after a confirmed payment.
 */
@Service
class OrderService(
    private val jdbc: JdbcClient,
    private val reservations: ReservationService,
    private val checkout: CheckoutService,
    private val fingerprints: PaymentFingerprints,
    private val audit: AuditLog,
    private val tx: TransactionTemplate,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** [providerId] and [payer] are required when payment is due; a free reservation is confirmed at once. */
    fun place(actor: Actor, reservationId: UUID, providerId: String?, payer: String?, idempotencyKey: String): TicketOrder {
        val payerHash = payer?.let { fingerprints.payer(CheckoutService.normalizePayer(it)) }
        val requestHash = Hashing.sha256Hex("$reservationId|${providerId.orEmpty()}|${payerHash.orEmpty()}")
        val placed = try {
            requireNotNull(tx.execute { start(actor, reservationId, providerId, payer, idempotencyKey, requestHash) })
        } catch (ex: DuplicateKeyException) {
            // The same key raced in for another reservation and committed first.
            val (orderId, hash) = existing(actor.accountId, idempotencyKey) ?: throw ex
            if (hash != requestHash) throw idempotencyKeyReused()
            Placed.Settled(orderId)
        }
        if (placed is Placed.AwaitingPayment) checkout.submit(placed.orderId, placed.payer)
        return view(placed.orderId)
    }

    fun viewFor(actor: Actor, orderId: UUID): TicketOrder {
        val owner = jdbc.sql("select account_id from ticketing.orders where id = :id").param("id", orderId).query(UUID::class.java).optional().orElse(null)
        if (owner != actor.accountId) throw NotFoundException("Order") // never confirm that someone else's order exists
        return view(orderId)
    }

    /** Runs inside the transaction that settled the payment, so its effects commit or roll back with it. Idempotent. */
    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    fun onCollectionSettled(event: CollectionSettled) {
        if (event.purpose != CollectionPurpose.TICKET_ORDER) return
        val (status, reservationId) = jdbc.sql("select status, reservation_id from ticketing.orders where id = :id for update")
            .param("id", event.collectionId)
            .query { rs, _ -> OrderStatus.valueOf(rs.getString(1)) to rs.getObject(2, UUID::class.java) }
            .optional().orElse(null)
            ?: return log.error("Collection {} settled for a ticket order that does not exist", event.collectionId)

        when (event.status) {
            CollectionStatus.SUCCEEDED -> paid(event.collectionId, status, reservationId)
            CollectionStatus.FAILED -> if (status == OrderStatus.PAYMENT_PENDING) {
                reservations.release(reservationId)
                setStatus(event.collectionId, OrderStatus.PAYMENT_FAILED, event.reason)
            }
            CollectionStatus.AMOUNT_MISMATCH -> if (status == OrderStatus.PAYMENT_PENDING || status == OrderStatus.PAYMENT_FAILED) {
                // The provider's figures stay in the payment record and audit log; the buyer sees a plain status.
                setStatus(event.collectionId, OrderStatus.AMOUNT_REVIEW, "Your payment is being reviewed")
            }
            CollectionStatus.INITIATED, CollectionStatus.PENDING, CollectionStatus.UNKNOWN -> Unit // not final states; never published
        }
    }

    private fun paid(orderId: UUID, status: OrderStatus, reservationId: UUID) {
        val late = when (status) {
            OrderStatus.PAYMENT_PENDING -> reservations.confirmIfHeld(reservationId) == null
            // The provider is authoritative about money: a success after a failure means paid, but the stock is gone.
            OrderStatus.PAYMENT_FAILED -> true
            OrderStatus.PAID, OrderStatus.LATE_PAYMENT_REVIEW, OrderStatus.AMOUNT_REVIEW -> return
        }
        if (late) {
            setStatus(orderId, OrderStatus.LATE_PAYMENT_REVIEW, "payment confirmed after the reservation lapsed")
            audit.succeeded(null, "TICKET_ORDER_LATE_PAYMENT", "TICKET_ORDER", orderId.toString(), "needs refund or manual review")
        } else {
            setStatus(orderId, OrderStatus.PAID, null)
        }
    }

    private sealed interface Placed {
        val orderId: UUID
        data class AwaitingPayment(override val orderId: UUID, val payer: String) : Placed
        data class Settled(override val orderId: UUID) : Placed
    }

    private fun start(actor: Actor, reservationId: UUID, providerId: String?, payer: String?, key: String, requestHash: String): Placed {
        existing(actor.accountId, key)?.let { (orderId, hash) ->
            if (hash != requestHash) throw idempotencyKeyReused()
            return Placed.Settled(orderId) // a retry never resubmits; the reconciler resolves an unsent collection
        }
        val reservation = reservations.holdFor(actor, reservationId)
        // A concurrent retry with this key may have committed while we waited for the reservation lock.
        existing(actor.accountId, key)?.let { (orderId, hash) ->
            if (hash != requestHash) throw idempotencyKeyReused()
            return Placed.Settled(orderId)
        }
        val alreadyOrdered = jdbc.sql("select count(*) from ticketing.orders where reservation_id = :r").param("r", reservationId).query(Int::class.java).single() > 0
        if (alreadyOrdered) throw DomainException(ErrorCode.CONFLICT, "This reservation already has an order")
        val free = reservation.totalMinor == 0L
        if (!free && (providerId == null || payer == null)) throw DomainException(ErrorCode.VALIDATION_FAILED, "provider and payer are required when payment is due")

        val orderId = UUID.randomUUID()
        jdbc.sql(
            """
            insert into ticketing.orders (id, reservation_id, account_id, amount_minor, currency, status, idempotency_key, request_hash)
            values (:id, :r, :a, :amount, :currency, 'PAYMENT_PENDING', :key, :hash)
            """,
        )
            .param("id", orderId).param("r", reservationId).param("a", actor.accountId).param("amount", reservation.totalMinor)
            .param("currency", reservation.currency).param("key", key).param("hash", requestHash)
            .update()
        audit.succeeded(actor.accountId, "PLACE_TICKET_ORDER", "TICKET_ORDER", orderId.toString())
        if (free) {
            requireNotNull(reservations.confirmIfHeld(reservationId)) { "a hold locked as valid must confirm" }
            setStatus(orderId, OrderStatus.PAID, null)
            return Placed.Settled(orderId)
        }
        reservations.extendForPayment(reservationId)
        checkout.prepareTicketCollection(actor, orderId, reservation.totalMinor, CurrencyCode.of(reservation.currency), requireNotNull(providerId), requireNotNull(payer))
        return Placed.AwaitingPayment(orderId, payer)
    }

    private fun setStatus(orderId: UUID, status: OrderStatus, reason: String?) {
        jdbc.sql("update ticketing.orders set status = :s, failure_reason = coalesce(:r, failure_reason), updated_at = now() where id = :id")
            .param("s", status.name).param("r", reason).param("id", orderId).update()
    }

    private fun existing(accountId: UUID, key: String): Pair<UUID, String>? =
        jdbc.sql("select id, request_hash from ticketing.orders where account_id = :a and idempotency_key = :k")
            .param("a", accountId).param("k", key)
            .query { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getString(2) }
            .optional().orElse(null)

    private fun view(orderId: UUID): TicketOrder {
        val order = jdbc.sql("select id, reservation_id, amount_minor, currency, status, failure_reason from ticketing.orders where id = :id")
            .param("id", orderId)
            .query { rs, _ ->
                TicketOrder(rs.getObject(1, UUID::class.java), rs.getObject(2, UUID::class.java), rs.getLong(3), rs.getString(4).trim(),
                    OrderStatus.valueOf(rs.getString(5)), rs.getString(6), emptyList())
            }
            .single()
        if (order.status != OrderStatus.PAID) return order
        val codes = jdbc.sql("select code from ticketing.tickets where reservation_id = :r order by issued_at, code")
            .param("r", order.reservationId).query(String::class.java).list().filterNotNull()
        return order.copy(ticketCodes = codes)
    }
}
