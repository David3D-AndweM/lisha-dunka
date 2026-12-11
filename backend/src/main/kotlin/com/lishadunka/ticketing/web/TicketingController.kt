package com.lishadunka.ticketing.web

import com.lishadunka.identity.Actor
import com.lishadunka.shared.CurrencyCode
import com.lishadunka.shared.IDEMPOTENCY_KEY_HEADER
import com.lishadunka.shared.requireIdempotencyKey
import com.lishadunka.ticketing.NewTicketType
import com.lishadunka.ticketing.Reservation
import com.lishadunka.ticketing.ReservationService
import com.lishadunka.ticketing.TicketingService
import jakarta.validation.Valid
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import org.springframework.http.HttpStatus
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

@RestController
@RequestMapping("/api/v1")
class TicketingController(private val ticketing: TicketingService, private val reservations: ReservationService) {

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

    @PostMapping("/check-ins")
    fun checkIn(actor: Actor, @Valid @RequestBody body: CheckInRequest) = IdResponse(ticketing.checkIn(actor, body.code))
}
