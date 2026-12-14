package com.lishadunka.discovery.web

import com.lishadunka.discovery.Chart
import com.lishadunka.discovery.ChartMethodology
import com.lishadunka.discovery.ChartService
import com.lishadunka.discovery.SearchPage
import com.lishadunka.discovery.SearchService
import com.lishadunka.discovery.SearchType
import com.lishadunka.identity.Actor
import com.lishadunka.shared.TrustedEdge
import jakarta.servlet.http.HttpServletRequest
import jakarta.validation.Valid
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

data class MethodologyRequest(
    @field:Pattern(regexp = "^[A-Za-z0-9._-]{1,64}$") val version: String,
    @field:Min(1) @field:Max(90) val windowDays: Int,
    @field:Min(1) val minListenerDays: Int,
    @field:Min(1) @field:Max(200) val chartSize: Int = 20,
    @field:NotBlank @field:Size(max = 2000) val description: String,
)

/** Public discovery API. The viewer's territory comes only from the trusted edge header, never from a parameter. */
@RestController
@RequestMapping("/api/v1")
class DiscoveryController(
    private val search: SearchService,
    private val charts: ChartService,
    private val edge: TrustedEdge,
) {

    @GetMapping("/search")
    fun search(
        @RequestParam q: String,
        @RequestParam(required = false) type: SearchType?,
        @RequestParam(defaultValue = "20") limit: Int,
        @RequestParam(defaultValue = "0") offset: Int,
        request: HttpServletRequest,
    ): SearchPage = search.search(q.take(MAX_QUERY_CHARS), type, territoryOf(request), limit, offset)

    /** The latest Top chart for a territory, with its methodology published alongside the entries. */
    @GetMapping("/charts/{territory}/top")
    fun topChart(@PathVariable territory: String): Chart = charts.latest(territory.uppercase())

    @PostMapping("/chart-methodologies")
    @ResponseStatus(HttpStatus.CREATED)
    fun approveMethodology(actor: Actor, @Valid @RequestBody body: MethodologyRequest) =
        charts.approveMethodology(actor, ChartMethodology(body.version, body.windowDays, body.minListenerDays, body.chartSize, body.description))

    private fun territoryOf(request: HttpServletRequest): String? = edge.territoryOf(request)

    private companion object {
        const val MAX_QUERY_CHARS = 200
    }
}
