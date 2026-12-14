package com.lishadunka.shared.web

import com.lishadunka.shared.DomainException
import com.lishadunka.shared.ErrorCode
import com.lishadunka.shared.REQUEST_ID_MDC_KEY
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.stereotype.Component
import org.springframework.web.bind.MethodArgumentNotValidException
import org.springframework.web.bind.MissingRequestHeaderException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.filter.OncePerRequestFilter
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException
import java.util.UUID

/** Consistent error envelope (TDS §7.1): code, safe message, optional field details, request id. */
data class ApiError(
    val code: String,
    val message: String,
    val retryable: Boolean,
    val details: Map<String, String> = emptyMap(),
    /** Always present: [RequestIdFilter] runs first on every request. */
    val requestId: String,
)

const val REQUEST_ID_HEADER = "X-Request-Id"
private val SAFE_REQUEST_ID = Regex("^[A-Za-z0-9._-]{8,64}$")

/** Assigns a correlation id to every request and echoes it on the response. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class RequestIdFilter : OncePerRequestFilter() {
    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        val supplied = request.getHeader(REQUEST_ID_HEADER)
        val requestId = supplied?.takeIf { SAFE_REQUEST_ID.matches(it) } ?: UUID.randomUUID().toString()
        MDC.put(REQUEST_ID_MDC_KEY, requestId)
        response.setHeader(REQUEST_ID_HEADER, requestId)
        try {
            chain.doFilter(request, response)
        } finally {
            MDC.remove(REQUEST_ID_MDC_KEY)
        }
    }
}

@RestControllerAdvice
class ApiExceptionHandler {
    private val log = LoggerFactory.getLogger(javaClass)

    @ExceptionHandler(DomainException::class)
    fun domain(ex: DomainException): ResponseEntity<ApiError> = respond(ex.code, ex.message ?: ex.code.name, ex.details)

    @ExceptionHandler(MethodArgumentNotValidException::class)
    fun invalidBody(ex: MethodArgumentNotValidException): ResponseEntity<ApiError> =
        respond(
            ErrorCode.VALIDATION_FAILED,
            "Request validation failed",
            ex.bindingResult.fieldErrors.associate { it.field to (it.defaultMessage ?: "invalid") },
        )

    @ExceptionHandler(HttpMessageNotReadableException::class, MethodArgumentTypeMismatchException::class, MissingRequestHeaderException::class)
    fun unreadable(ex: Exception): ResponseEntity<ApiError> = respond(ErrorCode.VALIDATION_FAILED, "Malformed request")

    /**
     * Kotlin's `require` is inlined, so an exception thrown by our own validation has one of our classes as its top
     * frame and its message was written for clients. Anything else (JDK, JDBC driver, Spring) may carry internals:
     * the client gets a generic message and the detail is logged.
     */
    @ExceptionHandler(IllegalArgumentException::class)
    fun illegalArgument(ex: IllegalArgumentException): ResponseEntity<ApiError> {
        val ours = ex.stackTrace.firstOrNull()?.className?.startsWith(OUR_PACKAGE) == true
        if (ours && ex.message != null) return respond(ErrorCode.VALIDATION_FAILED, ex.message.orEmpty())
        log.warn("Request rejected by a library argument check: {}", ex.toString())
        return respond(ErrorCode.VALIDATION_FAILED, "Invalid request")
    }

    @ExceptionHandler(DataIntegrityViolationException::class)
    fun integrity(ex: DataIntegrityViolationException): ResponseEntity<ApiError> {
        log.warn("Data integrity violation", ex)
        return respond(ErrorCode.CONFLICT, "Request conflicts with current state")
    }

    @ExceptionHandler(Exception::class)
    fun unexpected(ex: Exception): ResponseEntity<ApiError> {
        log.error("Unhandled exception", ex)
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
            .body(ApiError("INTERNAL", "Unexpected error", retryable = true, requestId = currentRequestId()))
    }

    private fun respond(code: ErrorCode, message: String, details: Map<String, String> = emptyMap()) =
        ResponseEntity.status(statusOf(code))
            .body(ApiError(code.name, message, code.retryable, details, currentRequestId()))

    private fun statusOf(code: ErrorCode): HttpStatus = when (code) {
        ErrorCode.UNAUTHENTICATED -> HttpStatus.UNAUTHORIZED
        ErrorCode.FORBIDDEN -> HttpStatus.FORBIDDEN
        ErrorCode.NOT_FOUND -> HttpStatus.NOT_FOUND
        ErrorCode.VALIDATION_FAILED -> HttpStatus.BAD_REQUEST
        ErrorCode.CONFLICT, ErrorCode.IDEMPOTENCY_KEY_REUSED, ErrorCode.INSUFFICIENT_INVENTORY,
        ErrorCode.RESERVATION_EXPIRED, ErrorCode.INVARIANT_VIOLATION -> HttpStatus.CONFLICT
        ErrorCode.ENTITLEMENT_REQUIRED -> HttpStatus.PAYMENT_REQUIRED
        ErrorCode.NOT_AVAILABLE_IN_TERRITORY, ErrorCode.NOT_PLAYABLE -> HttpStatus.FORBIDDEN
        ErrorCode.POLICY_NOT_APPROVED -> HttpStatus.UNPROCESSABLE_CONTENT
        ErrorCode.RATE_LIMITED -> HttpStatus.TOO_MANY_REQUESTS
        ErrorCode.DEPENDENCY_UNAVAILABLE -> HttpStatus.SERVICE_UNAVAILABLE
    }

    private companion object {
        const val OUR_PACKAGE = "com.lishadunka."
    }

    private fun currentRequestId(): String = MDC.get(REQUEST_ID_MDC_KEY) ?: "unavailable"
}
