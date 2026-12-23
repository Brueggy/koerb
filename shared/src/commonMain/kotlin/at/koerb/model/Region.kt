package at.koerb.model

import kotlinx.datetime.LocalDate
import kotlinx.datetime.number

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
            else -> null
        }
}

/** Where a price applies. Persisted via [asString]/[parse]. */
sealed interface PriceScope {
    data object National : PriceScope

    data class Store(val storeId: String) : PriceScope

    /** Entered by the user, who saw it [on] that day. The day isn't stored with the scope, or every day would be another one. */
    data class Own(val on: LocalDate? = null) : PriceScope

    fun asString(): String = when (this) {
        National -> "national"
        is Own -> OWN
        is Store -> "store:$storeId"
    }

    fun label(): String = when (this) {
        National -> "österreichweit"
        is Own -> "eigener Preis" + on?.let { " vom ${it.day.toString().padStart(2, '0')}.${it.month.number.toString().padStart(2, '0')}.${it.year}" }.orEmpty()
        is Store -> "Filiale $storeId"
    }

    companion object {
        private const val OWN = "own"

        fun parse(value: String): PriceScope = when {
            value == OWN -> Own()
            value.startsWith("store:") -> Store(value.removePrefix("store:"))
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
