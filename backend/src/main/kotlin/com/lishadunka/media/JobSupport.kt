package com.lishadunka.media

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat

/** Exponential backoff for infrastructure failures: 30s, 1m, 2m ... capped at 30 minutes. */
object JobBackoff {
    private val BASE: Duration = Duration.ofSeconds(30)
    private val MAX: Duration = Duration.ofMinutes(30)

    fun delayAfter(attempts: Int): Duration = BASE.multipliedBy(1L shl (attempts - 1).coerceIn(0, 10)).coerceAtMost(MAX)
}

/** Streaming SHA-256 of a file, lowercase hex. */
fun sha256Of(file: Path): String {
    val digest = MessageDigest.getInstance("SHA-256")
    Files.newInputStream(file).use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return HexFormat.of().formatHex(digest.digest())
}
