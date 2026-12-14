package com.lishadunka.ticketing.web

import com.lishadunka.identity.Actor
import com.lishadunka.shared.CurrencyCode
import com.lishadunka.shared.IDEMPOTENCY_KEY_HEADER
import com.lishadunka.shared.requireIdempotencyKey
import com.lishadunka.ticketing.NewTicketType
import com.lishadunka.ticketing.OrderService
import com.lishadunka.ticketing.TicketOrder
import com.lishadunka.ticketing.Reservation
import com.lishadunka.ticketing.ReservationService
import com.lishadunka.ticketing.TicketingService
import jakarta.validation.Valid
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.time.Instant
import java.util.UUID

data class IdResponse(val id: UUID)
data class CreateOrganizerRequest(@field:NotBlank @field:Size(max = 200) val name: String)
data class CreateEventRequest(
    val organizerId: UUID,
    @field:NotBlank @field:Size(max = 300) val title: String,
    @field:NotBlank @field:Size(max = 300) val venue: String,
    val startsAt: Instant,
)
data class CreateTicketTypeRequest(
    @field:NotBlank @field:Size(max = 100) val name: String,
    @field:Min(0) val priceMinor: Long,
    @field:Size(min = 3, max = 3) val currency: String,
    @field:Min(1) @field:Max(1_000_000) val capacity: Int,
    @field:Min(1) @field:Max(50) val maxPerOrder: Int,
)
data class ReserveRequest(val ticketTypeId: UUID, @field:Min(1) @field:Max(50) val quantity: Int)
data class CheckInRequest(@field:Size(min = 16, max = 64) val code: String)
/** [provider] and [payer] are required unless the reservation is free. */
data class PlaceOrderRequest(
    val reservationId: UUID,
    @field:Pattern(regexp = "^[a-z0-9_-]{2,40}$") val provider: String?,
    @field:Size(min = 1, max = 40) val payer: String?,
)

@RestController
@RequestMapping("/api/v1")
class TicketingController(
    private val ticketing: TicketingService,
    private val reservations: ReservationService,
    private val orders: OrderService,
) {

    @PostMapping("/organizers")
    @ResponseStatus(HttpStatus.CREATED)
    fun createOrganizer(actor: Actor, @Valid @RequestBody body: CreateOrganizerRequest) = IdResponse(ticketing.createOrganizer(actor, body.name))

    @PostMapping("/events")
    @ResponseStatus(HttpStatus.CREATED)
    fun createEvent(actor: Actor, @Valid @RequestBody body: CreateEventRequest) =
        IdResponse(ticketing.createEvent(actor, body.organizerId, body.title, body.venue, body.startsAt))

    @PostMapping("/events/{eventId}/ticket-types")
    @ResponseStatus(HttpStatus.CREATED)
    fun addTicketType(actor: Actor, @PathVariable eventId: UUID, @Valid @RequestBody body: CreateTicketTypeRequest) = IdResponse(
        ticketing.addTicketType(actor, eventId, NewTicketType(body.name, body.priceMinor, CurrencyCode.of(body.currency), body.capacity, body.maxPerOrder)),
    )

    @PostMapping("/events/{eventId}/open-sales")
    fun openSales(actor: Actor, @PathVariable eventId: UUID) = ticketing.openSales(actor, eventId)

    /** Server calculates the total; the client never supplies a trusted price (TDS §7.2). */
    @PostMapping("/events/{eventId}/reservations")
    @ResponseStatus(HttpStatus.CREATED)
    fun reserve(
        actor: Actor,
        @PathVariable eventId: UUID,
        @RequestHeader(IDEMPOTENCY_KEY_HEADER, required = false) idempotencyKey: String?,
        @Valid @RequestBody body: ReserveRequest,
    ): Reservation = reservations.reserve(actor, eventId, body.ticketTypeId, body.quantity, requireIdempotencyKey(idempotencyKey))

    /** Turns the caller's reservation into a payment; tickets are issued only once the provider confirms it (TDS §12.2). */
    @PostMapping("/orders")
    @ResponseStatus(HttpStatus.CREATED) // documents the 201 that noStore() sets
    fun placeOrder(
        actor: Actor,
        @RequestHeader(IDEMPOTENCY_KEY_HEADER, required = false) idempotencyKey: String?,
        @Valid @RequestBody body: PlaceOrderRequest,
    ): ResponseEntity<TicketOrder> = noStore(HttpStatus.CREATED, orders.place(actor, body.reservationId, body.provider, body.payer, requireIdempotencyKey(idempotencyKey)))

    @GetMapping("/orders/{orderId}")
    fun order(actor: Actor, @PathVariable orderId: UUID): ResponseEntity<TicketOrder> = noStore(HttpStatus.OK, orders.viewFor(actor, orderId))

    /** Orders can carry ticket codes, which are bearer credentials: never cached by browsers or proxies. */
    private fun noStore(status: HttpStatus, order: TicketOrder) = ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(order)

    @PostMapping("/check-ins")
    fun checkIn(actor: Actor, @Valid @RequestBody body: CheckInRequest) = IdResponse(ticketing.checkIn(actor, body.code))
}
