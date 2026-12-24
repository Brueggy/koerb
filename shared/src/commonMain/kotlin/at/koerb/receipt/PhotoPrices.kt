package at.koerb.receipt

import at.koerb.model.BaseUnit
import at.koerb.model.Cents
import at.koerb.model.Chain
import at.koerb.model.Product
import at.koerb.model.ProductKey
import at.koerb.model.Quantity
import at.koerb.compare.Words
import at.koerb.scan.ProductMatcher
import kotlinx.datetime.LocalDate

enum class PhotoKind { RECEIPT, LABEL }

/** What the phone recognised in a photo: the text, and the contents of QR codes. */
data class PhotoText(val fragments: List<TextFragment>, val codes: List<String> = emptyList())

/** One price in a photo, before the app knows which product it belongs to. */
data class PhotoLine(
    val printedName: String,
    val articleNumber: String?,
    /** The price to remember: the normal one where the photo names it next to an offer. */
    val price: Cents,
    /** The offer's price, if [price] isn't what was asked that day. */
    val offerPrice: Cents?,
    /** [price] is for a kilo, not for a piece or pack. */
    val perKilo: Boolean,
    /** Only shelf labels name it separately. */
    val size: Quantity?,
    /** Checked by a sum in the photo. Otherwise the user has to compare it with the photo. */
    val verified: Boolean,
    val area: PhotoArea?,
)

data class PhotoReading(
    val kind: PhotoKind,
    /** null when the photo doesn't tell, as shelf labels never do. */
    val chain: Chain?,
    val day: LocalDate?,
    val lines: List<PhotoLine>,
    /** Do the receipt's lines add up to its total? null without a readable total and for labels. */
    val addsUp: Boolean? = null,
)

/** Turns the text of a photo into prices. Pure. */
object PhotoPrices {
    /**
     * null when there is no price in it, or none from Austria ([ReceiptCountry]). [shop] is what the user says; a receipt that names its shop is believed more.
     * [takenOn]: when the photo was taken, for shelf labels.
     */
    fun read(kind: PhotoKind, photo: PhotoText, shop: Chain?, today: LocalDate, takenOn: LocalDate?): PhotoReading? = when {
        ReceiptCountry.isForeign(kind, photo) -> null
        kind == PhotoKind.RECEIPT -> readReceipt(photo, shop, today)
        else -> ShelfLabelParser.parse(photo.fragments)?.let { label ->
            val line = PhotoLine(
                printedName = label.lines.joinToString(" "),
                articleNumber = label.articleNumber,
                price = label.regularPrice ?: label.price,
                offerPrice = label.price.takeIf { label.regularPrice != null },
                perKilo = false,
                size = label.size,
                // the unit price only belongs to what is asked now
                verified = label.verified && label.regularPrice == null,
                area = label.area,
            )
            PhotoReading(kind, shop, takenOn?.takeIf { it <= today }, listOf(line))
        }
    }

    private fun readReceipt(photo: PhotoText, shop: Chain?, today: LocalDate): PhotoReading? {
        val rows = ReceiptLayout.rows(photo.fragments)
        val code = photo.codes.firstNotNullOfOrNull(RksvCode::parse)
        val chain = ReceiptParser.chainOf(rows) ?: shop
        // without a shop, the lines are only good for showing that the photo could be read
        val receipt = ReceiptParser.parseRows(rows, today, code, chain ?: Chain.LIDL) ?: return null
        val lines = receipt.prices().map { price ->
            PhotoLine(
                printedName = price.receiptName,
                articleNumber = price.articleNumber,
                price = price.regularPrice ?: price.price,
                offerPrice = price.price.takeIf { price.regularPrice != null },
                perKilo = price.perKilo,
                size = null,
                verified = price.verified,
                area = price.area,
            )
        }
        return if (lines.isEmpty()) null else PhotoReading(PhotoKind.RECEIPT, chain, receipt.date?.takeIf { it <= today }, lines, receipt.addsUp)
    }
}

/** A price from a photo, with the product as [product]'s shop sells it, see [PhotoProducts]. */
data class SeenPrice(
    val product: Product,
    val price: Cents,
    val day: LocalDate,
    val onLabel: Boolean,
    val printedName: String,
    val articleNumber: String?,
)

/**
 * Products that a shop sells without listing them online. The user finds them at another shop, or takes the name on the
 * receipt; either way they need a key of their own.
 */
object PhotoProducts {
    private const val PREFIX = "photo-"
    private val KILO = Quantity(1000.0, BaseUnit.GRAM)

    /** Not an id the shop would know. */
    fun isOwnKey(key: ProductKey): Boolean = key.chainProductId.startsWith(PREFIX)

    /** [product] as [chain] sells it. */
    fun at(chain: Chain, product: Product, perKilo: Boolean): Product {
        val quantity = if (perKilo) KILO else product.quantity
        if (product.key.chain == chain) return product.copy(quantity = quantity)
        // the same for receipt and label, and for the same product found at another shop next time
        val id = product.gtin?.let(ProductMatcher::normalizeGtin) ?: product.key.asString()
        return product.copy(key = ProductKey(chain, PREFIX + id), quantity = quantity, webUrl = null)
    }

    /** For store brands and everything else that no shop lists: named as printed. */
    fun named(chain: Chain, line: PhotoLine): Product {
        val key = line.articleNumber?.takeIf { chain == Chain.HOFER }?.let(ArticleNumbers::hoferKey)
            ?: ProductKey(chain, PREFIX + Words.all(line.printedName).joinToString("-"))
        return Product(key, line.printedName, quantity = if (line.perKilo) KILO else line.size ?: ReceiptNameMatcher.sizeIn(line.printedName))
    }
}
