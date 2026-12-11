package com.lishadunka.streamintegrity

import com.lishadunka.shared.DomainException
import com.lishadunka.shared.ErrorCode
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.sql.Timestamp
import java.time.Clock
import java.util.UUID

/**
 * Finalizes qualification for sessions whose evidence window has closed. Reads only this module's tables.
 * Sessions without any evidence never qualify and need no decision row.
 */
@Component
class QualificationSweeper(
    private val jdbc: JdbcClient,
    private val integrity: StreamIntegrityService,
    private val properties: IntegrityProperties,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(
        fixedDelayString = "\${lisha.integrity.evaluation-sweep-interval-ms:60000}",
        initialDelayString = "\${lisha.integrity.evaluation-sweep-interval-ms:60000}",
    )
    fun sweep(): Int {
        val cutoff = clock.instant().minus(properties.evidenceWindow)
        val due = jdbc.sql(
            """
            select distinct e.session_id from stream_integrity.evidence e
             where e.received_at < :cutoff
               and not exists (select 1 from stream_integrity.qualification_decisions d where d.session_id = e.session_id)
             limit :batch
            """,
        )
            .param("cutoff", Timestamp.from(cutoff)).param("batch", BATCH_SIZE)
            .query(UUID::class.java)
            .list()
            .filterNotNull()

        var evaluated = 0
        for (sessionId in due) {
            try {
                integrity.evaluate(sessionId)
                evaluated++
            } catch (ex: DomainException) {
                if (ex.code == ErrorCode.POLICY_NOT_APPROVED) {
                    log.warn("Qualification paused: no approved policy in force ({} sessions waiting)", due.size)
                    break
                }
                log.error("Qualification failed for session {}", sessionId, ex)
            }
        }
        return evaluated
    }

    private companion object {
        const val BATCH_SIZE = 500
    }
}
