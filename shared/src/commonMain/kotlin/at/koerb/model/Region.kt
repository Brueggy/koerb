package at.koerb.model

import kotlinx.datetime.LocalDate

enum class Bundesland(val code: String, val displayName: String) {
    WIEN("W", "Wien"),
    NIEDEROESTERREICH("NÖ", "Niederösterreich"),
    OBEROESTERREICH("OÖ", "Oberösterreich"),
    SALZBURG("S", "Salzburg"),
    TIROL("T", "Tirol"),
    VORARLBERG("V", "Vorarlberg"),
    KAERNTEN("K", "Kärnten"),
    STEIERMARK("St", "Steiermark"),
    BURGENLAND("B", "Burgenland"),
}

/** Whether a chain prices nationally or per store. */
enum class PriceScopeKind { NATIONAL, PER_STORE }

/** How far the app supports a chain. See PLAN.md §3. */
enum class SourceStatus {
    /** An adapter exists. */
    ACTIVE,

    /** Has (or had) an online shop; adapter not written yet. */
    PLANNED,

    /** No online prices known; only used to show which chains exist in a Bundesland. */
    PRESENCE_ONLY,
}

enum class Chain(
    val displayName: String,
    val presence: Set<Bundesland>,
    val scopeKind: PriceScopeKind,
    val status: SourceStatus,
) {
    BILLA("BILLA", Bundesland.entries.toSet(), PriceScopeKind.PER_STORE, SourceStatus.ACTIVE),
    SPAR("SPAR", Bundesland.entries.toSet(), PriceScopeKind.NATIONAL, SourceStatus.ACTIVE),
    MPREIS(
        "MPREIS",
        setOf(Bundesland.TIROL, Bundesland.VORARLBERG, Bundesland.SALZBURG, Bundesland.KAERNTEN, Bundesland.OBEROESTERREICH),
        // Prices differ per store; MpreisSource uses one reference store until there is a store picker.
        PriceScopeKind.NATIONAL,
        SourceStatus.ACTIVE,
    ),
    // hofer.at's pages are behind Akamai, but the product API behind them (asl.api.hofer.at) answers plain HTTP
    // with Körb's honest User-Agent (17.12.2026), so no WebView is needed.
    HOFER("HOFER", Bundesland.entries.toSet(), PriceScopeKind.NATIONAL, SourceStatus.ACTIVE),
    LIDL("Lidl", Bundesland.entries.toSet(), PriceScopeKind.NATIONAL, SourceStatus.ACTIVE),
    // Same REWE shop API as BILLA, but penny.at lists only about 450 products, mostly weekly offers.
    PENNY("PENNY", Bundesland.entries.toSet(), PriceScopeKind.NATIONAL, SourceStatus.ACTIVE),
    // product-search.services.dmtech.com has GTINs for every product.
    DM("dm", Bundesland.entries.toSet(), PriceScopeKind.NATIONAL, SourceStatus.ACTIVE),
    SUTTERLUETY("Sutterlüty", setOf(Bundesland.VORARLBERG), PriceScopeKind.NATIONAL, SourceStatus.PRESENCE_ONLY),
    ;

    fun isPresentIn(bundesland: Bundesland): Boolean = bundesland in presence

    /**
     * Why a product that the stores sell may be missing here; null where the shop lists its normal range online.
     * HOFER and Lidl both sell Monster Ultra White (seen in the stores on 22.12.2026) and list it nowhere.
     */
    val rangeNote: String?
        get() = when (this) {
            HOFER -> "HOFER zeigt online nicht alles, was es im Geschäft gibt."
            LIDL, PENNY -> "$displayName zeigt online fast nur Aktionen. Im Geschäft gibt es mehr."
            SUTTERLUETY -> "Sutterlüty zeigt online keine Preise."
            else -> null
        }

    /** Photos of receipts and shelf labels are worth it: prices that are nowhere online. */
    val needsPhotos: Boolean get() = rangeNote != null

    /** The website shows almost only the weekly offers: what it doesn't show just isn't on offer. */
    val listsOnlyOffers: Boolean get() = this == LIDL || this == PENNY
}

/** Where a price applies. Persisted via [asString]/[parse]. */
sealed interface PriceScope {
    data object National : PriceScope

    data class Store(val storeId: String) : PriceScope

    /**
     * Everywhere, and not on offer now: the normal price that the shop last named on [named], next to an offer
     * ("statt € 1,69"). For shops that show nothing but offers, see [Chain.listsOnlyOffers].
     */
    data class NormalPrice(val named: LocalDate) : PriceScope

    /**
     * What the shop's till charged on [day], or with [onLabel] what the label on its shelf said, read from the user's photo.
     * For what a shop sells but doesn't show online, see [Chain.needsPhotos]. Comes from one store, but these shops ask
     * the same almost everywhere.
     */
    data class Seen(val day: LocalDate, val onLabel: Boolean) : PriceScope

    /** The day a price is from that the shop doesn't show now, null for one that it does. */
    val rememberedFrom: LocalDate?
        get() = when (this) {
            National, is Store -> null
            is NormalPrice -> named
            is Seen -> day
        }

    fun asString(): String = when (this) {
        National -> "national"
        is Store -> "store:$storeId"
        is NormalPrice -> "$NORMAL$named"
        is Seen -> (if (onLabel) LABEL else RECEIPT) + day
    }

    fun label(): String = when (this) {
        National, is NormalPrice -> "österreichweit"
        is Store -> "Filiale $storeId"
        is Seen -> "von deinem Foto"
    }

    /** Prices with the same area belong to one price history. */
    val area: PriceScope get() = if (rememberedFrom != null) National else this

    companion object {
        private const val NORMAL = "normal:"
        private const val RECEIPT = "receipt:"
        private const val LABEL = "label:"
        private fun day(value: String): LocalDate? = runCatching { LocalDate.parse(value.substringAfter(':')) }.getOrNull()

        fun parse(value: String): PriceScope = when {
            value.startsWith("store:") -> Store(value.removePrefix("store:"))
            value.startsWith(NORMAL) -> day(value)?.let(::NormalPrice) ?: National
            value.startsWith(RECEIPT) -> day(value)?.let { Seen(it, onLabel = false) } ?: National
            value.startsWith(LABEL) -> day(value)?.let { Seen(it, onLabel = true) } ?: National
            else -> National
        }
    }
}

/** What the sources need to know about the user's region. */
data class RegionContext(
    val bundesland: Bundesland,
    /** Reference store per chain, only for chains with [PriceScopeKind.PER_STORE]. */
    val storeIds: Map<Chain, String> = emptyMap(),
) {
    fun visibleChains(): List<Chain> = Chain.entries.filter { it.isPresentIn(bundesland) }

    fun scopeFor(chain: Chain): PriceScope {
        val storeId = storeIds[chain]
        return if (chain.scopeKind == PriceScopeKind.PER_STORE && storeId != null) PriceScope.Store(storeId) else PriceScope.National
    }
}
