package com.lishadunka.shared


const val IDEMPOTENCY_KEY_HEADER = "Idempotency-Key"
private val VALID_KEY = Regex("^[A-Za-z0-9._:-]{8,128}$")

/** Validates a client-supplied Idempotency-Key header (TDS §7.1). */
fun requireIdempotencyKey(raw: String?): String {
    if (raw == null || !VALID_KEY.matches(raw)) {
        throw DomainException(
            ErrorCode.VALIDATION_FAILED,
            "Idempotency-Key header is required (8-128 chars of [A-Za-z0-9._:-])",
            mapOf(IDEMPOTENCY_KEY_HEADER to "invalid"),
        )
    }
    return raw
}

fun idempotencyKeyReused(): DomainException =
    DomainException(ErrorCode.IDEMPOTENCY_KEY_REUSED, "Idempotency-Key was already used with a different request")
