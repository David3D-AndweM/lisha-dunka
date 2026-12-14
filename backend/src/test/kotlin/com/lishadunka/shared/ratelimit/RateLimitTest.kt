package com.lishadunka.shared.ratelimit

import com.lishadunka.support.IntegrationTest
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.io.ClassPathResource
import org.springframework.http.server.PathContainer
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.web.servlet.get
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping
import org.springframework.web.util.pattern.PathPatternParser
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * TDS §7.1: rate limits by account, IP/network, client and sensitive operation, with Retry-After on throttling.
 * The test profile adds probe rules (capacity 2 per minute) on paths nothing else calls, so these tests cannot
 * throttle the rest of the suite.
 */
class RateLimitTest : IntegrationTest() {

    @Autowired private lateinit var limiter: RateLimiter
    @Autowired private lateinit var properties: RateLimitProperties
    @Autowired @Qualifier("requestMappingHandlerMapping") private lateinit var handlerMapping: RequestMappingHandlerMapping

    @Test
    fun `an account over its limit gets 429 with Retry-After and the error envelope`() {
        val user = newUser()
        repeat(2) { assertNotEquals(429, statusOf("/api/v1/rate-limit-probe/account", asUser(user))) }
        mockMvc.get("/api/v1/rate-limit-probe/account") { with(asUser(user)) }.andExpect {
            status { isTooManyRequests() }
            header { string("Retry-After", org.hamcrest.Matchers.matchesPattern("[1-9][0-9]?")) }
            jsonPath("$.code") { value("RATE_LIMITED") }
            jsonPath("$.retryable") { value(true) }
            jsonPath("$.requestId") { exists() }
        }
        assertNotEquals(429, statusOf("/api/v1/rate-limit-probe/account", asUser(newUser())), "another account has its own bucket")
    }

    @Test
    fun `anonymous floods are limited by network before authorization, IPv6 by its 64-bit prefix`() {
        val group = Integer.toHexString((1..0xfffe).random())
        val prefix = "2001:db8:$group:7"
        assertEquals(401, statusOf("/api/v1/rate-limit-probe/address", address = "$prefix::1"))
        assertEquals(401, statusOf("/api/v1/rate-limit-probe/address", address = "$prefix::2"))
        assertEquals(429, statusOf("/api/v1/rate-limit-probe/address", address = "$prefix:0:ffff:1:9"), "same /64 shares a bucket")
        assertEquals(401, statusOf("/api/v1/rate-limit-probe/address", address = "2001:db8:$group:8::1"), "next /64 does not")
    }

    @Test
    fun `IPv4 is keyed per address and an IPv4-mapped IPv6 address is the same client`() {
        val v4 = "198.51.100.${(1..254).random()}"
        assertEquals(RateLimitScope.networkOf(v4), RateLimitScope.networkOf("::ffff:$v4"))
        assertNotEquals(RateLimitScope.networkOf("198.51.100.1"), RateLimitScope.networkOf("198.51.100.2"))
        assertEquals("not-an-address", RateLimitScope.networkOf("not-an-address"), "never resolves names")
    }

    @Test
    fun `each OAuth client has its own bucket`() {
        val client = "client-${UUID.randomUUID()}"
        fun asClient(c: String) = jwt().jwt { it.subject("user-${UUID.randomUUID()}").claim("azp", c) }
        repeat(2) { assertNotEquals(429, statusOf("/api/v1/rate-limit-probe/client", asClient(client))) }
        assertEquals(429, statusOf("/api/v1/rate-limit-probe/client", asClient(client)), "different users, same client")
        assertNotEquals(429, statusOf("/api/v1/rate-limit-probe/client", asClient("other-$client")))
    }

    @Test
    fun `concurrent requests never exceed the capacity`() {
        val request = RateLimitRequest("GET", "/api/v1/rate-limit-probe/account", account = "acct-${UUID.randomUUID()}", address = "192.0.2.1", client = null)
        val pool = Executors.newFixedThreadPool(16)
        val start = CountDownLatch(1)
        val results = (1..40).map { pool.submit<RateLimitDecision> { start.await(); limiter.check(request, RateLimitScope.entries.toSet()) } }
        start.countDown()
        val allowed = results.count { it.get(30, TimeUnit.SECONDS) is RateLimitDecision.Allowed }
        pool.shutdown()
        assertEquals(2, allowed)
    }

    @Test
    fun `when Redis refuses or silently drops connections, limits still hold per instance and nothing waits`() {
        // 127.0.0.1:1 refuses at once; 10.255.255.1 is unroutable, so a connect there hangs until its timeout.
        for (uri in listOf("redis://127.0.0.1:1/0", "redis://10.255.255.1:6379/0")) {
            RateLimiter(properties.copy(redisUri = uri, timeout = Duration.ofMillis(200))).use { degraded ->
                val request = RateLimitRequest("GET", "/api/v1/rate-limit-probe/account", "acct-${UUID.randomUUID()}", "192.0.2.9", null)
                val started = System.nanoTime()
                val decisions = List(50) { degraded.check(request, RateLimitScope.entries.toSet()) }
                assertTrue(Duration.ofNanos(System.nanoTime() - started) < Duration.ofMillis(150), "$uri: requests never wait on the connection")
                assertEquals(2, decisions.count { it is RateLimitDecision.Allowed }, "$uri: capacity 2 still applies, in memory")
                assertTrue(decisions.last() is RateLimitDecision.Throttled)
            }
        }
    }

    @Test
    fun `junk bearer tokens are limited by network before authentication`() {
        val address = "198.51.100.${(1..254).random()}"
        fun junk() = mockMvc.get("/api/v1/rate-limit-probe/address") { header("Authorization", "Bearer not.a.jwt"); with { it.remoteAddr = address; it } }
            .andReturn().response.status
        // The test profile's decoder refuses to decode at all (it throws), standing in for an expensive signature check.
        repeat(2) { assertTrue(runCatching { junk() }.let { it.isFailure || it.getOrNull() == 401 }) }
        assertEquals(429, junk(), "the third request is refused before its token is ever decoded")
    }

    @Test
    fun `a request rejected for its account does not use up its network's allowance`() {
        // probe-order: account capacity 1, network capacity 3 on the same path.
        val address = "203.0.113.${(1..254).random()}"
        val first = newUser()
        val statuses = List(5) { statusOf("/api/v1/rate-limit-probe/order", asUser(first), address) }
        assertEquals(1, statuses.count { it != 429 })
        val neighbours = List(2) { statusOf("/api/v1/rate-limit-probe/order", asUser(newUser()), address) }
        assertTrue(neighbours.none { it == 429 }, "the four rejected requests were refunded to the shared network bucket: $neighbours")
        assertEquals(429, statusOf("/api/v1/rate-limit-probe/order", asUser(newUser()), address), "network capacity 3 now spent")
    }

    @Test
    fun `the client address is taken from the edge only when the edge secret proves it`() {
        val edgeSecret = "test-only-edge-secret-0123456789abcdef"
        fun via(clientAddress: String, secret: String?) = mockMvc.get("/api/v1/rate-limit-probe/address") {
            with { it.remoteAddr = "10.0.0.5"; it } // every request arrives from the same BFF/edge host
            header("X-Lisha-Client-Address", clientAddress)
            secret?.let { header("X-Lisha-Edge-Secret", it) }
        }.andReturn().response.status
        val a = "192.0.2.${(1..120).random()}"
        val b = "192.0.2.${(121..254).random()}"
        repeat(2) { assertEquals(401, via(a, edgeSecret)) }
        assertEquals(429, via(a, edgeSecret))
        assertEquals(401, via(b, edgeSecret), "another listener behind the same BFF has their own bucket")
        // Without the secret the header is ignored and the request counts against the sending host.
        repeat(2) { assertEquals(401, via("198.18.0.${(1..254).random()}", null)) }
        assertEquals(429, via("198.18.1.${(1..254).random()}", null), "rotating a forged address does not escape the limit")
    }

    @Test
    fun `an out-of-range IPv4 is treated as an opaque key, never looked up`() {
        assertEquals("999.1.1.1", RateLimitScope.networkOf("999.1.1.1"))
        assertEquals("1.2.3.256", RateLimitScope.networkOf("1.2.3.256"))
    }

    @Test
    fun `every production rule protects an endpoint that exists`() {
        val yaml = YamlPropertySourceLoader().load("main", ClassPathResource("application.yml"))
        val environment = StandardEnvironment().apply { yaml.forEach { propertySources.addLast(it) } }
        val production = Binder.get(environment).bind("lisha.rate-limit", RateLimitProperties::class.java).get()
        assertTrue(production.rules.size >= 8, "account, network, client and sensitive-operation rules are configured")
        assertEquals(setOf(RateLimitScope.ACCOUNT, RateLimitScope.NETWORK, RateLimitScope.CLIENT), production.rules.map { it.scope }.toSet())
        val endpoints = handlerMapping.handlerMethods.keys.flatMap { info ->
            val methods = info.methodsCondition.methods.map { it.name }.ifEmpty { listOf("GET") }
            info.patternValues.flatMap { pattern -> methods.map { it to pattern.replace(Regex("\\{[^}]+}"), "x") } }
        }
        for (rule in production.rules) for (path in rule.paths) {
            val pattern = PathPatternParser.defaultInstance.parse(path)
            assertTrue(
                endpoints.any { (method, endpoint) -> (rule.methods.isEmpty() || method in rule.methods) && pattern.matches(PathContainer.parsePath(endpoint)) },
                "rule '${rule.name}' path $path ${rule.methods} matches no endpoint",
            )
        }
    }

    private fun statusOf(path: String, auth: org.springframework.test.web.servlet.request.RequestPostProcessor? = null, address: String = "192.0.2.200"): Int =
        mockMvc.get(path) { auth?.let { with(it) }; with { it.remoteAddr = address; it } }.andReturn().response.status
}
