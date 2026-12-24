package at.koerb.receipt

import at.koerb.model.Cents
import at.koerb.model.Chain
import kotlinx.datetime.LocalDate

/**
 * What a till receipt says, as far as it could be read.
 *
 * Measured on 24.12.2026 with 28 public photos (21 HOFER, 7 Lidl), text recognised on a Mac: 440 of 464 lines right and
 * 5 wrong prices, 4 of them on one faint receipt whose sum didn't fit, 1 on a receipt without a total. None of the 75
 * prices marked as verified was wrong. Android's text recognition hasn't been measured yet.
 */
data class Receipt(
    val chain: Chain,
    /** null when the photo doesn't show it. */
    val date: LocalDate?,
    val items: List<ReceiptItem>,
    /** Amounts that belong to no item: returned bottles, vouchers, lines whose name couldn't be read. */
    val other: List<ReceiptAmount>,
    /** The printed total, or the one in the receipt's QR code. */
    val total: Cents?,
) {
    val sum: Cents get() = Cents(items.sumOf { it.total.value + it.deposit.value - it.discounts.sumOf { d -> d.amount.value } } + other.sumOf { it.amount.value })

    /** Do all lines add up to the total? null without a total. A misread digit shows here, two swapped prices don't. */
    val addsUp: Boolean? get() = total?.let { it == sum }

    /** One price per product, for everything that was bought by the piece or by weight. */
    fun prices(): List<StorePrice> = items
        .filter { it.name.isNotEmpty() }
        .groupBy { it.articleNumber ?: it.name }
        .mapNotNull { (_, same) -> same.firstNotNullOfOrNull { price(it, same) } }

    private fun price(item: ReceiptItem, same: List<ReceiptItem>): StorePrice? {
        val single = item.pricePerKilo ?: item.unitPrice ?: return null
        val offer = if (item.pricePerKilo == null) item.offerPrice else null
        val sure = !item.unsure && addsUp == true && same.all { (it.pricePerKilo ?: it.unitPrice) == single }
        return StorePrice(chain, date, item.name, item.articleNumber, offer ?: single, single.takeIf { offer != null }, item.pricePerKilo != null, sure, item.area)
    }
}

data class ReceiptItem(
    /** As printed, without article number and count. */
    val name: String,
    /** HOFER prints one on every line, the same as on the shelf label. */
    val articleNumber: String?,
    val count: Int,
    /** What one costs before discounts; null for weighed goods and when it can't be told. */
    val unitPrice: Cents?,
    /** What the line costs before discounts and without deposit. */
    val total: Cents,
    val pricePerKilo: Cents? = null,
    val discounts: List<Discount> = emptyList(),
    val deposit: Cents = Cents(0),
    /** Count, single price and total don't fit together, or the price may belong to a neighbouring line. */
    val unsure: Boolean = false,
    /** Its line in the photo, with the ones for weight, count and offer. */
    val area: PhotoArea? = null,
) {
    /** The single price with the discounts everybody gets, or null without one. */
    val offerPrice: Cents?
        get() {
            val single = unitPrice ?: return null
            val off = discounts.filter { it.kind == DiscountKind.OFFER }.sumOf { it.amount.value }
            return if (off > 0 && off % count == 0L) Cents(single.value - off / count).takeIf { it.value > 0 } else null
        }
}

enum class DiscountKind {
    /** For everybody: Lidl's "Preisvorteil" and "Aktionsrabatt". */
    OFFER,

    /**
     * Only with a card, an app or a voucher ("Lidl Plus Rabatt"), or off this one piece, like a sticker on food that
     * expires soon ("Rabatt 50,0%"). Also everything unknown. Never a shop price.
     */
    SPECIAL,
}

/** [amount] is positive. */
data class Discount(val label: String, val amount: Cents, val kind: DiscountKind)

data class ReceiptAmount(val label: String, val amount: Cents)

/** A price that a shop's till charged on [date]. */
data class StorePrice(
    val chain: Chain,
    val date: LocalDate?,
    val receiptName: String,
    val articleNumber: String?,
    val price: Cents,
    /** The price without the offer, when the receipt names both. HOFER only prints what was paid, offer or not. */
    val regularPrice: Cents?,
    val perKilo: Boolean,
    /**
     * The receipt adds up and nothing about this line is in doubt. Otherwise the user has to compare it with the photo.
     * Says nothing about [articleNumber], which no sum can check.
     */
    val verified: Boolean,
    val area: PhotoArea? = null,
)
