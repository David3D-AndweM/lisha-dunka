package com.lishadunka.payments

import com.lishadunka.payments.mtn.MtnMomoProperties
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class PaymentsConfigTest {
    private val key = Base64.getEncoder().encodeToString(ByteArray(32))
    private val mtn = MtnMomoProperties(
        enabled = true, baseUrl = "https://momo.example.test", targetEnvironment = "mtnzambia",
        callbackUrl = "https://api.example.test/api/v1/webhooks/mtn",
        collection = MtnMomoProperties.Product("s", "u", "k"), disbursement = MtnMomoProperties.Product("s", "u", "k"),
    )

    @Test
    fun `MTN is offered only when enabled`() {
        val config = PaymentsConfig()
        assertNull(config.paymentProviders(PaymentsProperties(destinationKey = key)).find("mtn"))
        assertNotNull(config.paymentProviders(PaymentsProperties(destinationKey = key, mtn = mtn)).find("mtn"))
        assertNull(config.paymentProviders(PaymentsProperties(destinationKey = key, mtn = mtn.copy(enabled = false))).find("mtn"))
    }

    @Test
    fun `an enabled but incomplete MTN configuration stops startup instead of failing payments later`() {
        assertFailsWith<IllegalArgumentException> {
            PaymentsConfig().paymentProviders(PaymentsProperties(destinationKey = key, mtn = mtn.copy(collection = MtnMomoProperties.Product())))
        }
        assertFailsWith<IllegalArgumentException> {
            PaymentsConfig().paymentProviders(PaymentsProperties(destinationKey = key, mtn = mtn.copy(baseUrl = "http://momo.example.test", targetEnvironment = "sandbox")))
        }
    }
}
