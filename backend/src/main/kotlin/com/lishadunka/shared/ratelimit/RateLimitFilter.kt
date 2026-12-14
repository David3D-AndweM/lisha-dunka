package com.lishadunka.shared.ratelimit

import com.lishadunka.shared.REQUEST_ID_MDC_KEY
import com.lishadunka.shared.TrustedEdge
import com.lishadunka.shared.web.ApiError
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.MDC
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import org.springframework.web.filter.OncePerRequestFilter
import tools.jackson.databind.json.JsonMapper

/**
 * Two passes around bearer-token authentication. [Phase.BEFORE_AUTHENTICATION] applies NETWORK rules, so floods of
 * junk tokens are limited before any signature is checked. [Phase.AFTER_AUTHENTICATION] applies ACCOUNT and CLIENT
 * rules; if they reject, the network token taken earlier is given back so one abuser cannot exhaust a shared
 * network's allowance with requests that were refused anyway.
 *
 * Not components: they are added to the security chain only, never registered a second time as servlet filters.
 */
class RateLimitFilter(
    private val limiter: RateLimiter,
    private val edge: TrustedEdge,
    private val json: JsonMapper,
    private val phase: Phase,
) : OncePerRequestFilter() {

    enum class Phase(val scopes: Set<RateLimitScope>) {
        BEFORE_AUTHENTICATION(setOf(RateLimitScope.NETWORK)),
        AFTER_AUTHENTICATION(setOf(RateLimitScope.ACCOUNT, RateLimitScope.CLIENT)),
    }

    /** Both phases run once per request; each needs its own "already filtered" marker. */
    override fun getAlreadyFilteredAttributeName(): String = "${RateLimitFilter::class.java.name}.${phase.name}.FILTERED"

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        val token = (SecurityContextHolder.getContext().authentication as? JwtAuthenticationToken)?.token
        val decision = limiter.check(
            RateLimitRequest(
                method = request.method,
                path = request.requestURI.removePrefix(request.contextPath),
                account = token?.subject,
                address = edge.clientAddressOf(request),
                client = token?.let { it.getClaimAsString("azp") ?: it.getClaimAsString("client_id") },
            ),
            phase.scopes,
        )
        when (decision) {
            is RateLimitDecision.Allowed -> {
                if (phase == Phase.BEFORE_AUTHENTICATION) request.setAttribute(NETWORK_TOKENS, decision.consumed)
                chain.doFilter(request, response)
            }
            is RateLimitDecision.Throttled -> {
                if (phase == Phase.AFTER_AUTHENTICATION) earlierTokens(request)?.let(limiter::refund)
                reject(response, decision)
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun earlierTokens(request: HttpServletRequest): List<ConsumedToken>? = request.getAttribute(NETWORK_TOKENS) as? List<ConsumedToken>

    private fun reject(response: HttpServletResponse, decision: RateLimitDecision.Throttled) {
        val seconds = ((decision.retryAfter.toMillis() + MILLIS_PER_SECOND - 1) / MILLIS_PER_SECOND).coerceAtLeast(1)
        response.status = HttpStatus.TOO_MANY_REQUESTS.value()
        response.setHeader("Retry-After", seconds.toString())
        response.contentType = MediaType.APPLICATION_JSON_VALUE
        val body = ApiError(
            code = "RATE_LIMITED",
            message = "Too many requests. Try again in $seconds seconds.",
            retryable = true,
            details = emptyMap(),
            requestId = MDC.get(REQUEST_ID_MDC_KEY) ?: "unavailable",
        )
        json.writeValue(response.outputStream, body)
    }

    private companion object {
        const val MILLIS_PER_SECOND = 1000L
        val NETWORK_TOKENS = "${RateLimitFilter::class.java.name}.NETWORK_TOKENS"
    }
}
