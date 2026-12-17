package com.lishadunka.payments.web

import com.lishadunka.identity.Actor
import com.lishadunka.payments.RefundService
import com.lishadunka.payments.RefundStatus
import com.lishadunka.payments.RefundView
import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

data class RefundDecisionRequest(val approve: Boolean, @field:NotBlank @field:Size(max = 500) val note: String)
data class RefundReproposeRequest(@field:NotBlank @field:Size(max = 500) val note: String)

/** The finance refund queue (ADR 0003, BP-10). Requires MANAGE_REFUNDS; responses carry payment details, so never cached. */
@RestController
@RequestMapping("/api/v1/finance/refunds")
class RefundsController(private val refunds: RefundService) {
    @GetMapping
    fun list(actor: Actor, @RequestParam(required = false) status: RefundStatus?): ResponseEntity<List<RefundView>> = noStore(refunds.list(actor, status))

    @PostMapping("/{id}/decision")
    fun decide(actor: Actor, @PathVariable id: UUID, @Valid @RequestBody body: RefundDecisionRequest): ResponseEntity<RefundView> =
        noStore(refunds.decide(actor, id, body.approve, body.note))

    @PostMapping("/{id}/repropose")
    fun repropose(actor: Actor, @PathVariable id: UUID, @Valid @RequestBody body: RefundReproposeRequest): ResponseEntity<RefundView> =
        noStore(refunds.repropose(actor, id, body.note))

    private fun <T : Any> noStore(body: T): ResponseEntity<T> = ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body)
}
