package com.lishadunka.identity

import java.util.UUID

/** The authenticated caller, resolved server-side from a verified token. Never built from client input. */
data class Actor(val accountId: UUID, val strongAuthentication: Boolean)

enum class ResourceType { PLATFORM, ARTIST, ORGANIZER }

data class ResourceRef(val type: ResourceType, val id: UUID) {
    companion object {
        /** Platform-wide grants are scoped to a single well-known resource id. */
        val PLATFORM = ResourceRef(ResourceType.PLATFORM, UUID(0, 0))

        fun artist(id: UUID) = ResourceRef(ResourceType.ARTIST, id)
        fun organizer(id: UUID) = ResourceRef(ResourceType.ORGANIZER, id)
    }
}

enum class Permission {
    EDIT_CATALOGUE,
    MANAGE_MEMBERS,
    VIEW_EARNINGS,
    MANAGE_EVENTS,
    CHECK_IN_TICKETS,
    REVIEW_CATALOGUE,
    APPROVE_RIGHTS,
    POST_JOURNAL,
    MANAGE_STREAM_POLICY,
    CALCULATE_ROYALTIES,
    APPROVE_ROYALTIES,
    MANAGE_PRICING,
    CLOSE_REVENUE,
    MANAGE_PAYOUTS,
    APPROVE_PAYOUTS,
    MANAGE_CHARTS,
    /** Schedules tax rates (ADR 0003). */
    MANAGE_TAX,
    /** Reviews proposed refunds and approves or rejects them (ADR 0003, BP-10). */
    MANAGE_REFUNDS,
}

/**
 * Role catalogue (TDS §8, BP-09). Roles are grants on a resource, not account types.
 * Duties are deliberately separated: platform admins cannot post journals or approve rights.
 */
enum class Role(val resourceType: ResourceType, val permissions: Set<Permission>) {
    ARTIST_OWNER(ResourceType.ARTIST, setOf(Permission.EDIT_CATALOGUE, Permission.MANAGE_MEMBERS, Permission.VIEW_EARNINGS)),
    ARTIST_MANAGER(ResourceType.ARTIST, setOf(Permission.EDIT_CATALOGUE, Permission.VIEW_EARNINGS)),
    ARTIST_EDITOR(ResourceType.ARTIST, setOf(Permission.EDIT_CATALOGUE)),
    ORGANIZER_OWNER(ResourceType.ORGANIZER, setOf(Permission.MANAGE_EVENTS, Permission.MANAGE_MEMBERS, Permission.CHECK_IN_TICKETS)),
    ORGANIZER_STAFF(ResourceType.ORGANIZER, setOf(Permission.CHECK_IN_TICKETS)),
    CONTENT_REVIEWER(ResourceType.PLATFORM, setOf(Permission.REVIEW_CATALOGUE)),
    RIGHTS_REVIEWER(ResourceType.PLATFORM, setOf(Permission.APPROVE_RIGHTS)),
    FINANCE_OPERATOR(ResourceType.PLATFORM, setOf(Permission.POST_JOURNAL, Permission.CALCULATE_ROYALTIES, Permission.MANAGE_PAYOUTS, Permission.MANAGE_REFUNDS)),
    /** Approves royalty policies and finalizes runs; the database also forbids approving one's own run. */
    FINANCE_CONTROLLER(ResourceType.PLATFORM, setOf(Permission.APPROVE_ROYALTIES, Permission.MANAGE_PRICING, Permission.CLOSE_REVENUE, Permission.APPROVE_PAYOUTS, Permission.MANAGE_TAX)),
    INTEGRITY_OWNER(ResourceType.PLATFORM, setOf(Permission.MANAGE_STREAM_POLICY)),
    /** Owns published chart methodology (BP-11). */
    PRODUCT_OWNER(ResourceType.PLATFORM, setOf(Permission.MANAGE_CHARTS)),
    PLATFORM_ADMIN(ResourceType.PLATFORM, setOf(Permission.MANAGE_MEMBERS)),
}
