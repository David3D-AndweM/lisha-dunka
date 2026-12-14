package com.lishadunka.shared.ratelimit

import org.springframework.boot.context.properties.ConfigurationProperties
import java.net.Inet6Address
import com.lishadunka.shared.IpLiteral
import java.time.Duration

/** What a rule counts requests against (TDS §7.1: account, IP/network, client). */
enum class RateLimitScope {
    /** The authenticated account (token subject); rules with this scope skip anonymous requests. */
    ACCOUNT,

    /** The caller's network: the full IPv4 address, or the /64 prefix of an IPv6 address (one host often owns a /64). */
    NETWORK,

    /** The OAuth client the token was issued to (`azp`, else `client_id`); skipped when absent. */
    CLIENT,
    ;

    companion object {
        private const val IPV6_PREFIX_BYTES = 8

        /** Network key for an address literal; anything that is not a valid IP literal is an opaque key, never looked up. */
        fun networkOf(address: String): String {
            val parsed = IpLiteral.parse(address.substringBefore('%')) ?: return address
            if (parsed !is Inet6Address) return parsed.hostAddress // also how Java presents IPv4-mapped IPv6
            return parsed.address.copyOf(IPV6_PREFIX_BYTES).joinToString("", postfix = "::/64") { "%02x".format(it) }
        }
    }
}

data class RateLimitRule(
    val name: String,
    val scope: RateLimitScope,
    /** Path patterns (Spring PathPattern syntax) this rule covers. */
    val paths: List<String>,
    /** Paths excluded even if they match [paths], e.g. provider webhooks from the per-network API rule. */
    val exclude: List<String> = emptyList(),
    /** HTTP methods covered; empty means all. */
    val methods: Set<String> = emptySet(),
    val capacity: Long,
    val period: Duration,
) {
    init {
        require(name.matches(Regex("^[a-z0-9-]{1,40}$"))) { "rate-limit rule name must be lowercase kebab-case: '$name'" }
        require(paths.isNotEmpty()) { "rate-limit rule '$name' has no paths" }
        require(capacity in 1..1_000_000) { "rate-limit rule '$name' capacity must be 1..1000000" }
        require(period >= Duration.ofSeconds(1) && period <= Duration.ofDays(1)) { "rate-limit rule '$name' period must be 1s..1d" }
    }
}

@ConfigurationProperties("lisha.rate-limit")
data class RateLimitProperties(
    val enabled: Boolean = true,
    val redisUri: String = "redis://127.0.0.1:6379/0",
    /** Namespaces this deployment's buckets in a shared Redis. */
    val keyPrefix: String = "lisha:rl:",
    /** Per-command budget; past it the request is allowed (fail open) rather than delayed. */
    val timeout: Duration = Duration.ofMillis(250),
    val rules: List<RateLimitRule> = emptyList(),
) {
    init {
        require(rules.map { it.name }.toSet().size == rules.size) { "rate-limit rule names must be unique" }
    }
}

/** The facts about one request that rules key on. Values are hashed before they reach Redis. */
data class RateLimitRequest(val method: String, val path: String, val account: String?, val address: String, val client: String?)

/** A token taken from a bucket, so it can be given back if a later rule rejects the request. */
data class ConsumedToken(val key: ByteArray, val rule: String, val local: Boolean = false) {
    override fun equals(other: Any?) = other is ConsumedToken && key.contentEquals(other.key) && local == other.local
    override fun hashCode() = key.contentHashCode()
}

sealed interface RateLimitDecision {
    data class Allowed(val consumed: List<ConsumedToken> = emptyList()) : RateLimitDecision
    data class Throttled(val rule: String, val retryAfter: Duration) : RateLimitDecision
}
