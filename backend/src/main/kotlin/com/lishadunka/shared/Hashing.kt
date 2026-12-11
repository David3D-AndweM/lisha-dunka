package com.lishadunka.shared

import java.security.MessageDigest
import java.util.HexFormat

object Hashing {
    fun sha256Hex(value: String): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)))
}
