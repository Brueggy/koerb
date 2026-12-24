package at.koerb.receipt

import at.koerb.model.Cents
import kotlinx.datetime.LocalDate

/**
 * The code that Austrian law (RKSV, Anlage) has tills print on receipts, usually as a QR code:
 * `_R1-AT3_<till>_<receipt number>_2024-04-24T15:56:43_3,49_6,95_0,00_0,00_0,00_<turnover>_<certificate>_…`, with one
 * amount per tax rate (20 %, 10 %, 13 %, 0 %, and "besonders": 19 % and, since July 2026, 4,9 %).
 * It has no products and doesn't name the shop, but it gives date and total without any misread digit.
 */
data class RksvCode(
    val date: LocalDate,
    val total: Cents,
    /** Till and receipt number: tells whether the same receipt was read before. */
    val receiptId: String,
) {
    companion object {
        private val start = Regex("""^_?R\d+-[A-Z]{2}\d+$""")
        private val time = Regex("""^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}$""")
        private val amount = Regex("""^-?\d+,\d{2}$""")
        private const val AMOUNTS = 5

        fun parse(text: String): RksvCode? {
            val parts = text.trim().trimStart('_').split('_')
            if (!start.matches(parts.first())) return null
            val at = parts.indexOfFirst(time::matches)
            val amounts = if (at < 0) emptyList() else parts.drop(at + 1).take(AMOUNTS)
            if (amounts.size < AMOUNTS || !amounts.all(amount::matches)) return null
            val date = runCatching { LocalDate.parse(parts[at].substringBefore('T')) }.getOrNull() ?: return null
            return RksvCode(date, Cents(amounts.sumOf { it.replace(",", "").toLong() }), parts.subList(1, at).joinToString("_"))
        }
    }
}
