package com.lishadunka.media

import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import kotlin.test.Test
import kotlin.test.assertEquals

/** Rejection reasons are written by the pipeline for operators; artists see only an allow-listed translation. */
class ArtistFacingReasonTest {

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "file could not be decoded as audio|The file could not be read as audio.",
            "file is not a supported audio format|The file is not a supported audio format.",
            "exactly one audio stream is required (found 2)|The file must contain exactly one audio stream.",
            "video streams are not accepted|Video is not accepted; upload audio only.",
            "duration must be between 1 second and 30 minutes|The track must be between 1 second and 30 minutes long.",
            "sample rate must be at least 44100 Hz|The sample rate must be at least 44100 Hz.",
            "channel count must be 1-8|The file must have between 1 and 8 audio channels.",
            "artwork must be square|Artwork must be square.",
            "artwork must be at least 1400x1400 pixels|Artwork must be at least 1400x1400 pixels.",
            "checksum does not match the declared sha256|The upload was incomplete or changed in transit. Upload the file again.",
            "stored object size does not match the declared size|The upload was incomplete or changed in transit. Upload the file again.",
            "malware detected (Win.Test.EICAR_HDB-1)|The file failed the security scan.",
        ],
    )
    fun `known reasons become plain sentences`(reason: String, expected: String) {
        assertEquals(expected, MediaStatusService.artistFacing(reason))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "transcoding failed: /var/lib/lisha/work/8f2c/in.flac: Invalid data found when processing input",
            "transcoder produced an incomplete rendition",
            "processing failed after 5 attempts",
            "artwork could not be processed",
            "duration must be between 1 second and 30 minutes; also /etc/passwd",
            "something new nobody mapped yet",
        ],
    )
    fun `internal or unknown reasons never reach the artist`(reason: String) {
        assertEquals("We couldn't process this file. Try exporting it again; if it keeps failing, contact support.", MediaStatusService.artistFacing(reason))
    }

    @Test
    fun `a missing reason gets the generic message`() {
        assertEquals("We couldn't process this file. Try exporting it again; if it keeps failing, contact support.", MediaStatusService.artistFacing(null))
    }
}
