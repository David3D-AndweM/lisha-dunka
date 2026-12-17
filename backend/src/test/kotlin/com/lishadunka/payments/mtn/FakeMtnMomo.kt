package com.lishadunka.payments.mtn

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * In-process stand-in for the MTN MoMo Open API (collection and disbursement products), modelled on the publicly
 * described behaviour: per-product Basic-auth token endpoint, 202 on accepted requests, 409 for a reused
 * X-Reference-Id, GET status with PENDING/SUCCESSFUL/FAILED, 404 for unknown references. It is a model, not MTN:
 * the adapter must still be certified against MTN's own sandbox before go-live.
 *
 * Party ids ending in 5 are refused with 400; a [failNextWith] status makes the next product call fail.
 */
class FakeMtnMomo(private val apiUser: String, private val apiKey: String, private val subscriptionKey: String) : AutoCloseable {
    data class Txn(val amount: String, val currency: String, val externalId: String, val party: String, var status: String = "PENDING", var reason: String? = null, var ftid: String? = null,
                   var reportedAmount: String? = null)
    data class Seen(val method: String, val path: String, val headers: Map<String, String>, val body: String)

    private val json = JsonMapper.builder().build()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val collections = ConcurrentHashMap<String, Txn>()
    val transfers = ConcurrentHashMap<String, Txn>()
    val requests = CopyOnWriteArrayList<Seen>()
    val tokensIssued = AtomicInteger()
    @Volatile var failNextWith: Int? = null
    @Volatile var stallNext = false
    private val validTokens = ConcurrentHashMap.newKeySet<String>()

    val baseUrl: String get() = "http://127.0.0.1:${server.address.port}"

    init {
        server.createContext("/") { ex -> ex.use { handle(it) } }
        server.executor = java.util.concurrent.Executors.newCachedThreadPool()
        server.start()
    }

    fun complete(product: String, reference: UUID, ftid: String = "ftid-${reference.toString().take(8)}", reportedAmount: String? = null) {
        store(product).getValue(reference.toString()).apply { status = "SUCCESSFUL"; this.ftid = ftid; this.reportedAmount = reportedAmount }
    }

    fun fail(product: String, reference: UUID, reason: String) {
        store(product).getValue(reference.toString()).apply { status = "FAILED"; this.reason = reason }
    }

    /** The callback MTN would send for [reference] (unsigned JSON). */
    fun callbackBody(product: String, reference: UUID): ByteArray {
        val t = store(product).getValue(reference.toString())
        val party = if (product == "collection") "payer" else "payee"
        return json.writeValueAsBytes(
            mapOf("financialTransactionId" to t.ftid, "externalId" to t.externalId, "amount" to t.amount, "currency" to t.currency,
                party to mapOf("partyIdType" to "MSISDN", "partyId" to t.party), "status" to t.status, "reason" to t.reason),
        )
    }

    private fun store(product: String) = if (product == "collection") collections else transfers

    private fun handle(ex: HttpExchange) {
        val body = ex.requestBody.readAllBytes().decodeToString()
        val headers = ex.requestHeaders.entries.associate { it.key.lowercase() to it.value.first() }
        requests += Seen(ex.requestMethod, ex.requestURI.path, headers, body)
        if (stallNext) { stallNext = false; Thread.sleep(STALL_MS) }
        if (headers["ocp-apim-subscription-key"] != subscriptionKey) return respond(ex, 401, """{"message":"bad subscription key"}""")

        val path = ex.requestURI.path
        val tokenMatch = Regex("^/(collection|disbursement)/token/$").find(path)
        if (tokenMatch != null && ex.requestMethod == "POST") {
            val expected = "Basic " + Base64.getEncoder().encodeToString("$apiUser:$apiKey".toByteArray())
            if (headers["authorization"] != expected) return respond(ex, 401, """{"error":"login_failed"}""")
            val token = "tok-${tokensIssued.incrementAndGet()}"
            validTokens += token
            return respond(ex, 200, """{"access_token":"$token","token_type":"access_token","expires_in":3600}""")
        }
        val bearer = headers["authorization"]?.removePrefix("Bearer ")
        if (bearer == null || bearer !in validTokens) return respond(ex, 401, """{"message":"invalid token"}""")
        if (headers["x-target-environment"].isNullOrBlank()) return respond(ex, 400, """{"code":"MISSING_ENVIRONMENT"}""")
        failNextWith?.let { failNextWith = null; return respond(ex, it, """{"message":"injected"}""") }

        val submit = mapOf("/collection/v1_0/requesttopay" to ("collection" to "payer"), "/disbursement/v1_0/transfer" to ("disbursement" to "payee"))
        submit[path]?.takeIf { ex.requestMethod == "POST" }?.let { (product, partyField) ->
            val ref = headers["x-reference-id"] ?: return respond(ex, 400, """{"code":"MISSING_REFERENCE"}""")
            if (store(product).containsKey(ref)) return respond(ex, 409, """{"code":"RESOURCE_ALREADY_EXIST"}""")
            val node: JsonNode = json.readTree(body)
            val party = node.get(partyField).get("partyId").asString()
            if (party.endsWith("5")) return respond(ex, 400, """{"code":"PAYER_NOT_FOUND","message":"party not found"}""")
            store(product)[ref] = Txn(node.get("amount").asString(), node.get("currency").asString(), node.get("externalId").asString(), party)
            return respond(ex, 202, "")
        }
        val status = Regex("^/(collection)/v1_0/requesttopay/([^/]+)$|^/(disbursement)/v1_0/transfer/([^/]+)$").find(path)
        if (status != null && ex.requestMethod == "GET") {
            val product = status.groupValues[1].ifEmpty { status.groupValues[3] }
            val ref = status.groupValues[2].ifEmpty { status.groupValues[4] }
            val t = store(product)[ref] ?: return respond(ex, 404, """{"code":"RESOURCE_NOT_FOUND"}""")
            return respond(ex, 200, json.writeValueAsString(
                mapOf("amount" to (t.reportedAmount ?: t.amount), "currency" to t.currency, "externalId" to t.externalId, "status" to t.status,
                    "financialTransactionId" to t.ftid, "reason" to t.reason),
            ))
        }
        respond(ex, 404, """{"code":"NO_ROUTE"}""")
    }

    private fun respond(ex: HttpExchange, code: Int, body: String) {
        val bytes = body.toByteArray()
        ex.responseHeaders.add("Content-Type", "application/json")
        ex.sendResponseHeaders(code, if (bytes.isEmpty()) -1 else bytes.size.toLong())
        if (bytes.isNotEmpty()) ex.responseBody.write(bytes)
    }

    override fun close() = server.stop(0)

    companion object {
        const val STALL_MS = 1_500L
    }
}
