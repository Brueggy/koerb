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
 *  - Multi-buy: regular.promotionType "FROM", promotionQuantity 2, promotionText "ab 2 Stk"; then regular.value is
 *    the price each from that quantity on, and standard.value what one item costs.
 *  - price.lowestPrice: lowest price of the last 30 days (EU Omnibus rule), NOT a struck-through price.
 *  - No GTINs.
 */
internal object ReweProducts {
    /** With [today], offers of a coming week aren't available yet; [skipOver] leaves out those that have ended. */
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
            if (skipOver && today != null && end != null && end < today) null else parseItem(element, chain, scope, webBase, today)
        }
    }

    fun parseItem(element: JsonElement, chain: Chain, scope: PriceScope, webBase: String, today: LocalDate? = null): Offer? {
        val item = element.obj() ?: return null
        val sku = item.string("sku") ?: return null
        val name = item.string("name") ?: return null
        val current = cents(item, "regular") ?: return null
        if (current.value <= 0) return null

        // `value` is the price of `amount` units; for weighed items that is 1000 g, i.e. the price per kg.
        val unit = item.string("volumeLabelShort") ?: item.string("price", "baseUnitShort") ?: "Stk"
        val amount = item.double("amount") ?: 1.0
        val quantity = QuantityParser.of(amount, unit)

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
        val promotionQuantity = item.double("price", "regular", "promotionQuantity") ?: 0.0
        val multiBuy = (item.string("price", "regular", "promotionType") == "FROM" || promotionQuantity > 1.0) &&
            standard != null && standard > current

        val price: Cents
        val regular: Cents?
        val promoText: String?
        if (multiBuy) {
            // "ab 2 Stk je € 2,49": one item costs the standard price
            price = standard!!
            regular = null
            val condition = item.string("price", "regular", "promotionText")
                ?: "ab ${promotionQuantity.toInt().coerceAtLeast(2)} Stk"
            promoText = "$condition je ${current.format()}$period"
        } else {
            price = current
            regular = (crossed ?: standard)?.takeIf { it > price }
            val badges = item["badges"].arr()?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty()
            val percent = item.double("price", "discountPercentage")?.toInt()?.takeIf { it != 0 }
            val label = when {
                regular != null && percent != null -> "${if (percent < 0) "" else "-"}$percent %"
                regular != null -> "Aktion"
                else -> item.string("price", "discountText")
                    ?: badges.firstOrNull { it.contains("aktion", ignoreCase = true) }
                    ?: if (item.bool("inPromotion") == true) "Aktion" else null
            }
            promoText = label?.let { it + period } ?: if (upcoming) period.trim() else null
        }

        val slug = item.string("slug")
        val image = item["images"].arr()?.firstOrNull()?.let { (it as? JsonPrimitive)?.content ?: it.obj()?.string("url") }
        return Offer(
            product = Product(
                key = ProductKey(chain, sku),
                name = name,
                brand = item.string("brand", "name") ?: item.string("brand"),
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
        )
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
