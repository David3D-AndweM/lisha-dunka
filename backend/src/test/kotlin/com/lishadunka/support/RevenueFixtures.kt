package com.lishadunka.support

import com.lishadunka.identity.AccountService
import com.lishadunka.identity.Actor
import com.lishadunka.identity.GrantService
import com.lishadunka.identity.Role
import com.lishadunka.monetization.CaptureCommand
import com.lishadunka.monetization.RevenueClose
import com.lishadunka.monetization.RevenueCloseService
import com.lishadunka.monetization.RevenueKind
import com.lishadunka.monetization.RevenueService
import com.lishadunka.monetization.RevenueSource
import com.lishadunka.monetization.SettlementLine
import com.lishadunka.monetization.SettlementReport
import com.lishadunka.monetization.SettlementService
import com.lishadunka.shared.CurrencyCode
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.stereotype.Component
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/** Produces reconciled revenue closes through the real capture -> settlement -> close chain. */
@Component
class RevenueFixtures(
    private val revenue: RevenueService,
    private val settlements: SettlementService,
    private val closes: RevenueCloseService,
    private val grants: GrantService,
    private val accounts: AccountService,
) {
    fun platformActor(vararg roles: Role): Actor {
        val token = Jwt.withTokenValue("t").header("alg", "none").issuer(IntegrationTest.TEST_ISSUER)
            .subject("fin-${UUID.randomUUID()}").claim("amr", listOf("mfa"))
            .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(300)).build()
        val actor = accounts.resolve(token)
        roles.forEach { grants.grantPlatformRoleBySystem(actor.accountId, it, "test fixture") }
        return actor
    }

    /** Records [netMinor] of settled advertising revenue on [day] and closes the day (a new version if already closed). */
    fun closedRevenue(day: LocalDate, netMinor: Long, territory: String = "ZM", currency: String = "ZMW"): RevenueClose {
        val operator = platformActor(Role.FINANCE_OPERATOR)
        val reference = "ad-${UUID.randomUUID()}"
        revenue.recordManualCapture(
            operator,
            CaptureCommand("adnet", reference, RevenueSource.ADVERTISING, null, null, territory, CurrencyCode.of(currency), netMinor, 0,
                day.atTime(12, 0).toInstant(ZoneOffset.UTC)),
        )
        settlements.import(
            operator,
            SettlementReport("adnet", "report-$reference", CurrencyCode.of(currency), day.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC),
                listOf(SettlementLine(reference, RevenueKind.CAPTURE, netMinor, 0))),
        )
        return closes.close(platformActor(Role.FINANCE_CONTROLLER), territory, CurrencyCode.of(currency), day, day)
    }
}
