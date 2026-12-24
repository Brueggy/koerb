package at.koerb.receipt

import at.koerb.SearchService
import at.koerb.compare.SearchTerms
import at.koerb.data.KoerbRepository
import at.koerb.data.isSameItemAs
import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.Product
import at.koerb.model.ProductKey
import kotlinx.datetime.LocalDate

/** What a printed name could mean, as far as Körb knows without asking a shop. */
data class Suggestion(val product: Product, /** Confirmed by the user before, for exactly this product. */ val confirmed: Boolean)

/** Finds the products for prices from photos, and keeps them. */
class PhotoPriceService(private val repository: KoerbRepository, private val search: SearchService) {
    /**
     * From what the user confirmed, has in the basket or photographed before. Asks no shop: a receipt can have 40 lines,
     * and most of them the user doesn't care about.
     */
    suspend fun suggest(chain: Chain, line: PhotoLine): Suggestion? {
        val names = repository.confirmedNames(chain)
        val products = repository.productsOf(names) + repository.rememberedPrices(chain).map { it.product } +
            repository.basketSnapshot().map { it.product }
        val matches = ReceiptNameMatcher.rank(chain, line.printedName, line.articleNumber, products.distinctBy { it.key }.filter { it.fits(line) }, names)
        // one name can stand for several kinds at one price: then only the user can tell
        val certain = matches.filter { it.confidence == Confidence.CERTAIN }
        if (certain.size > 1) return null
        val best = matches.firstOrNull()?.takeIf { it.confidence != Confidence.POSSIBLE } ?: return null
        return Suggestion(best.product, confirmed = best.product.key in names.find(chain, line.printedName, line.articleNumber))
    }

    /** Asks every shop once for [query], and returns the products closest to what is printed first. */
    suspend fun find(chain: Chain, line: PhotoLine, query: String): List<Product> {
        val results = search.searchRaw(query)
        val offers = results.flatMap { it.offers + it.rememberedPrices }
        if (offers.isEmpty()) results.firstNotNullOfOrNull { it.error }?.takeIf { results.all { r -> r.error != null } }?.let { error(it) }
        // the shop's own products first: they have its real article numbers
        val products = offers.map { it.product }.sortedBy { it.key.chain != chain }
        val ranked = ReceiptNameMatcher.rank(chain, line.printedName, line.articleNumber, products, repository.confirmedNames(chain)).map { it.product }
        val searched = SearchTerms(query).split(offers).let { it.exact + it.allKinds + it.similar }.map { it.product }
        val found = mutableListOf<Product>()
        for (product in ranked + searched) {
            if (found.none { it.isSameItemEverywhere(product) }) found += product
            if (found.size == MAX_FOUND) break
        }
        return found
    }

    /** [product] null: no shop lists it, so the printed name has to do. Returns the price that counts now. */
    suspend fun remember(chain: Chain, day: LocalDate, kind: PhotoKind, line: PhotoLine, product: Product?): Offer {
        val own = product?.let { PhotoProducts.at(chain, it, line.perKilo) } ?: PhotoProducts.named(chain, line)
        return repository.rememberSeenPrice(SeenPrice(own, line.price, day, kind == PhotoKind.LABEL, line.printedName, line.articleNumber))
    }

    suspend fun forget(productKey: ProductKey) = repository.forgetSeenPrice(productKey)

    /** A label's own size decides between packs. */
    private fun Product.fits(line: PhotoLine): Boolean =
        line.size == null || quantity == null || at.koerb.scan.ProductMatcher.sameSize(line.size, quantity) == true

    private fun Product.isSameItemEverywhere(other: Product): Boolean =
        copy(key = ProductKey(other.key.chain, key.chainProductId)).isSameItemAs(other) && (gtin != null || brand.orEmpty().equals(other.brand.orEmpty(), ignoreCase = true))

    companion object {
        const val MAX_FOUND = 12
    }
}
