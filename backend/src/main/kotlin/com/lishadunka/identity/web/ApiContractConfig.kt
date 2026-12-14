package com.lishadunka.identity.web

import com.lishadunka.identity.Actor
import io.swagger.v3.oas.models.Components
import io.swagger.v3.oas.models.OpenAPI
import io.swagger.v3.oas.models.info.Info
import io.swagger.v3.oas.models.security.SecurityRequirement
import io.swagger.v3.oas.models.security.SecurityScheme
import org.springdoc.core.utils.SpringDocUtils
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * Contract facts owned by the identity module:
 * - [Actor] is resolved server-side from the verified token and must never appear as a client parameter.
 * - Authenticated operations use an OIDC bearer access token.
 */
@Configuration
class ApiContractConfig {

    init {
        SpringDocUtils.getConfig().addRequestWrapperToIgnore(Actor::class.java)
    }

    @Bean
    fun lishaOpenApi(): OpenAPI = OpenAPI()
        .info(Info().title("Lisha Dunka API").version("v1").description("Listener, artist and operations API. Generated clients must not be edited by hand."))
        .components(Components().addSecuritySchemes(BEARER, SecurityScheme().type(SecurityScheme.Type.HTTP).scheme("bearer").bearerFormat("JWT")))
        .addSecurityItem(SecurityRequirement().addList(BEARER))

    private companion object {
        const val BEARER = "bearerAuth"
    }
}
