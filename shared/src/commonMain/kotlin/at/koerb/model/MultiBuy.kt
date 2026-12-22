package at.koerb.model

/**
 * A multi-buy deal: with [quantity] items, each costs [pricePerItem] (1+1 gratis = 2 items at half price).
 * Read from the offer's promotion text, which every adapter writes in one of these forms:
 * "ab 2 Stk je € 2,49" (BILLA, PENNY, MPREIS, SPAR's "Mengenvorteil ab 2 Stk. je € 3,99"), "1+1 gratis",
 * "2+1", "2+2", "2 um € 3,00" / "3 für 5,00 €".
 */
data class MultiBuy(
    val quantity: Int,
    val pricePerItem: Cents,
    /** What a full set costs when only full sets get the deal (1+1, 2 um € 3); null when every item from [quantity] on does. */
    val setPrice: Cents? = null,
) {
    /** What [count] items cost at the till, [price] being the single price. */
    fun total(count: Int, price: Cents): Cents = when {
        setPrice != null -> Cents(count / quantity * setPrice.value + count % quantity * price.value)
        count >= quantity -> Cents(count * pricePerItem.value)
        else -> Cents(count * price.value)
    }

    /** "2 Stk. je € 1,25" */
    fun label(): String = "$quantity Stk. je ${pricePerItem.format()}"

    companion object {
        private val fromN = Regex("""ab\s*(\d+)\s*(?:stk|stück|st)\.?\s*je\s*(€\s*\d+[,.]\d{2}|\d+[,.]\d{2}\s*€)""", RegexOption.IGNORE_CASE)
        private val plus = Regex("""(?<![\d,.])(\d)\s*\+\s*(\d)(?![\d,.])""")
        private val bundle = Regex("""(?<![\d,.])(\d+)\s*(?:stk\.?\s*)?(?:um|für)\s*(€\s*\d+[,.]\d{2}|\d+[,.]\d{2}\s*€?)""", RegexOption.IGNORE_CASE)

        fun parse(promoText: String?, price: Cents): MultiBuy? {
            val text = promoText ?: return null
            fromN.find(text)?.let { m ->
                val n = m.groupValues[1].toInt()
                val each = Cents.parseEuros(m.groupValues[2])
                if (n >= 2 && each != null && each < price) return MultiBuy(n, each)
            }
            plus.find(text)?.let { m ->
                val pay = m.groupValues[1].toInt()
                val free = m.groupValues[2].toInt()
                if (pay >= 1 && free >= 1) {
                    val n = pay + free
                    return MultiBuy(n, Cents((price.value * pay + n / 2) / n), setPrice = Cents(price.value * pay))
                }
            }
            bundle.find(text)?.let { m ->
                val n = m.groupValues[1].toInt()
                val total = Cents.parseEuros(m.groupValues[2])
                if (n >= 2 && total != null) {
                    val each = Cents((total.value + n / 2) / n)
                    if (each < price) return MultiBuy(n, each, setPrice = total)
                }
            }
            return null
        }
    }
}
