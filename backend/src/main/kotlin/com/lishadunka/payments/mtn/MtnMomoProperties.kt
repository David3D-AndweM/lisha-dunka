package com.lishadunka.payments.mtn

import java.net.URI
import java.time.Duration

/** `lisha.payments.mtn`. Credentials come from the secret manager; nothing here has a usable default. */
data class MtnMomoProperties(
    val enabled: Boolean = false,
    /** MTN's API base URL for the environment (sandbox or the country's production URL from MTN). */
    val baseUrl: String = "",
    /** `sandbox`, or the production target environment MTN assigns (e.g. `mtnzambia`). */
    val targetEnvironment: String = "",
    /** Our public callback endpoint: https://<api host>/api/v1/webhooks/mtn */
    val callbackUrl: String = "",
    val connectTimeout: Duration = Duration.ofSeconds(5),
    /** A response slower than this is an unknown outcome, resolved by status query. */
    val readTimeout: Duration = Duration.ofSeconds(20),
    val collection: Product = Product(),
    val disbursement: Product = Product(),
) {
    data class Product(val subscriptionKey: String = "", val apiUser: String = "", val apiKey: String = "") {
        override fun toString() = "Product(apiUser=$apiUser, subscriptionKey=***, apiKey=***)"
    }

    /** [allowPlainHttpForTests] is passed only by tests against a loopback fake; it is not a configuration property. */
    fun check(allowPlainHttpForTests: Boolean = false) {
        require(targetEnvironment.isNotBlank()) { "lisha.payments.mtn.target-environment is required" }
        val base = URI.create(baseUrl)
        val insecureOk = allowPlainHttpForTests && targetEnvironment == "sandbox" && base.host == "127.0.0.1"
        require(base.scheme == "https" || (insecureOk && base.scheme == "http")) { "lisha.payments.mtn.base-url must be https" }
        require(URI.create(callbackUrl).scheme == "https") { "lisha.payments.mtn.callback-url must be https" }
        listOf("collection" to collection, "disbursement" to disbursement).forEach { (name, p) ->
            require(p.subscriptionKey.isNotBlank() && p.apiUser.isNotBlank() && p.apiKey.isNotBlank()) {
                "lisha.payments.mtn.$name needs subscription-key, api-user and api-key"
            }
        }
        require(!readTimeout.isNegative && !readTimeout.isZero) { "lisha.payments.mtn.read-timeout must be positive" }
    }
}
