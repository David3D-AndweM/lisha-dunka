package com.lishadunka.payments.web

import com.lishadunka.identity.Actor
import com.lishadunka.payments.BeneficiaryService
import com.lishadunka.payments.BeneficiaryView
import com.lishadunka.payments.CheckoutService
import com.lishadunka.payments.CollectionView
import com.lishadunka.payments.PaymentWebhookService
import com.lishadunka.payments.PayoutService
import com.lishadunka.payments.PayoutView
import com.lishadunka.payments.TaxResidency
import com.lishadunka.payments.WebhookOutcome
import com.lishadunka.shared.CurrencyCode
import com.lishadunka.shared.IDEMPOTENCY_KEY_HEADER
import com.lishadunka.shared.requireIdempotencyKey
import jakarta.validation.Valid
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestMethod
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

data class CheckoutRequest(
    @field:Pattern(regexp = "^[A-Z0-9_]{2,40}$") val planCode: String,
    @field:Pattern(regexp = "^[a-z0-9_-]{2,40}$") val provider: String,
    @field:NotBlank @field:Size(max = 40) val payer: String,
)

data class RegisterBeneficiaryRequest(
    val partyId: UUID,
    @field:Pattern(regexp = "^[a-z0-9_-]{2,40}$") val provider: String,
    @field:Pattern(regexp = "^[A-Z]{3}$") val currency: String,
    @field:NotBlank @field:Size(max = 40) val destination: String,
)

data class BeneficiaryDecisionRequest(
    val approve: Boolean,
    @field:NotBlank @field:Size(max = 200) val verificationRef: String,
    /** Required to approve (ADR 0003): it selects the withholding rate. */
    val taxResidency: TaxResidency? = null,
)
data class PayoutRequestBody(val partyId: UUID, @field:Pattern(regexp = "^[A-Z]{3}$") val currency: String, @field:Min(1) val amountMinor: Long)
data class PayoutReviewRequest(val approve: Boolean, @field:NotBlank @field:Size(max = 1000) val reason: String)
data class WebhookResponse(val outcome: WebhookOutcome)

@RestController
@RequestMapping("/api/v1")
class PaymentsController(
    private val checkout: CheckoutService,
    private val beneficiaries: BeneficiaryService,
    private val payouts: PayoutService,
    private val webhooks: PaymentWebhookService,
) {

    @PostMapping("/checkouts")
    @ResponseStatus(HttpStatus.CREATED)
    fun checkout(actor: Actor, @RequestHeader(IDEMPOTENCY_KEY_HEADER, required = false) key: String?, @Valid @RequestBody body: CheckoutRequest): CollectionView =
        checkout.checkout(actor, body.planCode, body.provider, body.payer, requireIdempotencyKey(key))

    @GetMapping("/checkouts/{id}")
    fun checkoutStatus(actor: Actor, @PathVariable id: UUID): CollectionView = checkout.viewFor(actor, id)

    /**
     * Authenticated by the provider's signature, not by a user token (see SecurityConfig). Raw bytes are verified.
     * Providers without signatures (MTN) only prompt a status query. PUT is accepted because MTN may send callbacks with it.
     */
    @RequestMapping("/webhooks/{provider}", method = [RequestMethod.POST, RequestMethod.PUT])
    fun webhook(@PathVariable provider: String, @RequestHeader headers: Map<String, String>, @RequestBody body: ByteArray) =
        WebhookResponse(webhooks.receive(provider, headers, body))

    @PostMapping("/beneficiaries")
    @ResponseStatus(HttpStatus.CREATED)
    fun registerBeneficiary(actor: Actor, @Valid @RequestBody body: RegisterBeneficiaryRequest): BeneficiaryView =
        beneficiaries.register(actor, body.partyId, body.provider, CurrencyCode.of(body.currency), body.destination)

    @PostMapping("/beneficiaries/{id}/verification")
    fun verifyBeneficiary(actor: Actor, @PathVariable id: UUID, @Valid @RequestBody body: BeneficiaryDecisionRequest): BeneficiaryView =
        beneficiaries.decide(actor, id, body.approve, body.verificationRef, body.taxResidency)

    @PostMapping("/payouts")
    @ResponseStatus(HttpStatus.CREATED)
    fun requestPayout(actor: Actor, @RequestHeader(IDEMPOTENCY_KEY_HEADER, required = false) key: String?, @Valid @RequestBody body: PayoutRequestBody): PayoutView =
        payouts.request(actor, body.partyId, CurrencyCode.of(body.currency), body.amountMinor, requireIdempotencyKey(key))

    @GetMapping("/payouts/{id}")
    fun payout(actor: Actor, @PathVariable id: UUID): PayoutView = payouts.viewFor(actor, id)

    @PostMapping("/payouts/{id}/review")
    fun reviewPayout(actor: Actor, @PathVariable id: UUID, @Valid @RequestBody body: PayoutReviewRequest): PayoutView =
        payouts.review(actor, id, body.approve, body.reason)

    @PostMapping("/payouts/{id}/approve")
    fun approvePayout(actor: Actor, @PathVariable id: UUID): PayoutView = payouts.approveAndSubmit(actor, id)
}
