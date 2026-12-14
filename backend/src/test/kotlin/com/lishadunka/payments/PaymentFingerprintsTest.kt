package com.lishadunka.payments

import com.lishadunka.shared.Hashing
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Phone numbers are a small space: an unkeyed hash of one is reversible by enumeration. The fingerprint is keyed. */
class PaymentFingerprintsTest {
    private fun key(fill: Int) = Base64.getEncoder().encodeToString(ByteArray(32) { fill.toByte() })
    private val fingerprint = PaymentFingerprints(key(1))

    @Test
    fun `the same payer always gets the same fingerprint, and different payers different ones`() {
        assertEquals(fingerprint.payer("0977000000"), PaymentFingerprints(key(1)).payer("0977000000"))
        assertNotEquals(fingerprint.payer("0977000000"), fingerprint.payer("0977000001"))
    }

    @Test
    fun `without the key a fingerprint cannot be recomputed from the phone number`() {
        val value = fingerprint.payer("0977000000")
        assertTrue(Regex("^v1:[0-9a-f]{64}$").matches(value), value)
        assertNotEquals(Hashing.sha256Hex("payer:0977000000"), value.removePrefix("v1:"))
        assertNotEquals(value, PaymentFingerprints(key(2)).payer("0977000000"), "a different key gives a different fingerprint")
    }

    @Test
    fun `the fingerprint key is derived, so it never equals the encryption key's own output`() {
        // Domain separation: HMAC under the raw destination key must not be what is stored.
        val raw = javax.crypto.Mac.getInstance("HmacSHA256").apply {
            init(javax.crypto.spec.SecretKeySpec(Base64.getDecoder().decode(key(1)), "HmacSHA256"))
        }.doFinal("0977000000".toByteArray()).joinToString("") { "%02x".format(it) }
        assertNotEquals(raw, fingerprint.payer("0977000000").removePrefix("v1:"))
    }

    @Test
    fun `a key that is not 32 bytes is refused`() {
        assertFailsWith<IllegalArgumentException> { PaymentFingerprints(Base64.getEncoder().encodeToString(ByteArray(16))) }
    }

    @Test
    fun `payout destinations get their own keyed fingerprint, unrelated to the payer one for the same number`() {
        val destination = fingerprint.destination("0977000000")
        assertTrue(Regex("^v1:[0-9a-f]{64}$").matches(destination), destination)
        assertNotEquals(fingerprint.payer("0977000000"), destination)
        assertNotEquals(Hashing.sha256Hex("dest:0977000000"), destination.removePrefix("v1:"))
        assertEquals(destination, PaymentFingerprints(key(1)).destination("0977000000"))
    }

}
