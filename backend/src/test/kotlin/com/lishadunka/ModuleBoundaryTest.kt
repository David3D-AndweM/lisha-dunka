package com.lishadunka

import org.springframework.modulith.core.ApplicationModules
import kotlin.test.Test

/**
 * Enforces the modular-monolith boundaries (TDS §3.1, §5.1): no dependency cycles, and modules may only use
 * another module's top-level (API) package, never its internals such as `web` sub-packages.
 */
class ModuleBoundaryTest {
    private val modules = ApplicationModules.of(LishaDunkaApplication::class.java)

    @Test
    fun `module dependencies respect declared boundaries`() {
        modules.verify()
    }
}
