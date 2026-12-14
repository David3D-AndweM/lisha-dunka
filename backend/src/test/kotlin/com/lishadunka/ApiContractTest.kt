package com.lishadunka

import com.lishadunka.support.IntegrationTest
import org.springframework.test.web.servlet.get
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Guards the committed client contract (docs/api/openapi.json). Web and Flutter clients are generated from that file,
 * so any change to operations *or schemas* must be accompanied by regenerating it (see README). Fails on drift.
 * The runtime document is always written to build/openapi-runtime.json, which the README's regeneration step formats.
 */
class ApiContractTest : IntegrationTest() {

    private val json = JsonMapper.builder().build()

    private fun operations(spec: JsonNode): Set<String> =
        spec.get("paths").properties().flatMap { (path, methods) -> methods.propertyNames().map { "${it.uppercase()} $path" } }.toSortedSet()

    @Test
    fun `runtime API matches the committed OpenAPI contract`() {
        val runtime = json.readTree(mockMvc.get("/v3/api-docs").andReturn().response.contentAsString)
        val committed = json.readTree(Files.readString(Path.of("../docs/api/openapi.json")))

        Files.createDirectories(Path.of("build"))
        Files.writeString(Path.of("build/openapi-runtime.json"), runtime.toString())

        val added = operations(runtime) - operations(committed)
        val removed = operations(committed) - operations(runtime)
        assertEquals(emptySet(), added + removed.map { "REMOVED $it" }, "API changed: regenerate docs/api/openapi.json")

        // Same operations is not enough: a changed request/response schema silently breaks generated clients.
        for (section in listOf("paths", "components")) {
            assertEquals(committed.get(section), runtime.get(section), "API $section changed: regenerate docs/api/openapi.json")
        }
    }
}
