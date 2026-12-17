package at.koerb.scan

import at.koerb.ChainSearchResult
import at.koerb.SearchService
import at.koerb.model.Chain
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
)

data class ScanComparison(
    /** The scanned barcode; null when the product was recognised from a photo. */
    val gtin: String?,
    /** null if Open Food Facts doesn't know the barcode. */
    val reference: ReferenceProduct?,
    val chains: List<ChainComparison>,
    /** What was searched for, so the user can correct it. */
    val query: String? = null,
) {
    /**
     * Cheapest confident match across chains. Compared by Grundpreis (per kg / l / Stk) when every match
     * has one on the same basis, so a bigger pack isn't penalised; otherwise by shelf price.
     */
    val cheapest: ChainComparison?
        get() {
            val found = chains.filter { it.best != null }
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

/**
 * Barcode -> reference product -> search every chain in the Bundesland -> best match per chain.
 * Without a barcode: text on a photo of the package -> [PhotoQuery] -> the same search and ranking.
 */
class ScanCompareService(
    private val search: SearchService,
    private val openFoodFacts: OpenFoodFactsClient,
) {
    suspend fun compare(gtin: String): ScanComparison {
        val code = gtin.filter(Char::isDigit)
        val reference = openFoodFacts.lookup(code)
        val query = reference?.searchQuery() ?: code
        val results: List<ChainSearchResult> = search.search(query)
        val matchAgainst = reference ?: ReferenceProduct(gtin = code, name = code)
        return ScanComparison(gtin = code, reference = reference, chains = rank(matchAgainst, results), query = query)
    }

    /**
     * Compares a product photographed without its barcode. Searches with the most prominent words; chains
     * where nothing close turns up are searched again with fewer words, so close matches still appear
     * (e.g. "Monster Energy" when "Monster Energy Ultra Zero" finds nothing). Returns null if the photo
     * has no usable text.
     */
    suspend fun compareByPhoto(lines: List<TextLine>): ScanComparison? {
        val reference = PhotoQuery.reference(lines) ?: return null
        val query = reference.searchQuery()
        val first = search.search(query)
        val shorter = PhotoQuery.shorterQuery(reference)
        val weak = first.filter { it.error == null && ProductMatcher.best(reference, it.offers) == null }.map { it.chain }.toSet()
        val retried = if (shorter != null && weak.isNotEmpty()) search.search(shorter, only = weak).associateBy { it.chain } else emptyMap()
        val results = first.map { result ->
            val again = retried[result.chain] ?: return@map result
            ChainSearchResult(
                chain = result.chain,
                offers = (result.offers + again.offers).distinctBy { it.product.key },
                error = again.error.takeIf { result.offers.isEmpty() && again.offers.isEmpty() },
            )
        }
        return ScanComparison(gtin = null, reference = reference, chains = rank(reference, results), query = query)
    }

    private fun rank(reference: ReferenceProduct, results: List<ChainSearchResult>): List<ChainComparison> =
        results.map { result ->
            val ranked = ProductMatcher.rank(reference, result.offers)
            val best = ranked.firstOrNull { it.score >= ProductMatcher.MIN_SCORE }
            ChainComparison(
                chain = result.chain,
                best = best,
                alternatives = ranked.filter { it !== best }.take(3),
                error = result.error,
            )
        }
}
