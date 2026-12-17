package com.lishadunka.payments

import com.lishadunka.payments.mtn.MtnMomoProperties
import com.lishadunka.payments.mtn.MtnMomoProvider
import org.slf4j.LoggerFactory
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.security.SecureRandom
import java.time.Duration
import java.util.Base64
import java.util.HexFormat
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@ConfigurationProperties("lisha.payments")
data class PaymentsProperties(
    /** Base64 AES-256 key for payout destinations, from the secret manager. Required. */
    val destinationKey: String,
    val webhookTolerance: Duration = Duration.ofMinutes(5),
    val reconcileIntervalMs: Long = 60_000,
    /** Unresolved collections/payouts are re-queried no more often than this. */
    val recheckAfter: Duration = Duration.ofMinutes(2),
    /**
     * Minimum payout per currency in minor units (BP-08, a finance/legal decision). A currency without an
     * entry cannot be paid out at all.
     */
    val payoutMinimums: Map<String, Long> = emptyMap(),
    val sandbox: Sandbox = Sandbox(),
    /** MTN MoMo direct integration (D-05). Off until MTN credentials and go-live approval exist. */
    val mtn: MtnMomoProperties = MtnMomoProperties(),
) {
    data class Sandbox(val enabled: Boolean = false, val webhookSecret: String = "")
}

/**
 * AES-256-GCM for sensitive fields (payout destinations). Ciphertext format: `v1:` + base64(iv || ciphertext+tag).
 * The version prefix leaves room for key rotation.
 */
class FieldCipher(base64Key: String) {
    private val key = SecretKeySpec(
        Base64.getDecoder().decode(base64Key).also { require(it.size == 32) { "lisha.payments.destination-key must be 32 bytes (base64)" } },
        "AES",
    )
    private val random = SecureRandom()

    fun encrypt(plaintext: String): String {
        val iv = ByteArray(IV_BYTES).also(random::nextBytes)
        val cipher = Cipher.getInstance(TRANSFORM).apply { init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv)) }
        return "v1:" + Base64.getEncoder().encodeToString(iv + cipher.doFinal(plaintext.toByteArray()))
    }

    fun decrypt(ciphertext: String): String {
        require(ciphertext.startsWith("v1:")) { "unsupported ciphertext version" }
        val bytes = Base64.getDecoder().decode(ciphertext.removePrefix("v1:"))
        val cipher = Cipher.getInstance(TRANSFORM).apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, bytes, 0, IV_BYTES)) }
        return String(cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES))
    }

    private companion object {
        const val TRANSFORM = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }
}

/**
 * Keyed fingerprints of payment identifiers (a payer's wallet, a payout destination). Phone and wallet numbers are a
 * small space, so an unkeyed hash could be reversed by enumeration; an HMAC cannot be without the key. Each purpose has
 * its own key, derived from the destination key with a fixed label (domain separation): no extra secret to deploy, the
 * same number fingerprints differently per purpose, and a derived key can neither decrypt destinations nor be turned
 * back into the encryption key. Rotating the destination key changes every fingerprint.
 */
class PaymentFingerprints(base64DestinationKey: String) {
    private val payerKey: SecretKeySpec
    private val destinationKey: SecretKeySpec

    init {
        val master = Base64.getDecoder().decode(base64DestinationKey)
        require(master.size == 32) { "lisha.payments.destination-key must be 32 bytes (base64)" }
        val masterKey = SecretKeySpec(master, ALGORITHM)
        payerKey = SecretKeySpec(hmac(masterKey, PAYER_LABEL.toByteArray()), ALGORITHM)
        destinationKey = SecretKeySpec(hmac(masterKey, DESTINATION_LABEL.toByteArray()), ALGORITHM)
    }

    /** Recognises a retried checkout by the same payer. `v1:` + hex HMAC-SHA256 of the normalised payer. */
    fun payer(normalizedPayer: String): String = fingerprint(payerKey, normalizedPayer)

    /** Fingerprint of a normalised payout destination (the destination itself is stored encrypted). */
    fun destination(normalizedDestination: String): String = fingerprint(destinationKey, normalizedDestination)

    private fun fingerprint(key: SecretKeySpec, value: String) = "v1:" + HexFormat.of().formatHex(hmac(key, value.toByteArray()))

    private companion object {
        const val ALGORITHM = "HmacSHA256"
        const val PAYER_LABEL = "lisha.payments/payer-fingerprint/v1"
        const val DESTINATION_LABEL = "lisha.payments/destination-fingerprint/v1"

        fun hmac(key: SecretKeySpec, data: ByteArray): ByteArray = Mac.getInstance(ALGORITHM).apply { init(key) }.doFinal(data)
    }
}

@Configuration
class PaymentsConfig {
    private val log = LoggerFactory.getLogger(javaClass)

    @Bean
    fun fieldCipher(properties: PaymentsProperties) = FieldCipher(properties.destinationKey)

    @Bean
    fun paymentFingerprints(properties: PaymentsProperties) = PaymentFingerprints(properties.destinationKey)

    /** Real adapters are added here once providers are selected (D-05). The sandbox is opt-in and announced loudly. */
    @Bean
    fun paymentProviders(properties: PaymentsProperties): PaymentProviders {
        val providers = buildList {
            if (properties.sandbox.enabled) {
                log.warn("SANDBOX PAYMENT PROVIDER ENABLED. No real money moves. Never enable this where real users pay.")
                add(SandboxPaymentProvider(properties.sandbox.webhookSecret, properties.webhookTolerance))
            }
            if (properties.mtn.enabled) {
                log.info("MTN MoMo enabled for target environment {}", properties.mtn.targetEnvironment)
                add(MtnMomoProvider(properties.mtn))
            }
        }
        return PaymentProviders(providers)
    }
}
