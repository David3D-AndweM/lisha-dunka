package com.lishadunka.payments

import com.lishadunka.identity.Actor
import com.lishadunka.identity.AuditLog
import com.lishadunka.identity.AuthorizationService
import com.lishadunka.identity.Permission
import com.lishadunka.identity.ResourceRef
import com.lishadunka.rights.RightsService
import com.lishadunka.shared.CurrencyCode
import com.lishadunka.shared.DomainException
import com.lishadunka.shared.ErrorCode
import com.lishadunka.shared.ForbiddenException
import com.lishadunka.shared.NotFoundException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

enum class BeneficiaryStatus { PENDING_VERIFICATION, VERIFIED, REJECTED, REVOKED }

data class BeneficiaryView(val id: UUID, val partyId: UUID, val provider: String, val currency: String, val destinationHint: String, val status: BeneficiaryStatus)

/** Internal: includes the decrypted destination. Never returned over HTTP. */
/** Which withholding rate applies to this payee (ADR 0003); recorded by finance with the KYC check. */
enum class TaxResidency { RESIDENT, NON_RESIDENT }

data class PayableBeneficiary(
    val id: UUID,
    val partyId: UUID,
    val provider: String,
    val currency: CurrencyCode,
    val destination: String,
    val taxResidency: TaxResidency,
)

/**
 * Payout destinations (BP-08: pay only a verified beneficiary). A payee registers a destination for a party linked
 * to their own account; finance verifies it against an out-of-band KYC check and records the case reference.
 * The verifier can never be the payee (also a database constraint).
 */
@Service
class BeneficiaryService(
    private val jdbc: JdbcClient,
    private val rights: RightsService,
    private val providers: PaymentProviders,
    private val cipher: FieldCipher,
    private val fingerprints: PaymentFingerprints,
    private val authorization: AuthorizationService,
    private val audit: AuditLog,
) {

    @Transactional
    fun register(actor: Actor, partyId: UUID, providerId: String, currency: CurrencyCode, destination: String): BeneficiaryView {
        if (partyId !in rights.partiesOf(actor.accountId)) {
            audit.denied(actor.accountId, "REGISTER_BENEFICIARY", "RIGHTS_PARTY", partyId.toString())
            throw ForbiddenException()
        }
        providers.find(providerId) ?: throw DomainException(ErrorCode.VALIDATION_FAILED, "Payment provider '$providerId' is not available")
        val normalized = destination.trim().replace(" ", "")
        require(DESTINATION.matches(normalized)) { "destination must be 6-34 characters of digits, letters, '+', '-' or '_'" }

        val id = UUID.randomUUID()
        try {
            jdbc.sql(
                """
                insert into payments.beneficiaries (id, party_id, account_id, provider, currency, destination_ciphertext, destination_hash, destination_hint, status)
                values (:id, :party, :a, :p, :c, :ct, :h, :hint, 'PENDING_VERIFICATION')
                """,
            )
                .param("id", id).param("party", partyId).param("a", actor.accountId).param("p", providerId).param("c", currency.code)
                .param("ct", cipher.encrypt(normalized)).param("h", fingerprints.destination(normalized)).param("hint", "…" + normalized.takeLast(4))
                .update()
        } catch (ex: org.springframework.dao.DuplicateKeyException) {
            throw DomainException(ErrorCode.CONFLICT, "This party already has an active beneficiary for $currency; revoke it first")
        }
        audit.succeeded(actor.accountId, "REGISTER_BENEFICIARY", "BENEFICIARY", id.toString(), "party $partyId via $providerId")
        return view(id)
    }

    @Transactional
    fun decide(actor: Actor, beneficiaryId: UUID, approve: Boolean, verificationRef: String, taxResidency: TaxResidency?): BeneficiaryView {
        authorization.require(actor, Permission.MANAGE_PAYOUTS, ResourceRef.PLATFORM)
        require(verificationRef.isNotBlank() && verificationRef.length <= 200) { "a KYC/verification case reference is required" }
        // Withholding cannot be computed without it (ADR 0003), so an approval without a residency is refused.
        if (approve && taxResidency == null) {
            throw DomainException(ErrorCode.VALIDATION_FAILED, "The payee's tax residency is required to approve a beneficiary")
        }
        val (status, owner) = jdbc.sql("select status, account_id from payments.beneficiaries where id = :id for update")
            .param("id", beneficiaryId)
            .query { rs, _ -> BeneficiaryStatus.valueOf(rs.getString(1)) to rs.getObject(2, UUID::class.java) }
            .optional().orElseThrow { NotFoundException("Beneficiary") }
        if (owner == actor.accountId) throw DomainException(ErrorCode.FORBIDDEN, "A payee cannot verify their own beneficiary")
        if (status != BeneficiaryStatus.PENDING_VERIFICATION) throw DomainException(ErrorCode.CONFLICT, "Beneficiary is $status")
        val decision = if (approve) BeneficiaryStatus.VERIFIED else BeneficiaryStatus.REJECTED
        jdbc.sql("update payments.beneficiaries set status = :s, verified_by = :by, verification_ref = :ref, tax_residency = :tr, decided_at = now() where id = :id")
            .param("s", decision.name).param("by", actor.accountId).param("ref", verificationRef.trim()).param("tr", taxResidency?.name).param("id", beneficiaryId).update()
        audit.succeeded(actor.accountId, "BENEFICIARY_$decision", "BENEFICIARY", beneficiaryId.toString(), verificationRef)
        return view(beneficiaryId)
    }

    /** The verified beneficiary for a party and currency, with its destination decrypted for submission. */
    fun payable(partyId: UUID, currency: CurrencyCode): PayableBeneficiary? =
        jdbc.sql("select id, provider, destination_ciphertext, tax_residency from payments.beneficiaries where party_id = :p and currency = :c and status = 'VERIFIED'")
            .param("p", partyId).param("c", currency.code)
            .query { rs, _ ->
                PayableBeneficiary(rs.getObject(1, UUID::class.java), partyId, rs.getString(2), currency, cipher.decrypt(rs.getString(3)), residencyOf(rs.getString(4)))
            }
            .optional().orElse(null)

    fun byId(id: UUID): PayableBeneficiary =
        jdbc.sql("select party_id, provider, currency, destination_ciphertext, tax_residency from payments.beneficiaries where id = :id")
            .param("id", id)
            .query { rs, _ ->
                PayableBeneficiary(id, rs.getObject(1, UUID::class.java), rs.getString(2), CurrencyCode.of(rs.getString(3).trim()), cipher.decrypt(rs.getString(4)),
                    residencyOf(rs.getString(5)))
            }
            .single()

    private fun view(id: UUID): BeneficiaryView =
        jdbc.sql("select id, party_id, provider, currency, destination_hint, status from payments.beneficiaries where id = :id")
            .param("id", id)
            .query { rs, _ ->
                BeneficiaryView(rs.getObject(1, UUID::class.java), rs.getObject(2, UUID::class.java), rs.getString(3), rs.getString(4).trim(), rs.getString(5),
                    BeneficiaryStatus.valueOf(rs.getString(6)))
            }
            .single()

    private companion object {
        val DESTINATION = Regex("^[A-Za-z0-9+_-]{6,34}$")
    }

    /** Beneficiaries verified before V22 have no residency recorded; the safe reading is the higher rate. */
    private fun residencyOf(stored: String?): TaxResidency = stored?.let(TaxResidency::valueOf) ?: TaxResidency.NON_RESIDENT

}
