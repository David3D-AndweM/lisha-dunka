package com.lishadunka.monetization.web

import com.lishadunka.identity.Actor
import com.lishadunka.monetization.CaptureCommand
import com.lishadunka.monetization.RevenueClose
import com.lishadunka.monetization.RevenueCloseService
import com.lishadunka.monetization.RevenueEntry
import com.lishadunka.monetization.RevenueKind
import com.lishadunka.monetization.RevenueService
import com.lishadunka.monetization.RevenueSource
import com.lishadunka.monetization.SettlementLine
import com.lishadunka.monetization.SettlementReport
import com.lishadunka.monetization.SettlementResult
import com.lishadunka.monetization.SettlementService
import com.lishadunka.monetization.StreamQuality
import com.lishadunka.shared.CurrencyCode
import jakarta.validation.Valid
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

data class CreatePlanRequest(
    @field:Pattern(regexp = "^[A-Z0-9_]{2,40}$") val code: String,
    @field:NotBlank @field:Size(max = 100) val name: String,
    @field:Pattern(regexp = "^[A-Z]{2}$") val territory: String,
    @field:Pattern(regexp = "^[A-Z]{3}$") val currency: String,
    @field:Min(1) val priceMinor: Long,
    @field:Min(1) @field:Max(366) val periodDays: Int,
    val maxQuality: StreamQuality,
)

data class ManualRevenueRequest(
    @field:Pattern(regexp = "^[a-z0-9_-]{2,40}$") val provider: String,
    @field:NotBlank @field:Size(max = 200) val providerReference: String,
    val source: RevenueSource,
    @field:Pattern(regexp = "^[A-Z]{2}$") val territory: String,
    @field:Pattern(regexp = "^[A-Z]{3}$") val currency: String,
    @field:Min(1) val grossMinor: Long,
    @field:Min(0) val taxMinor: Long = 0,
    val occurredAt: Instant,
)

data class SettlementLineRequest(
    @field:NotBlank @field:Size(max = 200) val providerReference: String,
    val kind: RevenueKind,
    @field:Min(1) val amountMinor: Long,
    @field:Min(0) val feeMinor: Long = 0,
)

data class SettlementReportRequest(
    @field:Pattern(regexp = "^[a-z0-9_-]{2,40}$") val provider: String,
    @field:NotBlank @field:Size(max = 200) val reportReference: String,
    @field:Pattern(regexp = "^[A-Z]{3}$") val currency: String,
    val settledAt: Instant,
    @field:Size(min = 1, max = 50_000) @field:Valid val lines: List<SettlementLineRequest>,
)

data class CloseRequest(
    @field:Pattern(regexp = "^[A-Z]{2}$") val territory: String,
    @field:Pattern(regexp = "^[A-Z]{3}$") val currency: String,
    val periodStart: LocalDate,
    val periodEnd: LocalDate,
)

/** Finance operations: pricing, non-provider revenue, settlement reconciliation and period close. */
@RestController
@RequestMapping("/api/v1")
class RevenueController(
    private val revenue: RevenueService,
    private val settlements: SettlementService,
    private val closes: RevenueCloseService,
) {

    @PostMapping("/plans")
    @ResponseStatus(HttpStatus.CREATED)
    fun createPlan(actor: Actor, @Valid @RequestBody body: CreatePlanRequest) =
        revenue.createPlan(actor, body.code, body.name, body.territory, CurrencyCode.of(body.currency), body.priceMinor, body.periodDays, body.maxQuality)

    @PostMapping("/revenue-entries")
    @ResponseStatus(HttpStatus.CREATED)
    fun recordManual(actor: Actor, @Valid @RequestBody body: ManualRevenueRequest): RevenueEntry = revenue.recordManualCapture(
        actor,
        CaptureCommand(body.provider, body.providerReference, body.source, null, null, body.territory, CurrencyCode.of(body.currency), body.grossMinor, body.taxMinor, body.occurredAt),
    )

    @PostMapping("/settlement-reports")
    @ResponseStatus(HttpStatus.CREATED)
    fun importSettlement(actor: Actor, @Valid @RequestBody body: SettlementReportRequest): SettlementResult = settlements.import(
        actor,
        SettlementReport(body.provider, body.reportReference, CurrencyCode.of(body.currency), body.settledAt,
            body.lines.map { SettlementLine(it.providerReference, it.kind, it.amountMinor, it.feeMinor) }),
    )

    @PostMapping("/revenue-closes")
    @ResponseStatus(HttpStatus.CREATED)
    fun close(actor: Actor, @Valid @RequestBody body: CloseRequest): RevenueClose =
        closes.close(actor, body.territory, CurrencyCode.of(body.currency), body.periodStart, body.periodEnd)
}
