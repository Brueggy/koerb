package at.koerb.receipt

import at.koerb.model.Chain
import at.koerb.model.ProductKey

/**
 * HOFER's six-digit article numbers. The same one is on the receipt, on the electronic shelf label (Teebutter 110597 and
 * Gouda 483272, on receipts of 2024 and 2026 and on labels of 2026) and in hofer.at's product id (Käse-Laugenzopf:
 * receipt "101793", id "000000000000101793"). One number can stand for several kinds at one price ("Cola/Zero/Fanta").
 */
object ArticleNumbers {
    private const val LENGTH = 6
    private const val HOFER_ID_LENGTH = 18

    /**
     * The article number in a product's id, null for other shops. Ids like "000000000277360001" are taken as article
     * 277360, kind 001. That is a guess from their form: no receipt with such a product was at hand.
     */
    fun of(key: ProductKey): String? {
        if (key.chain != Chain.HOFER || key.chainProductId.length != HOFER_ID_LENGTH) return null
        val digits = key.chainProductId.trimStart('0')
        return when (digits.length) {
            LENGTH -> digits
            LENGTH + KIND_LENGTH -> digits.take(LENGTH)
            else -> null
        }
    }

    /** The key of an article that hofer.at doesn't list. Should it appear there one day, the key stays the same. */
    fun hoferKey(articleNumber: String): ProductKey = ProductKey(Chain.HOFER, articleNumber.padStart(HOFER_ID_LENGTH, '0'))

    private const val KIND_LENGTH = 3
}
