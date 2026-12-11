package com.lishadunka.monetization

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

enum class StreamQuality(val rank: Int) {
    LOW(0), STANDARD(1), HIGH(2);

    fun atMost(cap: StreamQuality): StreamQuality = if (rank <= cap.rank) this else cap
}

@ConfigurationProperties("lisha.monetization")
data class MonetizationProperties(
    /** Product decision (BP-03): null means there is no free tier and an entitlement is required. */
    val freeTierMaxQuality: StreamQuality? = null,
)

/**
 * Entitlements are derived from reconciled subscription records, never from client claims (TDS §12.1).
 * Returns the highest quality the account may stream right now, or null if it may not stream.
 */
@Service
class EntitlementService(private val jdbc: JdbcClient, private val properties: MonetizationProperties) {

    fun maxQuality(accountId: UUID, at: Instant): StreamQuality? {
        val paid = jdbc.sql(
            "select max_quality from monetization.entitlements where account_id = :id and valid_from <= :at and valid_to > :at",
        )
            .param("id", accountId).param("at", Timestamp.from(at))
            .query(String::class.java)
            .list()
            .mapNotNull { it?.let(StreamQuality::valueOf) }
            .maxByOrNull { it.rank }
        return listOfNotNull(paid, properties.freeTierMaxQuality).maxByOrNull { it.rank }
    }
}
