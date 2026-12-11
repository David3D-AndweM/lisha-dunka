package com.lishadunka.shared

import java.util.Currency

/**
 * ISO 4217 currency code. Validated against the JDK currency registry so that
 * the minor-unit exponent is authoritative rather than guessed.
 */
@JvmInline
value class CurrencyCode private constructor(val code: String) {
    val minorUnitDigits: Int get() = Currency.getInstance(code).defaultFractionDigits

    override fun toString(): String = code

    companion object {
        fun of(code: String): CurrencyCode {
            val normalized = code.trim().uppercase()
            require(normalized.length == 3) { "Currency code must be 3 letters: '$code'" }
            val currency = runCatching { Currency.getInstance(normalized) }.getOrNull()
                ?: throw IllegalArgumentException("Unknown ISO 4217 currency: '$code'")
            require(currency.defaultFractionDigits >= 0) { "Currency $normalized has no minor unit definition" }
            return CurrencyCode(normalized)
        }
    }
}

/**
 * A posted monetary amount in integer minor units (e.g. ngwee for ZMW).
 * Binary floating point is never used for money (TDS §6.1).
 */
data class Money(val amountMinor: Long, val currency: CurrencyCode) : Comparable<Money> {

    operator fun plus(other: Money): Money {
        requireSameCurrency(other)
        return Money(Math.addExact(amountMinor, other.amountMinor), currency)
    }

    operator fun minus(other: Money): Money {
        requireSameCurrency(other)
        return Money(Math.subtractExact(amountMinor, other.amountMinor), currency)
    }

    override fun compareTo(other: Money): Int {
        requireSameCurrency(other)
        return amountMinor.compareTo(other.amountMinor)
    }

    val isPositive: Boolean get() = amountMinor > 0

    private fun requireSameCurrency(other: Money) =
        require(currency == other.currency) { "Currency mismatch: $currency vs ${other.currency}" }

    companion object {
        fun zero(currency: CurrencyCode) = Money(0, currency)
    }
}
