package com.lishadunka.ticketing

import com.lishadunka.identity.Actor
import com.lishadunka.identity.AuditLog
import com.lishadunka.payments.CheckoutService
import com.lishadunka.payments.CollectionPurpose
import com.lishadunka.payments.CollectionSettled
import com.lishadunka.payments.CollectionStatus
import com.lishadunka.payments.PaymentFingerprints
import com.lishadunka.payments.RefundReason
import com.lishadunka.payments.RefundService
import com.lishadunka.payments.RefundSettled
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
import java.math.BigDecimal
import java.time.Clock
import java.util.Currency
import java.util.UUID

/**
 * - PAYMENT_PENDING: waiting for the provider.
 * - PAID: tickets issued (an overpayment's excess may be being refunded).
 * - PAYMENT_FAILED: no money moved; the stock was returned.
 * - REFUND_PENDING: money arrived but the order cannot be fulfilled (underpaid, or paid late with the seats gone);
 *   a full refund is proposed for finance to decide (ADR 0003).
 * - REFUNDED: that refund was paid back.
 * - LATE_PAYMENT_REVIEW, AMOUNT_REVIEW: earlier review states; no longer produced, kept for historical orders.
 */
enum class OrderStatus { PAYMENT_PENDING, PAID, PAYMENT_FAILED, REFUND_PENDING, REFUNDED, LATE_PAYMENT_REVIEW, AMOUNT_REVIEW }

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
    private val refunds: RefundService,
    private val clock: Clock,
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
        val order = locked(event.collectionId) ?: return log.error("Collection {} settled for a ticket order that does not exist", event.collectionId)
        if (order.status !in OPEN) return // already decided; a repeated or out-of-order event changes nothing

        when (event.status) {
            CollectionStatus.SUCCEEDED -> fulfil(order, collectedMinor = order.amountMinor)
            CollectionStatus.FAILED -> if (order.status == OrderStatus.PAYMENT_PENDING) {
                reservations.release(order.reservationId)
                setStatus(order.id, OrderStatus.PAYMENT_FAILED, event.reason)
            }
            CollectionStatus.AMOUNT_MISMATCH -> mismatch(order, requireNotNull(event.collectedMinor), requireNotNull(event.collectedCurrency))
            CollectionStatus.INITIATED, CollectionStatus.PENDING, CollectionStatus.UNKNOWN -> Unit // not final states; never published
        }
    }

    /** A full refund of an unfulfilled order was paid back (or failed, in which case finance proposes it again). */
    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    fun onRefundSettled(event: RefundSettled) {
        if (event.purpose != CollectionPurpose.TICKET_ORDER || !event.succeeded) return
        if (event.reason == RefundReason.OVERPAYMENT_EXCESS) return // the order itself was fulfilled
        jdbc.sql("update ticketing.orders set status = 'REFUNDED', updated_at = now() where id = :id and status = 'REFUND_PENDING'")
            .param("id", event.collectionId).update()
    }

    private data class OpenOrder(val id: UUID, val reservationId: UUID, val amountMinor: Long, val currency: String, val status: OrderStatus)

    private fun locked(orderId: UUID): OpenOrder? =
        jdbc.sql("select id, reservation_id, amount_minor, currency, status from ticketing.orders where id = :id for update").param("id", orderId)
            .query { rs, _ ->
                OpenOrder(rs.getObject(1, UUID::class.java), rs.getObject(2, UUID::class.java), rs.getLong(3), rs.getString(4).trim(), OrderStatus.valueOf(rs.getString(5)))
            }
            .optional().orElse(null)

    /**
     * Money for at least the order total arrived. A late payment is valid (ADR 0003): issue the tickets if the seats
     * can still be had, otherwise propose a full refund. Returns true if tickets were issued.
     */
    private fun fulfil(order: OpenOrder, collectedMinor: Long): Boolean {
        val codes = reservations.confirmIfHeld(order.reservationId) ?: reservations.confirmLate(order.reservationId)
        if (codes == null) {
            setStatus(order.id, OrderStatus.REFUND_PENDING, "The tickets sold out before your payment arrived; it will be refunded")
            refunds.propose(order.id, RefundReason.LATE_NO_STOCK, collectedMinor,
                "Refund for order ${short(order.id)}: sold out before your payment of ${money(collectedMinor, order.currency)} arrived")
            audit.succeeded(null, "TICKET_ORDER_LATE_NO_STOCK", "TICKET_ORDER", order.id.toString(), "full refund proposed")
            return false
        }
        setStatus(order.id, OrderStatus.PAID, null)
        checkout.recognizeTicketSale(order.id, CurrencyCode.of(order.currency), order.amountMinor, clock.instant())
        return true
    }

    /** ADR 0003: less than due → nothing issued, everything refunded; more than due → tickets issued, the excess refunded. */
    private fun mismatch(order: OpenOrder, collectedMinor: Long, collectedCurrency: String) {
        val comparable = collectedCurrency == order.currency
        if (comparable && collectedMinor > order.amountMinor) {
            val issued = fulfil(order, collectedMinor)
            if (issued) {
                refunds.propose(order.id, RefundReason.OVERPAYMENT_EXCESS, collectedMinor - order.amountMinor,
                    "Overpayment refund for order ${short(order.id)}: paid ${money(collectedMinor, order.currency)}, due ${money(order.amountMinor, order.currency)}")
            }
            return
        }
        if (order.status == OrderStatus.PAYMENT_PENDING) reservations.release(order.reservationId)
        setStatus(order.id, OrderStatus.REFUND_PENDING, "Your payment did not match the amount due and will be refunded")
        refunds.propose(order.id, RefundReason.UNDERPAYMENT, collectedMinor,
            "Refund for order ${short(order.id)}: paid ${money(collectedMinor, collectedCurrency)}, due ${money(order.amountMinor, order.currency)}")
        audit.succeeded(null, "TICKET_ORDER_UNDERPAID", "TICKET_ORDER", order.id.toString(), "full refund proposed")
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
            requireNotNull(reservations.confirmIfHeld(reservationId)) { "a hold locked as valid must confirm" } // free: no VAT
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

    private companion object {
        val OPEN = setOf(OrderStatus.PAYMENT_PENDING, OrderStatus.PAYMENT_FAILED)

        fun short(id: UUID) = id.toString().take(8)

        /** "K500.00" for kwacha, "USD 5.00" otherwise; minor units of the currency. */
        fun money(minor: Long, currency: String): String {
            val amount = BigDecimal.valueOf(minor, Currency.getInstance(currency).defaultFractionDigits).toPlainString()
            return if (currency == "ZMW") "K$amount" else "$currency $amount"
        }
    }

}
