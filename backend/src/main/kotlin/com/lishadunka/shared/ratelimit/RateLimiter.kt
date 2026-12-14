package com.lishadunka.shared.ratelimit

import com.lishadunka.shared.Hashing
import io.github.bucket4j.Bucket
import io.github.bucket4j.BucketConfiguration
import io.github.bucket4j.ConsumptionProbe
import io.github.bucket4j.distributed.ExpirationAfterWriteStrategy
import io.github.bucket4j.distributed.proxy.ProxyManager
import io.github.bucket4j.redis.lettuce.Bucket4jLettuce
import io.lettuce.core.ClientOptions
import io.lettuce.core.RedisClient
import io.lettuce.core.RedisURI
import io.lettuce.core.SocketOptions
import io.lettuce.core.TimeoutOptions
import io.lettuce.core.api.StatefulRedisConnection
import io.lettuce.core.codec.ByteArrayCodec
import org.slf4j.LoggerFactory
import org.springframework.http.server.PathContainer
import org.springframework.stereotype.Component
import org.springframework.web.util.pattern.PathPattern
import org.springframework.web.util.pattern.PathPatternParser
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Token buckets in Redis (TDS: Redis holds ephemeral, non-authoritative state). Rules are evaluated in configuration
 * order and the first rejection stops evaluation, so a rejected request does not drain later (shared) buckets.
 *
 * Redis must never slow or stop the API: request threads take no locks and never wait for a connection. While Redis
 * is unreachable (connections open asynchronously, retried every [RECONNECT_INTERVAL]) or a command fails, the same
 * rules are enforced with in-memory buckets on this instance, so limits on money paths never simply disappear; they
 * are only per instance until Redis is back. Outages are logged at most once per [RECONNECT_INTERVAL].
 */
@Component
class RateLimiter(private val properties: RateLimitProperties) : AutoCloseable {
    private val log = LoggerFactory.getLogger(javaClass)
    private val rules = properties.rules.map(::CompiledRule)
    private val rulesByName = rules.associateBy { it.rule.name }
    private val uri: RedisURI = RedisURI.create(properties.redisUri).apply { setTimeout(properties.timeout) }
    private val client: RedisClient = RedisClient.create().apply {
        options = ClientOptions.builder()
            .socketOptions(SocketOptions.builder().connectTimeout(properties.timeout).build())
            .timeoutOptions(TimeoutOptions.enabled(properties.timeout))
            // While disconnected, fail commands at once instead of queueing them until they time out.
            .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
            .build()
    }

    private val local = LocalBuckets()
    private val connecting = AtomicBoolean(false)
    private val nextConnectAttempt = AtomicLong(System.nanoTime())
    private val lastOutageLog = AtomicLong(System.nanoTime() - RECONNECT_INTERVAL.toNanos())
    @Volatile private var connection: StatefulRedisConnection<ByteArray, ByteArray>? = null
    @Volatile private var buckets: ProxyManager<ByteArray>? = null

    init {
        if (!properties.enabled) log.error("Rate limiting is DISABLED (lisha.rate-limit.enabled=false); never run production like this")
        // One bounded attempt on the startup thread so limits apply from the first request; background retries after.
        if (properties.enabled) {
            try {
                attach(client.connect(ByteArrayCodec.INSTANCE, uri))
            } catch (ex: Exception) {
                logOutage(ex)
                nextConnectAttempt.set(System.nanoTime() + RECONNECT_INTERVAL.toNanos())
            }
        }
    }

    /** Checks the rules with the given [scopes] that match [request]; tokens taken are returned in [RateLimitDecision.Allowed]. */
    fun check(request: RateLimitRequest, scopes: Set<RateLimitScope>): RateLimitDecision {
        if (!properties.enabled) return RateLimitDecision.Allowed()
        val path = PathContainer.parsePath(request.path)
        val applicable = rules.filter { it.rule.scope in scopes }.mapNotNull { rule -> rule.subjectOf(request, path)?.let { rule to it } }
        if (applicable.isEmpty()) return RateLimitDecision.Allowed()
        val redis = redisBuckets()
        val consumed = mutableListOf<ConsumedToken>()
        for ((rule, subject) in applicable) {
            val key = rule.keyFor(subject)
            val probe = redis?.let { store ->
                try {
                    store.getProxy(key) { rule.configuration }.tryConsumeAndReturnRemaining(1)
                } catch (ex: Exception) {
                    logOutage(ex)
                    null
                }
            }
            val token = ConsumedToken(key, rule.rule.name, local = probe == null)
            val result = probe ?: local.consume(token, rule.rule)
            if (!result.isConsumed) {
                refund(consumed)
                return RateLimitDecision.Throttled(rule.rule.name, Duration.ofNanos(result.nanosToWaitForRefill))
            }
            consumed += token
        }
        return RateLimitDecision.Allowed(consumed)
    }

    /** Gives back tokens taken for a request that a later check rejected. Best effort. */
    fun refund(tokens: List<ConsumedToken>) {
        for (token in tokens) {
            val rule = rulesByName[token.rule] ?: continue
            if (token.local) {
                local.refund(token)
                continue
            }
            val store = buckets ?: return
            try {
                store.getProxy(token.key) { rule.configuration }.addTokens(1)
            } catch (ex: Exception) {
                logOutage(ex)
                return
            }
        }
    }

    /** The Redis store if connected; otherwise null, after starting a reconnect if one is due. */
    private fun redisBuckets(): ProxyManager<ByteArray>? {
        val open = connection
        if (open != null && !open.isOpen) { // closed for good (Lettuce stops reconnecting): replace it
            connection = null
            buckets = null
        }
        return buckets ?: null.also { connectInBackground() }
    }

    private fun connectInBackground() {
        val now = System.nanoTime()
        if (now - nextConnectAttempt.get() < 0 || !connecting.compareAndSet(false, true)) return
        nextConnectAttempt.set(now + RECONNECT_INTERVAL.toNanos())
        val pending = try {
            client.connectAsync(ByteArrayCodec.INSTANCE, uri)
        } catch (ex: Exception) { // e.g. a client setup error: never let it reach the request
            logOutage(ex)
            connecting.set(false)
            return
        }
        pending.whenComplete { opened, error ->
            try {
                if (error != null) {
                    logOutage(error)
                } else {
                    attach(opened)
                }
            } finally {
                connecting.set(false)
            }
        }
    }

    private fun attach(opened: StatefulRedisConnection<ByteArray, ByteArray>) {
        connection = opened
        buckets = Bucket4jLettuce.casBasedBuilder(opened)
            .expirationAfterWrite(ExpirationAfterWriteStrategy.basedOnTimeForRefillingBucketUpToMax(Duration.ofSeconds(10)))
            .requestTimeout(properties.timeout)
            .build()
        log.info("Rate limiting connected to Redis")
    }

    private fun logOutage(error: Throwable) {
        val now = System.nanoTime()
        val last = lastOutageLog.get()
        if (now - last >= RECONNECT_INTERVAL.toNanos() && lastOutageLog.compareAndSet(last, now)) {
            log.error("Rate limiting unavailable, allowing requests: {}", error.toString())
        }
    }

    override fun close() {
        connection?.close()
        client.shutdown(Duration.ZERO, Duration.ofSeconds(2))
    }

    private inner class CompiledRule(val rule: RateLimitRule) {
        private val includes: List<PathPattern> = rule.paths.map(PathPatternParser.defaultInstance::parse)
        private val excludes: List<PathPattern> = rule.exclude.map(PathPatternParser.defaultInstance::parse)
        private val methods = rule.methods.map(String::uppercase).toSet()
        val configuration: BucketConfiguration = BucketConfiguration.builder()
            .addLimit { it.capacity(rule.capacity).refillGreedy(rule.capacity, rule.period) }
            .build()

        /** Changing a rule's numbers starts fresh buckets instead of reusing ones built for the old numbers. */
        private val version = "${rule.capacity}/${rule.period.seconds}"

        fun subjectOf(request: RateLimitRequest, path: PathContainer): String? {
            if (methods.isNotEmpty() && request.method.uppercase() !in methods) return null
            if (includes.none { it.matches(path) } || excludes.any { it.matches(path) }) return null
            return when (rule.scope) {
                RateLimitScope.ACCOUNT -> request.account
                RateLimitScope.NETWORK -> RateLimitScope.networkOf(request.address)
                RateLimitScope.CLIENT -> request.client
            }?.takeIf { it.isNotBlank() }
        }

        fun keyFor(subject: String): ByteArray =
            "${properties.keyPrefix}${rule.name}:$version:${Hashing.sha256Hex(subject).take(KEY_HASH_CHARS)}".toByteArray()
    }

    private companion object {
        val RECONNECT_INTERVAL: Duration = Duration.ofSeconds(5)
        const val KEY_HASH_CHARS = 32
    }
}

/**
 * In-memory buckets used while Redis is unavailable. Capped: past [MAX_ENTRIES] the map is cleared, so an outage
 * under heavy, varied traffic cannot exhaust memory (limits restart, which is the safe direction for memory).
 */
private class LocalBuckets {
    private val buckets = ConcurrentHashMap<String, Bucket>()

    fun consume(token: ConsumedToken, rule: RateLimitRule): ConsumptionProbe {
        if (buckets.size >= MAX_ENTRIES) buckets.clear()
        val bucket = buckets.computeIfAbsent(String(token.key)) {
            Bucket.builder().addLimit { it.capacity(rule.capacity).refillGreedy(rule.capacity, rule.period) }.build()
        }
        return bucket.tryConsumeAndReturnRemaining(1)
    }

    fun refund(token: ConsumedToken) {
        buckets[String(token.key)]?.addTokens(1)
    }

    private companion object {
        const val MAX_ENTRIES = 100_000
    }
}
