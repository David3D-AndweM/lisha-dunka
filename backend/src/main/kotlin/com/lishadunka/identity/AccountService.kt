package com.lishadunka.identity

import com.lishadunka.shared.ForbiddenException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

data class AccountSummary(val accountId: UUID, val displayName: String?, val status: String)

/** Maps verified OIDC identities to platform accounts. The identity provider owns credentials and MFA. */
@Service
class AccountService(private val jdbc: JdbcClient) {

    @Transactional
    fun resolve(jwt: Jwt): Actor {
        val issuer = requireNotNull(jwt.issuer?.toString() ?: jwt.getClaimAsString("iss")) { "token has no issuer" }
        val subject = requireNotNull(jwt.subject) { "token has no subject" }
        val displayName = jwt.getClaimAsString("name")?.take(200)

        val row = jdbc.sql(
            """
            insert into identity.accounts (id, oidc_issuer, oidc_subject, display_name)
            values (:id, :issuer, :subject, :displayName)
            on conflict (oidc_issuer, oidc_subject)
            do update set last_seen_at = now(), display_name = coalesce(excluded.display_name, identity.accounts.display_name)
            returning id, status
            """,
        )
            .param("id", UUID.randomUUID()).param("issuer", issuer).param("subject", subject).param("displayName", displayName)
            .query { rs, _ -> rs.getObject("id", UUID::class.java) to rs.getString("status") }
            .single()

        if (row.second != "ACTIVE") throw ForbiddenException()
        return Actor(row.first, hasStrongAuthentication(jwt))
    }

    fun summary(accountId: UUID): AccountSummary =
        jdbc.sql("select id, display_name, status from identity.accounts where id = :id")
            .param("id", accountId)
            .query { rs, _ -> AccountSummary(rs.getObject("id", UUID::class.java), rs.getString("display_name"), rs.getString("status")) }
            .single()

    /** RFC 8176 authentication method references that indicate multi-factor authentication. */
    private fun hasStrongAuthentication(jwt: Jwt): Boolean {
        val amr = jwt.getClaimAsStringList("amr").orEmpty()
        return amr.any { it in STRONG_AMR_VALUES }
    }

    private companion object {
        val STRONG_AMR_VALUES = setOf("mfa", "otp", "hwk", "swk", "sc")
    }
}
