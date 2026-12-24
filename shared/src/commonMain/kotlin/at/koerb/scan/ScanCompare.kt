package at.koerb.scan

import at.koerb.ChainSearchResult
import at.koerb.SearchService
import at.koerb.compare.SameProduct
import at.koerb.compare.announcing
import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.Product
import at.koerb.model.ProductKey
import at.koerb.model.QuantityParser
import at.koerb.sources.lenientJson
import at.koerb.sources.obj
import at.koerb.sources.string
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import kotlin.coroutines.cancellation.CancellationException

/**
 * Open Food Facts: free, open product database (ODbL). Only the scanned barcode is sent.
 * https://openfoodfacts.github.io/openfoodfacts-server/api/
 */
class OpenFoodFactsClient(private val http: HttpClient) {
    suspend fun lookup(gtin: String): ReferenceProduct? = try {
        val body = http.get("https://world.openfoodfacts.org/api/v2/product/$gtin.json") {
            parameter("fields", "code,product_name,product_name_de,brands,quantity")
        }.bodyAsText()
        parse(gtin, body)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null // unknown barcode (404) or offline: the caller falls back to searching by the barcode itself
    }

    companion object {
        fun parse(gtin: String, body: String): ReferenceProduct? {
            val root = lenientJson.parseToJsonElement(body).obj() ?: return null
            if (root.string("status") != "1") return null
            val product = root["product"].obj() ?: return null
            val name = product.string("product_name_de") ?: product.string("product_name") ?: return null
            return ReferenceProduct(
                gtin = gtin,
                name = name,
                brand = product.string("brands")?.substringBefore(',')?.trim(),
                quantity = product.string("quantity")?.let(QuantityParser::parse),
            )
        }
    }
}

data class ChainComparison(
    val chain: Chain,
    val best: Match?,
    /** Other plausible hits, e.g. the chain's own brand. */
    val alternatives: List<Match>,
    val error: String?,
    /** [best] is only the most similar name, which can be another flavour: the user should check it, and it's never the cheapest. */
    val unsure: Boolean = false,
)

data class ScanComparison(
    val gtin: String,
    /** null if Open Food Facts doesn't know the barcode. */
    val reference: ReferenceProduct?,
    val chains: List<ChainComparison>,
) {
    /**
     * Cheapest confident match across chains that can be bought today. Compared by Grundpreis (per kg / l / Stk) when every match
     * has one on the same basis, so a bigger pack isn't penalised; otherwise by shelf price.
     */
    val cheapest: ChainComparison? get() = cheapestOf(chains.filter { it.best?.offer?.available == true && !it.unsure })

    /** The one to mark as cheapest: null when only one chain sells it (nothing to compare with). */
    val winner: ChainComparison? get() = cheapest.takeIf { chains.count { it.best?.offer?.available == true && !it.unsure } >= 2 }

    private fun cheapestOf(found: List<ChainComparison>): ChainComparison? {
        val unitPrices = found.map { it.best!!.offer.unitPrice }
        val byUnitPrice = unitPrices.isNotEmpty() && unitPrices.all { it != null } &&
            unitPrices.mapTo(HashSet()) { it!!.basis }.size == 1
        return if (byUnitPrice) {
            found.minByOrNull { it.best!!.offer.unitPrice!!.price.value }
        } else {
            found.minByOrNull { it.best!!.offer.price.value }
        }
    }
}

/** Barcode -> reference product -> search every chain in the Bundesland -> best match per chain. */
class ScanCompareService(
    private val search: SearchService,
    private val openFoodFacts: OpenFoodFactsClient,
) {
    suspend fun compare(gtin: String): ScanComparison {
        val code = gtin.filter(Char::isDigit)
        val reference = openFoodFacts.lookup(code)
        val results: List<ChainSearchResult> = search.searchRaw(reference?.searchQuery() ?: code)
        val matchAgainst = reference ?: ReferenceProduct(gtin = code, name = code)
        return ScanComparison(
            gtin = code,
            reference = reference,
            chains = results.map { result ->
                val wanted = Product(ProductKey(result.chain, code), matchAgainst.name, matchAgainst.brand, matchAgainst.quantity, code)
                fun sure(offers: List<Offer>): Match? =
                    SameProduct.find(wanted, offers)?.takeIf { it.certain }?.let { ProductMatcher.match(matchAgainst, it.offer) }
                val ranked = ProductMatcher.rank(matchAgainst, result.offers)
                val offered = sure(result.offers)?.let { found -> ranked.first { it.offer === found.offer } }
                    ?: ranked.firstOrNull { it.score >= ProductMatcher.MIN_SCORE }
                val best = if (offered?.offer?.available == true || result.error != null) {
                    offered
                } else {
                    // not on offer today, but the shop may have named the normal price
                    (sure(result.rememberedPrices) ?: ProductMatcher.best(matchAgainst, result.rememberedPrices))
                        ?.let { it.copy(offer = it.offer.announcing(offered?.offer)) } ?: offered
                }
                ChainComparison(
                    chain = result.chain,
                    best = best,
                    alternatives = ranked.filter { it !== offered }.take(3),
                    error = result.error,
                    unsure = best != null && SameProduct.find(wanted, listOf(best.offer))?.certain != true,
                )
            },
        )
    }
}
