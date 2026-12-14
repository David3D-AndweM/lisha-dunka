package com.lishadunka.shared

import jakarta.servlet.http.HttpServletRequest
import org.slf4j.LoggerFactory
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.stereotype.Component
import java.net.Inet6Address
import java.net.InetAddress
import java.security.MessageDigest

/**
 * The trusted edge (CDN/WAF) and the web BFF assert facts about the viewer: their country and their address. They
 * prove it with [secretHeader], a shared secret the edge adds as an origin header and clients never see. The edge
 * must also strip all three headers from what clients send.
 */
@ConfigurationProperties("lisha.edge")
data class EdgeProperties(
    val territoryHeader: String = "X-Lisha-Viewer-Country",
    val clientAddressHeader: String = "X-Lisha-Client-Address",
    val secretHeader: String = "X-Lisha-Edge-Secret",
    val secret: String,
    /** Also accepted (never sent) while the secret is rotated. Blank means no rotation is in progress. */
    val previousSecret: String? = null,
) {
    init {
        check("lisha.edge.secret", secret)
        if (!previousSecret.isNullOrBlank()) {
            check("lisha.edge.previous-secret", previousSecret)
            require(previousSecret != secret) { "lisha.edge.previous-secret must differ from lisha.edge.secret" }
        }
    }

    /** Never prints the secrets: a careless log line or exception message must not leak them. */
    override fun toString() =
        "EdgeProperties(territoryHeader=$territoryHeader, clientAddressHeader=$clientAddressHeader, " +
            "secretHeader=$secretHeader, secret=[redacted], rotating=${!previousSecret.isNullOrBlank()})"

    private companion object {
        const val MIN_SECRET_BYTES = 32

        // Header values travel as ASCII and HTTP servers strip surrounding whitespace, so anything else could never
        // match. The web server applies the same rule.
        val PRINTABLE_ASCII = Regex("^[\\x21-\\x7E]+$")

        fun check(name: String, value: String) {
            require(value.length >= MIN_SECRET_BYTES) { "$name must be at least $MIN_SECRET_BYTES characters" }
            require(PRINTABLE_ASCII.matches(value)) { "$name must be printable ASCII with no whitespace" }
        }
    }
}

/** TDS §7.1: client-reported territory is untrusted. Edge assertions count only when the edge secret proves them. */
@Component
class TrustedEdge(private val edge: EdgeProperties) {
    init {
        if (!edge.previousSecret.isNullOrBlank()) {
            LoggerFactory.getLogger(TrustedEdge::class.java)
                .warn("Edge secret rotation in progress: the previous secret is still accepted. Unset LISHA_EDGE_SECRET_PREVIOUS once the edge sends the new one.")
        }
    }

    private val accepted = listOfNotNull(edge.secret, edge.previousSecret?.takeIf(String::isNotBlank)).map(String::toByteArray)

    /** Compares against every accepted secret (no short-circuit), each in constant time for equal lengths. */
    private fun isFromEdge(request: HttpServletRequest): Boolean {
        val presented = request.getHeader(edge.secretHeader)?.toByteArray() ?: return false
        return accepted.map { MessageDigest.isEqual(presented, it) }.any { it }
    }

    /** The viewer's ISO 3166-1 alpha-2 country, or null when it is absent, malformed or not asserted by the edge. */
    fun territoryOf(request: HttpServletRequest): String? {
        if (!isFromEdge(request)) return null
        return request.getHeader(edge.territoryHeader)?.trim()?.uppercase()?.takeIf(TERRITORY::matches)
    }

    /** The viewer's IP address as asserted by the edge; otherwise the connecting host. Never resolves names. */
    fun clientAddressOf(request: HttpServletRequest): String {
        if (!isFromEdge(request)) return request.remoteAddr
        val asserted = request.getHeader(edge.clientAddressHeader)?.trim() ?: return request.remoteAddr
        return IpLiteral.parse(asserted)?.let { asserted } ?: request.remoteAddr
    }

    private companion object {
        val TERRITORY = Regex("^[A-Z]{2}$")
    }
}

/** Strict IP literal parsing that can never trigger a DNS lookup. */
object IpLiteral {
    // Octets without leading zeros: "010" is octal to some parsers and decimal to others.
    private val IPV4 = Regex("^(0|[1-9]\\d{0,2})\\.(0|[1-9]\\d{0,2})\\.(0|[1-9]\\d{0,2})\\.(0|[1-9]\\d{0,2})$")
    // The JDK parses a string as a literal (never resolving it) only if it starts with a hex digit or ':'.
    private val IPV6_CHARS = Regex("^[0-9A-Fa-f:][0-9A-Fa-f:.]{1,44}$")

    fun parse(text: String): InetAddress? {
        IPV4.matchEntire(text)?.let { match ->
            val octets = match.groupValues.drop(1).map(String::toInt)
            if (octets.any { it > MAX_OCTET }) return null
            return InetAddress.getByAddress(ByteArray(4) { octets[it].toByte() })
        }
        // A string containing ':' is parsed by the JDK as an IPv6 literal and is never looked up.
        if (!text.contains(':') || !IPV6_CHARS.matches(text)) return null
        return runCatching { InetAddress.getByName(text) }.getOrNull()?.takeIf { it is Inet6Address || it.address.size == 4 }
    }

    private const val MAX_OCTET = 255
}
