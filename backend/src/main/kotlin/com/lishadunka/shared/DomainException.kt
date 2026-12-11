package com.lishadunka.shared

/**
 * Stable, documented domain error codes (TDS §7.4). The HTTP layer maps these to
 * status codes; the message must be safe to show to the caller.
 */
enum class ErrorCode(val retryable: Boolean) {
    UNAUTHENTICATED(false),
    FORBIDDEN(false),
    NOT_FOUND(false),
    VALIDATION_FAILED(false),
    CONFLICT(false),
    IDEMPOTENCY_KEY_REUSED(false),
    ENTITLEMENT_REQUIRED(false),
    NOT_AVAILABLE_IN_TERRITORY(false),
    NOT_PLAYABLE(false),
    INSUFFICIENT_INVENTORY(false),
    RESERVATION_EXPIRED(false),
    POLICY_NOT_APPROVED(false),
    INVARIANT_VIOLATION(false),
    RATE_LIMITED(true),
    DEPENDENCY_UNAVAILABLE(true),
}

open class DomainException(
    val code: ErrorCode,
    message: String,
    val details: Map<String, String> = emptyMap(),
) : RuntimeException(message)

class NotFoundException(what: String) : DomainException(ErrorCode.NOT_FOUND, "$what not found")

/**
 * Raised when the actor may not perform an action. Deliberately carries no detail about
 * whether the target exists (INV-01).
 */
class ForbiddenException : DomainException(ErrorCode.FORBIDDEN, "Not permitted")
