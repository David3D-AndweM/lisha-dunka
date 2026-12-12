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
    fun apiSecurity(http: HttpSecurity, @Value("\${lisha.runtime.serve-api:true}") serveApi: Boolean): SecurityFilterChain {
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
                // Payment providers authenticate with signed payloads, verified in PaymentWebhookService.
                authorize(HttpMethod.POST, "/api/v1/webhooks/*", permitAll)
                authorize("/api/**", authenticated)
                authorize(anyRequest, denyAll)
            }
            oauth2ResourceServer { jwt { } }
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
    ): Actor {
        val auth = SecurityContextHolder.getContext().authentication as? JwtAuthenticationToken
            ?: throw DomainException(ErrorCode.UNAUTHENTICATED, "Authentication required")
        return accounts.resolve(auth.token)
    }
}

@Configuration
class ActorWebConfig(private val actorResolver: ActorArgumentResolver) : WebMvcConfigurer {
    override fun addArgumentResolvers(resolvers: MutableList<HandlerMethodArgumentResolver>) {
        resolvers.add(actorResolver)
    }
}
