package at.koerb.model

import kotlin.math.abs
import kotlin.math.roundToLong

/** Units after normalisation: weights in grams, volumes in millilitres, everything else in pieces. */
enum class BaseUnit(val label: String, val unitPriceBasis: String, val basisAmount: Double) {
    GRAM("g", "kg", 1000.0),
    MILLILITER("ml", "l", 1000.0),
    PIECE("Stk", "Stk", 1.0),
}

data class Quantity(val amount: Double, val unit: BaseUnit) {
    /** 3 x 0,2 l are 600 ml, not 600.0000000000001 as computed. */
    fun tidy(): Quantity = copy(amount = amount.toThousandths())

    /** Grundpreis (price per kg / l / Stk), or null if the amount is unusable. */
    fun unitPrice(price: Cents): UnitPrice? {
        if (amount <= 0.0) return null
        val perBasis = price.value * unit.basisAmount / amount
        return UnitPrice(Cents(perBasis.roundToLong()), unit.unitPriceBasis)
    }

    /** What [price] for this amount comes to for [other]'s amount (250 ml for € 0,89 -> 500 ml for € 1,78); null if not comparable. */
    fun priceFor(other: Quantity, price: Cents): Cents? {
        if (unit != other.unit || amount <= 0.0 || other.amount <= 0.0) return null
        return Cents((price.value * other.amount / amount).roundToLong())
    }

    /** 8 cans of 250 ml are a pack of 250 ml. */
    fun isPackOf(single: Quantity): Boolean {
        val count = if (unit == single.unit && single.amount > 0.0) amount / single.amount else 0.0
        return count > 1.5 && abs(count - count.roundToLong()) < 0.001
    }

    fun label(): String {
        val (value, unitLabel) = when {
            unit == BaseUnit.GRAM && amount >= 1000 -> amount / 1000 to "kg"
            unit == BaseUnit.MILLILITER && amount >= 1000 -> amount / 1000 to "l"
            else -> amount to unit.label
        }
        val rounded = value.toThousandths()
        val number = if (rounded == rounded.toLong().toDouble()) rounded.toLong().toString() else rounded.toString().replace('.', ',')
        return "$number $unitLabel"
    }
}

private fun Double.toThousandths(): Double = (this * 1000).roundToLong() / 1000.0

data class UnitPrice(val price: Cents, val basis: String) {
    fun format(): String = "${price.format()}/$basis"
}

/**
 * Parses package sizes as the Austrian shops write them: "1 l", "500 g", "6 x 0,5 l", "1,5kg",
 * "25 dag", "10 Stück", "per kg". Looks at the end of the text, so whole product names work too.
 */
object QuantityParser {
    private val units: Map<String, Pair<BaseUnit, Double>> = mapOf(
        "mg" to (BaseUnit.GRAM to 0.001),
        "g" to (BaseUnit.GRAM to 1.0),
        "gr" to (BaseUnit.GRAM to 1.0),
        "dag" to (BaseUnit.GRAM to 10.0),
        "kg" to (BaseUnit.GRAM to 1000.0),
        "ml" to (BaseUnit.MILLILITER to 1.0),
        "cl" to (BaseUnit.MILLILITER to 10.0),
        "dl" to (BaseUnit.MILLILITER to 100.0),
        "l" to (BaseUnit.MILLILITER to 1000.0),
        "lt" to (BaseUnit.MILLILITER to 1000.0),
        "liter" to (BaseUnit.MILLILITER to 1000.0),
        "stk" to (BaseUnit.PIECE to 1.0),
        "stück" to (BaseUnit.PIECE to 1.0),
        "stueck" to (BaseUnit.PIECE to 1.0),
        "pkg" to (BaseUnit.PIECE to 1.0),
        "packung" to (BaseUnit.PIECE to 1.0),
        "pa" to (BaseUnit.PIECE to 1.0),
        "beutel" to (BaseUnit.PIECE to 1.0),
        "teebeutel" to (BaseUnit.PIECE to 1.0),
        "bund" to (BaseUnit.PIECE to 1.0),
        "fl" to (BaseUnit.PIECE to 1.0),
        "portion" to (BaseUnit.PIECE to 1.0),
        "rolle" to (BaseUnit.PIECE to 1.0),
        "rollen" to (BaseUnit.PIECE to 1.0),
        "blatt" to (BaseUnit.PIECE to 1.0),
        "wg" to (BaseUnit.PIECE to 1.0),
        "wl" to (BaseUnit.PIECE to 1.0),
        "waschgang" to (BaseUnit.PIECE to 1.0),
        "waschgänge" to (BaseUnit.PIECE to 1.0),
    )

    private val unitAlternation = units.keys.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }
    private const val NUMBER = """\d+(?:[.,]\d+)?"""

    private val multipack = Regex("""($NUMBER)\s*[x×]\s*($NUMBER)\s*($unitAlternation)\.?\s*$""", RegexOption.IGNORE_CASE)
    private val single = Regex("""($NUMBER)\s*($unitAlternation)\.?\s*$""", RegexOption.IGNORE_CASE)
    private val perUnit = Regex("""(?:per|pro|je)\s+($unitAlternation)\.?\s*$""", RegexOption.IGNORE_CASE)

    fun parse(text: String): Quantity? {
        val input = text.trim()
        multipack.find(input)?.let { m ->
            val count = m.groupValues[1].toNumber() ?: return null
            val each = m.groupValues[2].toNumber() ?: return null
            // "16x 100 Blatt" are 16 rolls or packs: nobody compares prices per sheet
            if (m.groupValues[3].equals("blatt", ignoreCase = true)) return of(count, "stk")
            return of(count * each, m.groupValues[3])
        }
        single.find(input)?.let { m ->
            val amount = m.groupValues[1].toNumber() ?: return null
            return of(amount, m.groupValues[2])
        }
        perUnit.find(input)?.let { m -> return of(1.0, m.groupValues[1]) }
        return null
    }

    /** Builds a quantity from an amount and a raw unit string as delivered by an API ("kg", "Stk", ...). dm rounds a lipstick to "0 kg". */
    fun of(amount: Double, rawUnit: String): Quantity? {
        val (unit, factor) = units[rawUnit.trim().trimEnd('.').lowercase()] ?: return null
        return Quantity(amount * factor, unit).tidy().takeIf { it.amount > 0.0 }
    }

    private fun String.toNumber(): Double? = replace(',', '.').toDoubleOrNull()
}
