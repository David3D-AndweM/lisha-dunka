package com.lishadunka.identity

import com.lishadunka.shared.REQUEST_ID_MDC_KEY
import org.slf4j.MDC
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

enum class AuditOutcome { SUCCEEDED, DENIED }

/**
 * Append-only audit trail (INV-11). Successful actions are recorded in the caller's transaction, so a
 * sensitive change cannot commit without its audit row (fail closed). Denials are recorded in an independent
 * transaction so they survive the rollback triggered by the denial itself.
 */
@Component
class AuditLog(private val jdbc: JdbcClient, transactionManager: PlatformTransactionManager) {

    private val independentTx = TransactionTemplate(transactionManager).apply {
        propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
    }

    fun succeeded(actorId: UUID?, action: String, resourceType: String, resourceId: String, reason: String? = null) =
        insert(actorId, action, resourceType, resourceId, AuditOutcome.SUCCEEDED, reason)

    fun denied(actorId: UUID?, action: String, resourceType: String, resourceId: String) {
        independentTx.executeWithoutResult { insert(actorId, action, resourceType, resourceId, AuditOutcome.DENIED, null) }
    }

    private fun insert(actorId: UUID?, action: String, resourceType: String, resourceId: String, outcome: AuditOutcome, reason: String?) {
        jdbc.sql(
            """
            insert into platform.audit_events (actor_id, actor_kind, action, resource_type, resource_id, outcome, reason, correlation_id)
            values (:actorId, :actorKind, :action, :resourceType, :resourceId, :outcome, :reason, :correlationId)
            """,
        )
            .param("actorId", actorId)
            .param("actorKind", if (actorId == null) "SYSTEM" else "ACCOUNT")
            .param("action", action)
            .param("resourceType", resourceType)
            .param("resourceId", resourceId)
            .param("outcome", outcome.name)
            .param("reason", reason)
            .param("correlationId", MDC.get(REQUEST_ID_MDC_KEY))
            .update()
    }
}
