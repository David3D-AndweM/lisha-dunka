package com.lishadunka.identity

import com.lishadunka.shared.DomainException
import com.lishadunka.shared.ErrorCode
import com.lishadunka.shared.ForbiddenException
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.OffsetDateTime
import java.util.UUID

@ConfigurationProperties("lisha.security")
data class SecurityPolicyProperties(
    /** Platform-scoped (operations/finance) permissions require MFA-backed authentication (TDS §8, EV-13). */
    val requireStrongAuthForPlatformRoles: Boolean = true,
)

/**
 * Deny-by-default, resource-scoped authorization evaluated in the use case on every call (INV-01).
 * Denials never reveal whether a private resource exists.
 */
@Service
class AuthorizationService(
    private val jdbc: JdbcClient,
    private val audit: AuditLog,
    private val clock: Clock,
    private val policy: SecurityPolicyProperties,
) {

    /**
     * Allowed with [permission] on [resource], or with [platformPermission] platform-wide (e.g. reviewers). A refusal
     * is audited against [resource], the thing actually targeted.
     */
    fun requireOnResourceOrPlatform(actor: Actor, permission: Permission, resource: ResourceRef, platformPermission: Permission) {
        if (isAllowed(actor, permission, resource) || isAllowed(actor, platformPermission, ResourceRef.PLATFORM)) return
        audit.denied(actor.accountId, permission.name, resource.type.name, resource.id.toString())
        throw ForbiddenException()
    }

    fun require(actor: Actor, permission: Permission, resource: ResourceRef) {
        if (!isAllowed(actor, permission, resource)) {
            audit.denied(actor.accountId, permission.name, resource.type.name, resource.id.toString())
            throw ForbiddenException()
        }
    }

    fun isAllowed(actor: Actor, permission: Permission, resource: ResourceRef): Boolean {
        if (resource.type == ResourceType.PLATFORM && policy.requireStrongAuthForPlatformRoles && !actor.strongAuthentication) {
            return false
        }
        return activeRoles(actor.accountId, resource).any { permission in it.permissions }
    }

    fun activeRoles(accountId: UUID, resource: ResourceRef): Set<Role> =
        jdbc.sql(
            """
            select role from identity.resource_grants
             where account_id = :accountId and resource_type = :type and resource_id = :resourceId
               and revoked_at is null and (expires_at is null or expires_at > :now)
            """,
        )
            .param("accountId", accountId)
            .param("type", resource.type.name)
            .param("resourceId", resource.id)
            .param("now", OffsetDateTime.now(clock))
            .query(String::class.java)
            .list()
            .mapNotNull { name -> Role.entries.firstOrNull { it.name == name } }
            .toSet()

    /** Every resource of [type] on which the account holds at least one active grant, with those roles. Bounded. */
    fun activeGrantsOn(accountId: UUID, type: ResourceType): Map<UUID, Set<Role>> {
        require(type != ResourceType.PLATFORM) { "platform grants are not resource memberships" }
        return jdbc.sql(
            """
            select resource_id, role from identity.resource_grants
             where account_id = :accountId and resource_type = :type
               and revoked_at is null and (expires_at is null or expires_at > :now)
             order by granted_at, resource_id
             limit :limit
            """,
        )
            .param("accountId", accountId)
            .param("type", type.name)
            .param("now", OffsetDateTime.now(clock))
            .param("limit", MAX_MEMBERSHIP_GRANTS)
            .query { rs, _ -> rs.getObject(1, UUID::class.java) to Role.entries.firstOrNull { it.name == rs.getString(2) } }
            .list()
            .filter { it.second != null }
            .groupBy({ it.first }, { requireNotNull(it.second) })
            .mapValues { it.value.toSet() }
    }

    private companion object {
        const val MAX_MEMBERSHIP_GRANTS = 500
    }
}

/** Creates and revokes grants. Every change is audited in the same transaction. */
@Service
class GrantService(
    private val jdbc: JdbcClient,
    private val authorization: AuthorizationService,
    private val audit: AuditLog,
) {

    /** Grants a role on behalf of an actor who holds MANAGE_MEMBERS on the same resource. */
    @Transactional
    fun grant(actor: Actor, targetAccountId: UUID, resource: ResourceRef, role: Role): UUID {
        authorization.require(actor, Permission.MANAGE_MEMBERS, resource)
        return insertGrant(actor.accountId, targetAccountId, resource, role)
    }

    /**
     * Bootstrap grant used when an actor creates a resource they will own (e.g. a new artist profile).
     * Not exposed over HTTP; callers must only use it for resources created in the same transaction.
     */
    @Transactional
    fun grantOwnershipOfNewResource(actor: Actor, resource: ResourceRef, role: Role): UUID {
        require(resource.type != ResourceType.PLATFORM) { "Platform roles cannot be self-granted" }
        return insertGrant(actor.accountId, actor.accountId, resource, role)
    }

    /** Operational bootstrap of platform roles (seed scripts / break-glass runbook), audited as SYSTEM. */
    @Transactional
    fun grantPlatformRoleBySystem(targetAccountId: UUID, role: Role, reason: String): UUID {
        require(role.resourceType == ResourceType.PLATFORM) { "$role is not a platform role" }
        require(reason.isNotBlank()) { "A reason is required for system grants" }
        return insertGrant(null, targetAccountId, ResourceRef.PLATFORM, role, reason)
    }

    private fun insertGrant(grantedBy: UUID?, target: UUID, resource: ResourceRef, role: Role, reason: String? = null): UUID {
        if (role.resourceType != resource.type) {
            throw DomainException(ErrorCode.VALIDATION_FAILED, "Role $role cannot be granted on a ${resource.type} resource")
        }
        // Granting an already-active role is idempotent and returns the existing grant.
        val id = jdbc.sql(
            """
            insert into identity.resource_grants (id, account_id, resource_type, resource_id, role, granted_by)
            values (:id, :accountId, :type, :resourceId, :role, :grantedBy)
            on conflict (account_id, resource_type, resource_id, role) where revoked_at is null
            do update set role = excluded.role
            returning id
            """,
        )
            .param("id", UUID.randomUUID()).param("accountId", target).param("type", resource.type.name)
            .param("resourceId", resource.id).param("role", role.name).param("grantedBy", grantedBy)
            .query(UUID::class.java)
            .single()
        audit.succeeded(grantedBy, "GRANT_ROLE:$role", resource.type.name, resource.id.toString(), reason ?: "granted to $target")
        return id
    }
}
