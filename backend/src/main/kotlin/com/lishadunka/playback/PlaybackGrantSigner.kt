package com.lishadunka.playback

import com.lishadunka.monetization.StreamQuality
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.stereotype.Component
import java.net.URI
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

@ConfigurationProperties("lisha.playback")
data class PlaybackProperties(
    val grantSecret: String,
    val grantTtl: Duration = Duration.ofMinutes(10),
    val cdnBaseUrl: URI,
    val territoryHeader: String = "X-Lisha-Viewer-Country",
) {
    init {
        require(grantSecret.toByteArray().size >= MIN_SECRET_BYTES) { "lisha.playback.grant-secret must be at least $MIN_SECRET_BYTES bytes" }
        require(!grantTtl.isNegative && !grantTtl.isZero && grantTtl <= Duration.ofHours(1)) { "grant-ttl must be within (0, 1h]" }
        require(cdnBaseUrl.scheme in setOf("https", "http")) { "cdn-base-url must be http(s)" }
    }

    private companion object {
        const val MIN_SECRET_BYTES = 32
    }
}

data class GrantClaims(val sessionId: UUID, val recordingId: UUID, val quality: StreamQuality, val expiresAt: Instant)

/**
 * Short-lived, scoped playback grant (INV-04): HMAC-SHA256 over session, recording, rendition quality and expiry.
 * The CDN edge verifies the same token (reference implementation: infra/edge/verify-grant.mjs, cross-checked
 * against shared test vectors) before serving from the private origin; the API never serves audio bytes or exposes
 * storage credentials. Rotation: add a key id prefix when a second key is introduced.
 */
@Component
class PlaybackGrantSigner(private val properties: PlaybackProperties) {

    private val key = SecretKeySpec(properties.grantSecret.toByteArray(), ALGORITHM)
    private val encoder = Base64.getUrlEncoder().withoutPadding()

    fun sign(claims: GrantClaims): String {
        val payload = payloadOf(claims)
        return "$VERSION.${encoder.encodeToString(payload.toByteArray())}.${encoder.encodeToString(mac(payload))}"
    }

    /** Returns claims only for an authentic, unexpired token. */
    fun verify(token: String, now: Instant): GrantClaims? {
        val parts = token.split('.')
        if (parts.size != 3 || parts[0] != VERSION) return null
        val payload = runCatching { String(Base64.getUrlDecoder().decode(parts[1])) }.getOrNull() ?: return null
        val signature = runCatching { Base64.getUrlDecoder().decode(parts[2]) }.getOrNull() ?: return null
        if (!MessageDigest.isEqual(mac(payload), signature)) return null
        val claims = parse(payload) ?: return null
        return claims.takeIf { now.isBefore(it.expiresAt) }
    }

    /**
     * The grant is a path prefix, not a query parameter: HLS players resolve segment URIs relative to the manifest,
     * so every segment request carries the same `/g/{grant}/` prefix for the edge to verify and strip. The edge must
     * cache on the origin path (without the prefix) and check that the path's recording and quality match the claims.
     */
    fun mediaUrl(token: String, renditionPath: String): String =
        "${properties.cdnBaseUrl.toString().trimEnd('/')}/g/$token/${renditionPath.trim('/')}/index.m3u8"

    private fun payloadOf(c: GrantClaims) = "${c.sessionId}|${c.recordingId}|${c.quality}|${c.expiresAt.epochSecond}"

    private fun parse(payload: String): GrantClaims? {
        val fields = payload.split('|')
        if (fields.size != 4) return null
        return runCatching {
            GrantClaims(UUID.fromString(fields[0]), UUID.fromString(fields[1]), StreamQuality.valueOf(fields[2]), Instant.ofEpochSecond(fields[3].toLong()))
        }.getOrNull()
    }

    private fun mac(payload: String): ByteArray = Mac.getInstance(ALGORITHM).apply { init(key) }.doFinal(payload.toByteArray())

    private companion object {
        const val ALGORITHM = "HmacSHA256"
        const val VERSION = "v1"
    }
}
