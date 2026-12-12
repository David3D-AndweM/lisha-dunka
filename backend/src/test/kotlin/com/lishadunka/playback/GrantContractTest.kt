package com.lishadunka.playback

import com.lishadunka.monetization.StreamQuality
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Pins the grant token format to the vectors the CDN edge verifier (infra/edge/verify-grant.mjs) is tested
 * against. If this fails, the edge and the API disagree and every playback would be refused.
 */
class GrantContractTest {

    @Test
    fun `signer produces exactly the shared vector token`() {
        val vector = JsonMapper.builder().build().readTree(Files.readString(Path.of("../infra/edge/grant-test-vectors.json")))
        val signer = PlaybackGrantSigner(PlaybackProperties(grantSecret = vector.get("secret").asString(), cdnBaseUrl = URI("https://cdn.example")))
        val claims = GrantClaims(
            sessionId = UUID.fromString(vector.get("sessionId").asString()),
            recordingId = UUID.fromString(vector.get("recordingId").asString()),
            quality = StreamQuality.valueOf(vector.get("quality").asString()),
            expiresAt = Instant.ofEpochSecond(vector.get("expiresAtEpochSeconds").asLong()),
        )

        assertEquals(vector.get("token").asString(), signer.sign(claims))
        assertEquals(claims, signer.verify(vector.get("token").asString(), claims.expiresAt.minusSeconds(1)))
    }
}
