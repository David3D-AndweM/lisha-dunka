package com.lishadunka.identity.web

import com.lishadunka.identity.AccountService
import com.lishadunka.identity.Actor
import com.lishadunka.shared.DomainException
import com.lishadunka.shared.ErrorCode
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.MethodParameter
import org.springframework.http.HttpMethod
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.annotation.web.invoke
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import org.springframework.security.web.SecurityFilterChain
import org.springframework.stereotype.Component
import org.springframework.web.bind.support.WebDataBinderFactory
import org.springframework.web.context.request.NativeWebRequest
import org.springframework.web.method.support.HandlerMethodArgumentResolver
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter
import com.lishadunka.shared.ratelimit.RateLimitFilter
import com.lishadunka.shared.ratelimit.RateLimiter
import com.lishadunka.shared.TrustedEdge
import tools.jackson.databind.json.JsonMapper
import org.springframework.web.method.support.ModelAndViewContainer
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer

/**
 * Stateless bearer-token API (OIDC access tokens). CSRF protection is unnecessary because no cookies or
 * ambient credentials are accepted; if cookie sessions are ever introduced (e.g. a BFF), CSRF must be enabled.
 */
@Configuration
class SecurityConfig {

    /**
     * Worker deployments set `lisha.runtime.serve-api=false`: only health probes answer, so a mis-exposed worker
     * cannot serve the API.
     */
    @Bean
    fun apiSecurity(
        http: HttpSecurity,
        @Value("\${lisha.runtime.serve-api:true}") serveApi: Boolean,
        rateLimiter: RateLimiter,
        edge: TrustedEdge,
        json: JsonMapper,
    ): SecurityFilterChain {
        if (!serveApi) {
            http {
                csrf { disable() }
                sessionManagement { sessionCreationPolicy = SessionCreationPolicy.STATELESS }
                authorizeHttpRequests {
                    authorize("/actuator/health/**", permitAll)
                    authorize(anyRequest, denyAll)
                }
            }
            return http.build()
        }
        http {
            csrf { disable() }
            sessionManagement { sessionCreationPolicy = SessionCreationPolicy.STATELESS }
            headers {
                contentTypeOptions { }
                frameOptions { deny = true }
                httpStrictTransportSecurity { includeSubDomains = true; maxAgeInSeconds = 31_536_000 }
            }
            authorizeHttpRequests {
                authorize("/actuator/health/**", permitAll)
                authorize(HttpMethod.GET, "/api/v1/artists/*", permitAll)
                authorize(HttpMethod.GET, "/api/v1/releases/*", permitAll)
                authorize(HttpMethod.GET, "/api/v1/events/*", permitAll)
                authorize(HttpMethod.GET, "/api/v1/search", permitAll)
                authorize(HttpMethod.GET, "/api/v1/recordings", permitAll)
                authorize(HttpMethod.GET, "/api/v1/charts/**", permitAll)
                authorize(HttpMethod.GET, "/api/v1/playlists/*", permitAll)
                authorize(HttpMethod.GET, "/v3/api-docs", permitAll)
                authorize(HttpMethod.GET, "/v3/api-docs/**", permitAll)
                // Payment providers authenticate with signed payloads, verified in PaymentWebhookService.
                authorize(HttpMethod.POST, "/api/v1/webhooks/*", permitAll)
                authorize(HttpMethod.PUT, "/api/v1/webhooks/*", permitAll)
                authorize("/api/**", authenticated)
                authorize(anyRequest, denyAll)
            }
            oauth2ResourceServer { jwt { } }
            // Network limits before token checks (junk-token floods count); account and client limits once the token is known.
            // Both run before authorization, so anonymous requests to protected paths count too.
            addFilterBefore<BearerTokenAuthenticationFilter>(RateLimitFilter(rateLimiter, edge, json, RateLimitFilter.Phase.BEFORE_AUTHENTICATION))
            addFilterAfter<BearerTokenAuthenticationFilter>(RateLimitFilter(rateLimiter, edge, json, RateLimitFilter.Phase.AFTER_AUTHENTICATION))
        }
        return http.build()
    }
}

/** Injects the resolved [Actor] into controller methods. */
@Component
class ActorArgumentResolver(private val accounts: AccountService) : HandlerMethodArgumentResolver {
    override fun supportsParameter(parameter: MethodParameter) = parameter.parameterType == Actor::class.java

    override fun resolveArgument(
        parameter: MethodParameter,
        mavContainer: ModelAndViewContainer?,
        webRequest: NativeWebRequest,
        binderFactory: WebDataBinderFactory?,
    ): Actor? {
        val auth = SecurityContextHolder.getContext().authentication as? JwtAuthenticationToken
        if (auth == null) {
            // A nullable `Actor?` parameter marks an endpoint usable anonymously; a non-null one requires sign-in.
            if (parameter.isOptional) return null
            throw DomainException(ErrorCode.UNAUTHENTICATED, "Authentication required")
        }
        return accounts.resolve(auth.token)
    }
}

@Configuration
class ActorWebConfig(private val actorResolver: ActorArgumentResolver) : WebMvcConfigurer {
    override fun addArgumentResolvers(resolvers: MutableList<HandlerMethodArgumentResolver>) {
        resolvers.add(actorResolver)
    }
}
