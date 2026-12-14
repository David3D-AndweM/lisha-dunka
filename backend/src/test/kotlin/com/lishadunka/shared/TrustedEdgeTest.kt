package com.lishadunka.shared

import org.springframework.mock.web.MockHttpServletRequest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** TDS §7.1: client-reported territory (and address) is untrusted; only the edge or the BFF, proven by a shared secret, may assert it. */
class TrustedEdgeTest {
    private val secret = "edge-secret-for-tests-0123456789abcdef"
    private val edge = TrustedEdge(EdgeProperties(secret = secret))

    private fun request(country: String? = null, address: String? = null, presented: String?) = MockHttpServletRequest().apply {
        remoteAddr = "10.0.0.9"
        country?.let { addHeader("X-Lisha-Viewer-Country", it) }
        address?.let { addHeader("X-Lisha-Client-Address", it) }
        presented?.let { addHeader("X-Lisha-Edge-Secret", it) }
    }

    @Test
    fun `the edge's territory is honoured and normalised`() {
        assertEquals("ZM", edge.territoryOf(request(country = " zm ", presented = secret)))
    }

    @Test
    fun `a territory without the edge secret is ignored`() {
        assertNull(edge.territoryOf(request(country = "ZM", presented = null)), "missing secret")
        assertNull(edge.territoryOf(request(country = "ZM", presented = secret.dropLast(1) + "x")), "wrong secret")
        assertNull(edge.territoryOf(request(country = "ZM", presented = secret + "x")), "longer secret")
        assertNull(edge.territoryOf(request(country = "ZM", presented = "")), "empty secret")
    }

    @Test
    fun `a malformed territory is ignored even from the edge`() {
        for (bad in listOf("ZMB", "Z", "1M", "", "ZM,NA")) assertNull(edge.territoryOf(request(country = bad, presented = secret)), bad)
        assertNull(edge.territoryOf(request(presented = secret)))
    }

    @Test
    fun `the client address is the edge's assertion when proven, otherwise the connecting host`() {
        assertEquals("192.0.2.7", edge.clientAddressOf(request(address = "192.0.2.7", presented = secret)))
        assertEquals("2001:db8::1", edge.clientAddressOf(request(address = " 2001:db8::1 ", presented = secret)))
        assertEquals("10.0.0.9", edge.clientAddressOf(request(address = "192.0.2.7", presented = null)), "forged without the secret")
        for (bad in listOf("192.0.2.7, 10.0.0.1", "example.com", "999.1.1.1", "", "1.2.3")) {
            assertEquals("10.0.0.9", edge.clientAddressOf(request(address = bad, presented = secret)), "not an IP literal: '$bad'")
        }
    }

    @Test
    fun `only strict IP literals parse, and nothing that could reach a name resolver`() {
        for (good in listOf("192.0.2.7", "0.0.0.0", "2001:db8::1", "::1", "::ffff:192.0.2.7")) assertTrue(IpLiteral.parse(good) != null, good)
        // ".:" passed the old character check, and the JDK hands strings not starting with a hex digit or ':' to the resolver.
        for (bad in listOf(".:", "..:", ".1:2", "010.1.1.1", "1.02.3.4", "256.1.1.1", "1:2:3:4:5:6:7:8:9", "fe80::1%eth0", "example.com")) {
            assertNull(IpLiteral.parse(bad), bad)
        }
    }

    @Test
    fun `a short edge secret is refused at startup`() {
        assertFailsWith<IllegalArgumentException> { EdgeProperties(secret = "too-short") }
        assertFailsWith<IllegalArgumentException> { EdgeProperties(secret = secret, previousSecret = "too-short") }
        assertFailsWith<IllegalArgumentException> { EdgeProperties(secret = secret, previousSecret = secret) }
    }

    @Test
    fun `secrets must be printable ASCII without whitespace, matching what the web server and HTTP headers carry`() {
        for (bad in listOf(" $secret", "$secret ", "edge secret with spaces 0123456789ab", "edge-secret-ünïcödé-0123456789abcdef")) {
            assertFailsWith<IllegalArgumentException>(bad) { EdgeProperties(secret = bad) }
            assertFailsWith<IllegalArgumentException>(bad) { EdgeProperties(secret = secret, previousSecret = bad) }
        }
    }

    @Test
    fun `the properties never print their secrets`() {
        val text = EdgeProperties(secret = secret, previousSecret = "previous-edge-secret-for-tests-0123456").toString()
        assertTrue(secret !in text && "previous-edge-secret" !in text, text)
    }

    @Test
    fun `during a rotation the previous secret is also accepted, and only then`() {
        val previous = "previous-edge-secret-for-tests-0123456"
        val rotating = TrustedEdge(EdgeProperties(secret = secret, previousSecret = previous))
        assertEquals("ZM", rotating.territoryOf(request(country = "ZM", presented = previous)))
        assertEquals("ZM", rotating.territoryOf(request(country = "ZM", presented = secret)))
        assertEquals("192.0.2.7", rotating.clientAddressOf(request(address = "192.0.2.7", presented = previous)))
        assertNull(rotating.territoryOf(request(country = "ZM", presented = previous + "x")))
        assertNull(edge.territoryOf(request(country = "ZM", presented = previous)), "not rotating")
        val blank = TrustedEdge(EdgeProperties(secret = secret, previousSecret = ""))
        assertNull(blank.territoryOf(request(country = "ZM", presented = "")), "an empty previous secret must never match")
    }
}
