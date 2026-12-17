package com.lishadunka.payments

import org.yaml.snakeyaml.Yaml
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

/** The shipped (production) configuration carries the owner's money and timing decisions (ADR 0003). */
class PayoutPolicyConfigTest {
    @Suppress("UNCHECKED_CAST")
    private fun section(vararg path: String): Map<String, Any?> {
        var node: Map<String, Any?> = Files.newInputStream(Path.of("src/main/resources/application.yml")).use { Yaml().load(it) }
        path.forEach { node = node[it] as Map<String, Any?> }
        return node
    }

    @Test
    fun `payouts are enabled in ZMW only, with a K50 minimum`() {
        assertEquals(mapOf("ZMW" to 5_000), section("lisha", "payments")["payout-minimums"])
    }

    @Test
    fun `a buyer gets enough time to approve a mobile-money payment before the hold lapses`() {
        // A late payment is honoured (ADR 0003), but a refund is a poor substitute for tickets, so the window must be
        // long enough that a slow wallet approval normally lands inside it.
        val ticketing = section("lisha", "ticketing")
        assertEquals("PT30M", ticketing["payment-window"])
        assertEquals("PT10M", ticketing["reservation-ttl"], "browsing holds stay short; only paying extends them")
    }
}
