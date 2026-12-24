package at.koerb.sources

import at.koerb.model.Cents
import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.PriceScope
import at.koerb.model.Product
import at.koerb.model.ProductKey
import at.koerb.model.QuantityParser
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Items of REWE's "product-discovery" API, which BILLA (shop.billa.at) and PENNY (www.penny.at) share.
 *
 * Response: `{"count","offset","total","results":[item]}`. Verified with live captures (BILLA 15. and 17.12.2026,
 * PENNY 17.12.2026, see SourceParsingTest and ChainSourcesTest):
 *  - item: sku ("00-10722", "78-397931"), name, brand.name (missing for some items), amount ("150") +
 *    volumeLabelShort ("g", or a word like "liter"), weightArticle, inPromotion, images (URL strings), slug, badges.
 *  - Weighed items (weightArticle=true): amount "1000" g and the price is per kg.
 *  - price.regular.value: cents for `amount`; the price that applies now.
 *  - price.standard.value: the normal price; price.crossed: the struck-through price, a plain number of cents.
 *  - price.discountPercentage (-24), price.validityStart / validityEnd ("2026-12-23"), regular.tags ("pt-aktion").
 *  - Multi-buy: regular.promotionType "FROM", promotionQuantity 2, promotionText "ab 2 Stk" (or "ab 2 Flaschen",
 *    "ab 3 Packungen", …); then regular.value is the price each from that quantity on, and standard.value what one
 *    item costs. Weighed items have "FROM" with 0.001 or 0.1 (kg), which is simply a lower price.
 *  - Full sets only (BILLA's page of sales, 22.12.2026): promotionType "PER_SET_OF", promotionQuantity 3, promotionText
 *    "Bei 3 Packungen je", tags ["pt-2plus1", "pt-multi"]; regular.value is the price each in a full set.
 *  - "FROM" without price.standard (PENNY, 23.12.2026): what one item costs isn't given, only the price from that many on.
 *    Announced sets come without it too, as their prices of exactly half the normal one show.
 *  - price.loyalty.value: the price with the customer card (PENNY, 23.12.2026); price.standard is then the current price.
 *  - PENNY's brands stand only in brand.name ("Classic" by "Nescafe"); its amount "0.25" "ml" is a quarter of a litre.
 *  - price.lowestPrice: lowest price of the last 30 days (EU Omnibus rule), NOT a struck-through price.
 *  - No GTINs.
 */
internal object ReweProducts {
    /**
     * With [today], offers of a coming week aren't available yet, and of those that have ended only the normal price is
     * left. [skipOver], for a list of offers: leaves out those that have ended altogether, and says until when the others
     * run even if they have no reduction to show.
     */
    fun parseResponse(
        body: String,
        chain: Chain,
        scope: PriceScope,
        webBase: String,
        today: LocalDate? = null,
        skipOver: Boolean = false,
    ): List<Offer> {
        val root = lenientJson.parseToJsonElement(body)
        val results = root.obj()?.get("results").arr() ?: root.arr() ?: return emptyList()
        return results.mapNotNull { element ->
            val end = element.obj()?.let { date(it, "validityEnd") }
            val over = today != null && end != null && end < today
            if (skipOver && over) return@mapNotNull null
            parseItem(element, chain, scope, webBase, today, offerList = skipOver)?.let { if (over) it.over(today) else it }
        }
    }

    /** Whether there are more items after the page [body], which was asked for as number [page] with [size] items. */
    fun hasMore(body: String, page: Int, size: Int): Boolean {
        val total = intIn(body, "total") ?: return parseCount(body) >= size
        // what the shop says it sent, in case it gives fewer per page than asked for
        val offset = intIn(body, "offset") ?: (page * size)
        return offset + (intIn(body, "count")?.takeIf { it > 0 } ?: size) < total
    }

    private fun parseCount(body: String): Int = lenientJson.parseToJsonElement(body).obj()?.get("results").arr()?.size ?: 0

    fun parseItem(
        element: JsonElement,
        chain: Chain,
        scope: PriceScope,
        webBase: String,
        today: LocalDate? = null,
        offerList: Boolean = false,
    ): Offer? {
        val item = element.obj() ?: return null
        val sku = item.string("sku") ?: return null
        val name = item.string("name") ?: return null
        val current = cents(item, "regular") ?: return null
        if (current.value <= 0) return null

        // `value` is the price of `amount` units; for weighed items that is 1000 g, i.e. the price per kg.
        val unit = item.string("volumeLabelShort") ?: item.string("price", "baseUnitShort") ?: "Stk"
        val amount = item.double("amount") ?: 1.0
        val quantity = QuantityParser.of(amount, if (amount < 1.0 && unit.trim().equals("ml", ignoreCase = true)) "l" else unit)

        val standard = cents(item, "standard")
        val crossed = item.double("price", "crossed")?.let { Cents(it.toLong()) }
            ?: item.double("price", "crossed", "value")?.let { Cents(it.toLong()) }
        val start = date(item, "validityStart")
        val upcoming = today != null && start != null && start > today
        val end = item.string("price", "validityEnd")?.let(::dayMonth)
        val from = if (upcoming) dayMonth(start.toString()) else null
        // " bis 23.12.", or for a coming week " von 24.12. bis 30.12."
        val period = when {
            from != null && end != null -> " von $from bis $end"
            from != null -> " ab $from"
            end != null -> " bis $end"
            else -> ""
        }
        val promotionType = item.string("price", "regular", "promotionType")
        val promotionQuantity = item.double("price", "regular", "promotionQuantity") ?: if (promotionType == "FROM") 2.0 else 1.0
        val multiBuy = promotionQuantity > 1.0 && standard != null && standard > current

        val price: Cents
        val regular: Cents?
        val promoText: String?
        if (multiBuy) {
            // one item costs the standard price; the deal goes into the text, in a form MultiBuy can read
            price = standard!!
            regular = null
            val count = promotionQuantity.toInt()
            val tags = item.at("price", "regular", "tags").arr().orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }
            promoText = when {
                count.toDouble() != promotionQuantity -> // "ab 1.5 Kilo"
                    "${item.string("price", "regular", "promotionText") ?: "ab $promotionQuantity"} je ${current.format()}"
                promotionType == "PER_SET_OF" -> tags.firstNotNullOfOrNull { plusDeal(it, count) } ?: "$count um ${Cents(current.value * count).format()}"
                else -> "ab $count Stk je ${current.format()}"
            } + period
        } else {
            price = current
            regular = (crossed ?: standard)?.takeIf { it > price }
            val badges = item["badges"].arr()?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty()
            val percent = item.double("price", "discountPercentage")?.toInt()?.takeIf { it != 0 }
            val onlyFrom = promotionQuantity.toInt().takeIf { it >= 2 && standard == null }
            val withCard = cents(item, "loyalty")?.takeIf { it.value > 0 && it < current }
            val label = when {
                onlyFrom != null && promotionType == "PER_SET_OF" -> "$onlyFrom um ${Cents(current.value * onlyFrom).format()}"
                onlyFrom != null && promotionType == "FROM" -> "ab $onlyFrom Stk je ${current.format()}"
                withCard != null -> "mit Kundenkarte ${withCard.format()}"
                regular != null && percent != null -> "${if (percent < 0) "" else "-"}$percent %"
                regular != null -> "Aktion"
                else -> item.string("price", "discountText")
                    ?: badges.firstOrNull { it.contains("aktion", ignoreCase = true) }
                    ?: if (item.bool("inPromotion") == true) "Aktion" else null
            }
            promoText = label?.let { it + period } ?: if (upcoming || offerList) period.trim().ifEmpty { null } else null
        }

        val brand = item.string("brand", "name") ?: item.string("brand")
        val cheaperWithCard = cents(item, "loyalty")?.let { it.value > 0 && it < current } == true
        val slug = item.string("slug")
        val image = item["images"].arr()?.firstOrNull()?.let { (it as? JsonPrimitive)?.content ?: it.obj()?.string("url") }
        return Offer(
            product = Product(
                key = ProductKey(chain, sku),
                name = if (chain == Chain.PENNY) withBrand(name, brand) else name,
                brand = brand,
                quantity = quantity,
                gtin = item.string("gtin") ?: item.string("ean"),
                imageUrl = image,
                webUrl = slug?.let { webBase + it },
            ),
            scope = scope,
            price = price,
            regularPrice = regular,
            promoText = promoText,
            available = !upcoming && item.bool("available") != false,
            validUntil = date(item, "validityEnd").takeIf { chain == Chain.PENNY },
            isUsualPrice = !multiBuy && cheaperWithCard && standard == current,
        )
    }

    /** "Classic" by "Nescafe" -> "Nescafe Classic" */
    fun withBrand(name: String, brand: String?): String = if (brand == null || name.contains(brand, ignoreCase = true)) name else "$brand $name"

    private val plusTag = Regex("""pt-(\d)plus(\d)""")

    /** "pt-2plus1" -> "2+1 gratis", if that makes a set of [count]. */
    private fun plusDeal(tag: String, count: Int): String? {
        val (pay, free) = plusTag.matchEntire(tag)?.destructured ?: return null
        return "$pay+$free gratis".takeIf { pay.toInt() + free.toInt() == count }
    }

    private fun date(item: JsonObject, field: String): LocalDate? =
        item.string("price", field)?.let { runCatching { LocalDate.parse(it.take(10)) }.getOrNull() }

    private fun cents(item: JsonObject, kind: String): Cents? =
        item.double("price", kind, "value")?.let { Cents(it.toLong()) }

    /** "2026-12-23" -> "23.12." */
    internal fun dayMonth(isoDate: String): String? {
        val parts = isoDate.take(10).split('-')
        if (parts.size != 3 || parts.any { it.toIntOrNull() == null }) return null
        return "${parts[2]}.${parts[1]}."
    }
}
