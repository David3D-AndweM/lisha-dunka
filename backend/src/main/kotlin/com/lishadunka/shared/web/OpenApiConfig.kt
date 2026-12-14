package com.lishadunka.shared.web

import io.swagger.v3.core.converter.ModelConverters
import io.swagger.v3.oas.models.media.Content
import io.swagger.v3.oas.models.media.MediaType
import io.swagger.v3.oas.models.media.Schema
import io.swagger.v3.oas.models.responses.ApiResponse
import org.springdoc.core.customizers.OpenApiCustomizer
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * Makes the published contract precise enough to generate type-safe clients:
 * - Kotlin non-nullable properties become `required` (nullable ones are already emitted as `type: [X, "null"]`).
 * - Every operation documents the shared [ApiError] envelope for 4XX/5XX responses.
 */
@Configuration
class OpenApiConfig {

    @Bean
    fun contractPrecision(): OpenApiCustomizer = OpenApiCustomizer { api ->
        val components = api.components ?: return@OpenApiCustomizer
        ModelConverters.getInstance().readAll(ApiError::class.java).forEach { (name, schema) -> components.addSchemas(name, schema) }
        components.schemas?.values?.forEach(::markNonNullableRequired)

        val errorContent = Content().addMediaType("application/json", MediaType().schema(Schema<Any>().`$ref`("#/components/schemas/ApiError")))
        api.paths?.values?.flatMap { it.readOperations() }?.forEach { operation ->
            operation.responses.addApiResponse("4XX", ApiResponse().description("Client error").content(errorContent))
            operation.responses.addApiResponse("5XX", ApiResponse().description("Server error").content(errorContent))
        }
    }

    private fun markNonNullableRequired(schema: Schema<*>) {
        val properties = schema.properties ?: return
        val required = properties.filter { (_, property) -> !isNullable(property) }.keys.sorted()
        schema.required = required.ifEmpty { null }
    }

    private fun isNullable(property: Schema<*>): Boolean =
        property.types?.contains("null") == true || property.nullable == true
}
