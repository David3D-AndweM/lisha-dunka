package com.lishadunka.media

import org.springframework.boot.context.properties.ConfigurationProperties
import java.nio.file.Path
import java.time.Duration

@ConfigurationProperties("lisha.media")
data class MediaProperties(
    val uploadUrlTtl: Duration = Duration.ofMinutes(15),
    val maxUploadBytes: Long = 500L * 1024 * 1024,
    val storage: Storage = Storage(),
    val scanner: Scanner = Scanner(),
    val worker: Worker = Worker(),
) {
    init {
        require(!uploadUrlTtl.isNegative && uploadUrlTtl <= Duration.ofHours(1)) { "upload-url-ttl must be within (0, 1h]" }
        require(maxUploadBytes in 1..5L * 1024 * 1024 * 1024) { "max-upload-bytes must be within 1 byte..5 GiB" }
    }

    enum class StorageKind { S3, FILESYSTEM }

    data class Storage(
        val kind: StorageKind = StorageKind.S3,
        val endpoint: String = "",
        val region: String = "us-east-1",
        val accessKey: String = "",
        val secretKey: String = "",
        val quarantineBucket: String = "lisha-quarantine",
        val mastersBucket: String = "lisha-masters",
        val mediaBucket: String = "lisha-media",
        /** Root directory for the FILESYSTEM kind (tests and offline development only). */
        val filesystemRoot: Path? = null,
    )

    enum class ScannerMode { CLAMD, DISABLED_UNSAFE }

    data class Scanner(
        val mode: ScannerMode = ScannerMode.CLAMD,
        val host: String = "localhost",
        val port: Int = 3310,
        val timeout: Duration = Duration.ofSeconds(60),
    )

    data class Worker(
        val enabled: Boolean = false,
        val pollIntervalMs: Long = 5_000,
        val lease: Duration = Duration.ofMinutes(30),
        val maxAttempts: Int = 5,
        val ffmpegPath: String = "ffmpeg",
        val ffprobePath: String = "ffprobe",
        val processTimeout: Duration = Duration.ofMinutes(20),
        val maxDuration: Duration = Duration.ofMinutes(60),
    )
}
