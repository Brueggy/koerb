package at.koerb.model

/**
 * A multi-buy deal: with [quantity] items, each costs [pricePerItem] (1+1 gratis = 2 items at half price).
 * Read from the offer's promotion text, which every adapter writes in one of these forms:
 * "ab 2 Stk je € 2,49" (BILLA, PENNY, MPREIS, SPAR's "Mengenvorteil ab 2 Stk. je € 3,99"), "1+1 gratis",
 * "2+1", "2+2", "2 um € 3,00" / "3 für 5,00 €". A deal that needs the shop's card or app isn't one.
 */
data class MultiBuy(
    val quantity: Int,
    val pricePerItem: Cents,
    /** What a full set costs when only full sets get the deal (1+1, 2 um € 3); null when every item from [quantity] on does. */
    val setPrice: Cents? = null,
    /** The shop only says what each costs from [quantity] on (PENNY: "ab 24 Stk je € 0,24"), so fewer can't be bought at a known price. */
    val singlePriceUnknown: Boolean = false,
) {
    /**
     * What [count] items cost at the till, [price] being the single price. If that isn't known, as many as it takes to
     * get a known price.
     */
    fun total(count: Int, price: Cents): Cents = when {
        singlePriceUnknown && setPrice != null -> Cents((count + quantity - 1) / quantity * setPrice.value)
        singlePriceUnknown -> Cents(maxOf(count, quantity) * pricePerItem.value)
        setPrice != null -> Cents(count / quantity * setPrice.value + count % quantity * price.value)
        count >= quantity -> Cents(count * pricePerItem.value)
        else -> Cents(count * price.value)
    }

    /** "2 Stk. je € 1,25" */
    fun label(): String = "$quantity Stk. je ${pricePerItem.format()}"

    companion object {
        const val ONLY_WITH_APP = "nur mit Lidl Plus"
        private val fromN = Regex("""ab\s*(\d+)\s*(?:stk|stück|st)\.?\s*je\s*(€\s*\d+[,.]\d{2}|\d+[,.]\d{2}\s*€)""", RegexOption.IGNORE_CASE)
        private val plus = Regex("""(?<![\d,.])(\d{1,2})\s*\+\s*(\d{1,2})(?![\d,.])""")
        private val bundle = Regex("""(?<![\d,.])(\d+)\s*(?:stk\.?\s*)?(?:um|für)\s*(€\s*\d+[,.]\d{2}|\d+[,.]\d{2}\s*€?)""", RegexOption.IGNORE_CASE)

        fun parse(promoText: String?, price: Cents): MultiBuy? {
            val text = promoText?.takeUnless { ONLY_WITH_APP in it } ?: return null
            val from = fromN.find(text)?.let { m -> Cents.parseEuros(m.groupValues[2])?.let { m.groupValues[1].toInt() to it } }
                ?.takeIf { (n, each) -> n >= 2 && each <= price }
            plus.find(text)?.let { m ->
                val pay = m.groupValues[1].toInt()
                val free = m.groupValues[2].toInt()
                if (pay >= 1 && free >= 1) {
                    val n = pay + free
                    // SPAR: "2 + 1 GRATIS - ab 3 Stk. je € 1,66", where the price each may be lower still
                    val each = from?.takeIf { it.first == n }?.second
                    if (each != null && each.value * n < price.value * pay - n) return MultiBuy(n, each, setPrice = Cents(each.value * n))
                    return MultiBuy(n, Cents((price.value * pay + n / 2) / n), setPrice = Cents(price.value * pay))
                }
            }
            from?.let { (n, each) -> return MultiBuy(n, each, singlePriceUnknown = each == price) }
            bundle.find(text)?.let { m ->
                val n = m.groupValues[1].toInt()
                val total = Cents.parseEuros(m.groupValues[2])
                if (n >= 2 && total != null) {
                    val each = Cents((total.value + n / 2) / n)
                    if (each <= price) return MultiBuy(n, each, setPrice = total, singlePriceUnknown = each == price)
                }
            }
            return null
        }
    }
}
