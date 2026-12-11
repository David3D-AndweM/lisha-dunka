package com.lishadunka.ticketing

import com.lishadunka.identity.Actor
import com.lishadunka.identity.AuditLog
import com.lishadunka.identity.AuthorizationService
import com.lishadunka.identity.GrantService
import com.lishadunka.identity.Permission
import com.lishadunka.identity.ResourceRef
import com.lishadunka.identity.Role
import com.lishadunka.shared.CurrencyCode
import com.lishadunka.shared.DomainException
import com.lishadunka.shared.ErrorCode
import com.lishadunka.shared.ForbiddenException
import com.lishadunka.shared.NotFoundException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant
import java.util.UUID

data class NewTicketType(val name: String, val priceMinor: Long, val currency: CurrencyCode, val capacity: Int, val maxPerOrder: Int) {
    init {
        require(name.isNotBlank() && name.length <= 100) { "ticket type name must be 1-100 characters" }
        require(priceMinor >= 0) { "price must be non-negative" }
        require(capacity in 1..1_000_000) { "capacity must be within 1..1,000,000" }
        require(maxPerOrder in 1..50) { "maxPerOrder must be within 1..50" }
    }
}

/** Organizer and event setup. Inventory-moving operations live in [ReservationService]. */
@Service
class TicketingService(
    private val jdbc: JdbcClient,
    private val authorization: AuthorizationService,
    private val grants: GrantService,
    private val audit: AuditLog,
    private val clock: Clock,
) {

    @Transactional
    fun createOrganizer(actor: Actor, name: String): UUID {
        val trimmed = name.trim()
        require(trimmed.length in 1..200) { "organizer name must be 1-200 characters" }
        val id = UUID.randomUUID()
        jdbc.sql("insert into ticketing.organizers (id, name, created_by) values (:id, :name, :by)")
            .param("id", id).param("name", trimmed).param("by", actor.accountId).update()
        grants.grantOwnershipOfNewResource(actor, ResourceRef.organizer(id), Role.ORGANIZER_OWNER)
        audit.succeeded(actor.accountId, "CREATE_ORGANIZER", "ORGANIZER", id.toString())
        return id
    }

    @Transactional
    fun createEvent(actor: Actor, organizerId: UUID, title: String, venue: String, startsAt: Instant): UUID {
        authorization.require(actor, Permission.MANAGE_EVENTS, ResourceRef.organizer(organizerId))
        require(title.isNotBlank() && title.length <= 300) { "title must be 1-300 characters" }
        require(venue.isNotBlank() && venue.length <= 300) { "venue must be 1-300 characters" }
        require(startsAt.isAfter(clock.instant())) { "event must start in the future" }
        val id = UUID.randomUUID()
        jdbc.sql("insert into ticketing.events (id, organizer_id, title, venue, starts_at, status) values (:id, :org, :title, :venue, :starts, 'DRAFT')")
            .param("id", id).param("org", organizerId).param("title", title.trim()).param("venue", venue.trim())
            .param("starts", Timestamp.from(startsAt)).update()
        audit.succeeded(actor.accountId, "CREATE_EVENT", "EVENT", id.toString())
        return id
    }

    @Transactional
    fun addTicketType(actor: Actor, eventId: UUID, ticketType: NewTicketType): UUID {
        val (organizerId, status) = eventForUpdate(eventId)
        authorization.require(actor, Permission.MANAGE_EVENTS, ResourceRef.organizer(organizerId))
        if (status != "DRAFT") throw DomainException(ErrorCode.CONFLICT, "Ticket types can only be added while the event is a draft")
        val id = UUID.randomUUID()
        jdbc.sql(
            """
            insert into ticketing.ticket_types (id, event_id, name, price_minor, currency, capacity, available, max_per_order)
            values (:id, :event, :name, :price, :currency, :capacity, :capacity, :max)
            """,
        )
            .param("id", id).param("event", eventId).param("name", ticketType.name.trim()).param("price", ticketType.priceMinor)
            .param("currency", ticketType.currency.code).param("capacity", ticketType.capacity).param("max", ticketType.maxPerOrder)
            .update()
        return id
    }

    @Transactional
    fun openSales(actor: Actor, eventId: UUID) {
        val (organizerId, status) = eventForUpdate(eventId)
        authorization.require(actor, Permission.MANAGE_EVENTS, ResourceRef.organizer(organizerId))
        if (status != "DRAFT") throw DomainException(ErrorCode.CONFLICT, "Only a draft event can be opened for sale")
        val typeCount = jdbc.sql("select count(*) from ticketing.ticket_types where event_id = :id").param("id", eventId).query(Int::class.java).single()
        if (typeCount == 0) throw DomainException(ErrorCode.CONFLICT, "An event needs at least one ticket type before sales open")
        jdbc.sql("update ticketing.events set status = 'ON_SALE' where id = :id").param("id", eventId).update()
        audit.succeeded(actor.accountId, "OPEN_SALES", "EVENT", eventId.toString())
    }

    /** Single-use check-in (EV-10): a second scan of the same code is rejected and audited. */
    @Transactional
    fun checkIn(actor: Actor, code: String): UUID {
        require(code.length in 16..64) { "invalid ticket code" }
        val (ticketId, organizerId) = jdbc.sql(
            """
            select t.id, e.organizer_id from ticketing.tickets t
              join ticketing.ticket_types tt on tt.id = t.ticket_type_id
              join ticketing.events e on e.id = tt.event_id
             where t.code = :code
            """,
        )
            .param("code", code)
            .query { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getObject(2, UUID::class.java) }
            .optional()
            .orElseThrow { ForbiddenException() }
        authorization.require(actor, Permission.CHECK_IN_TICKETS, ResourceRef.organizer(organizerId))

        val updated = jdbc.sql("update ticketing.tickets set checked_in_at = now(), checked_in_by = :by where id = :id and checked_in_at is null")
            .param("by", actor.accountId).param("id", ticketId).update()
        if (updated == 0) {
            audit.denied(actor.accountId, "CHECK_IN_REPLAY", "TICKET", ticketId.toString())
            throw DomainException(ErrorCode.CONFLICT, "Ticket has already been checked in")
        }
        audit.succeeded(actor.accountId, "CHECK_IN", "TICKET", ticketId.toString())
        return ticketId
    }

    private fun eventForUpdate(eventId: UUID): Pair<UUID, String> =
        jdbc.sql("select organizer_id, status from ticketing.events where id = :id for update")
            .param("id", eventId)
            .query { rs, _ -> rs.getObject("organizer_id", UUID::class.java) to rs.getString("status") }
            .optional()
            .orElseThrow { NotFoundException("Event") }
}
