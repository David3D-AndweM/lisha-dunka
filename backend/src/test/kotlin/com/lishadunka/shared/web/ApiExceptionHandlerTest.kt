package com.lishadunka.shared.web

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals

/** Validation messages we wrote reach the client; messages from libraries (JDK, driver, Spring) never do. */
class ApiExceptionHandlerTest {

    private val handler = ApiExceptionHandler()

    @Test
    fun `our own validation message is returned as written`() {
        val ours = runCatching { require(false) { "limit must be within 1..100" } }.exceptionOrNull() as IllegalArgumentException
        val response = handler.illegalArgument(ours)
        assertEquals(400, response.statusCode.value())
        assertEquals("VALIDATION_FAILED", response.body?.code)
        assertEquals("limit must be within 1..100", response.body?.message)
    }

    @Test
    fun `a library's exception message is replaced with a generic one`() {
        val library = runCatching { UUID.fromString("not-a-uuid /internal/detail") }.exceptionOrNull() as IllegalArgumentException
        val response = handler.illegalArgument(library)
        assertEquals(400, response.statusCode.value())
        assertEquals("Invalid request", response.body?.message)
    }
}
