package at.koerb.model

import kotlin.jvm.JvmInline
import kotlin.math.abs
import kotlin.math.roundToLong

/** Euro amount in cents. Prices are never stored as floating point. */
@JvmInline
value class Cents(val value: Long) : Comparable<Cents> {
    override fun compareTo(other: Cents): Int = value.compareTo(other.value)
    operator fun plus(other: Cents) = Cents(value + other.value)
    operator fun minus(other: Cents) = Cents(value - other.value)

    /** Austrian notation: "€ 1.234,56". */
    fun format(): String {
        val sign = if (value < 0) "-" else ""
        val absolute = abs(value)
        val euros = (absolute / 100).toString().reversed().chunked(3).joinToString(".").reversed()
        val cents = (absolute % 100).toString().padStart(2, '0')
        return "$sign€ $euros,$cents"
    }

    override fun toString(): String = format()

    companion object {
        fun ofEuros(euros: Double): Cents = Cents((euros * 100).roundToLong())

        /** Parses "1,99", "1.99", "€ 1,99", "1.234,56". Returns null if no number is found. */
        fun parseEuros(text: String): Cents? {
            val cleaned = text.replace("€", "").replace("EUR", "").trim()
            val match = Regex("""-?\d[\d.,]*""").find(cleaned)?.value ?: return null
            val normalized = when {
                // "1.234,56" -> thousands '.' and decimal ','
                match.contains(',') -> match.replace(".", "").replace(',', '.')
                // "1.99" -> decimal '.'
                else -> match
            }
            return normalized.toDoubleOrNull()?.let(::ofEuros)
        }
    }
}
