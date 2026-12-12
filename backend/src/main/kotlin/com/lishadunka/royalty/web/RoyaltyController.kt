package com.lishadunka.royalty.web

import com.lishadunka.identity.Actor
import com.lishadunka.royalty.RoyaltyRun
import com.lishadunka.royalty.RoyaltyRunRepository
import com.lishadunka.royalty.RoyaltyRunService
import com.lishadunka.royalty.RunRequest
import com.lishadunka.shared.CurrencyCode
import jakarta.validation.Valid
import jakarta.validation.constraints.DecimalMax
import jakarta.validation.constraints.DecimalMin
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
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

data class ApprovePolicyRequest(
    @field:Pattern(regexp = "^[A-Za-z0-9._-]{1,64}$") val version: String,
    @field:DecimalMin("0") @field:DecimalMax("1") val allocationRate: BigDecimal,
)

data class CalculateRunRequest(
    @field:Pattern(regexp = "^[A-Z]{2}$") val territory: String,
    @field:Pattern(regexp = "^[A-Z]{3}$") val currency: String,
    val periodStart: LocalDate,
    val periodEnd: LocalDate,
    @field:NotBlank val policyVersion: String,
    @field:Min(0) val netRevenueMinor: Long,
    @field:NotBlank @field:Size(max = 200) val revenueReference: String,
)

data class DecisionRequest(@field:NotBlank @field:Size(max = 1000) val reason: String)

data class RunResponse(val run: RoyaltyRun, val reproducible: Boolean)

data class StatementResponse(val lines: List<RoyaltyRunRepository.StatementLine>)

@RestController
@RequestMapping("/api/v1")
class RoyaltyController(private val royalty: RoyaltyRunService) {

    @PostMapping("/royalty-policies")
    @ResponseStatus(HttpStatus.CREATED)
    fun approvePolicy(actor: Actor, @Valid @RequestBody body: ApprovePolicyRequest) = royalty.approvePolicy(actor, body.version, body.allocationRate)

    @PostMapping("/royalty-runs")
    @ResponseStatus(HttpStatus.CREATED)
    fun calculate(actor: Actor, @Valid @RequestBody body: CalculateRunRequest): RoyaltyRun = royalty.calculate(
        actor,
        RunRequest(body.territory, CurrencyCode.of(body.currency), body.periodStart, body.periodEnd, body.policyVersion, body.netRevenueMinor, body.revenueReference),
    )

    @GetMapping("/royalty-runs/{runId}")
    fun view(actor: Actor, @PathVariable runId: UUID): RunResponse = royalty.view(actor, runId).let { (run, ok) -> RunResponse(run, ok) }

    @PostMapping("/royalty-runs/{runId}/approve")
    fun approve(actor: Actor, @PathVariable runId: UUID, @Valid @RequestBody body: DecisionRequest): RoyaltyRun = royalty.approve(actor, runId, body.reason)

    @PostMapping("/royalty-runs/{runId}/reject")
    fun reject(actor: Actor, @PathVariable runId: UUID, @Valid @RequestBody body: DecisionRequest): RoyaltyRun = royalty.reject(actor, runId, body.reason)

    /** Payee view: finalized lines only, scoped to parties linked to the caller (TDS §7.2). */
    @GetMapping("/me/royalty-statements")
    fun statements(actor: Actor) = StatementResponse(royalty.statements(actor))
}
