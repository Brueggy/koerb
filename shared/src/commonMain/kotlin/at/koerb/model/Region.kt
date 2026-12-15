package at.koerb.model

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
        PriceScopeKind.NATIONAL,
        SourceStatus.PLANNED,
    ),
    // Phase 1: endpoint must be rediscovered (roksh delivery API died with Hofer's delivery service, 30.06.2026).
    // hofer.at answers plain HTTP clients with Akamai 403 (15.12.2026). The user decided Hofer stays:
    // if no plain-HTTP route exists, fetch through a hidden WebView.
    HOFER("HOFER", Bundesland.entries.toSet(), PriceScopeKind.NATIONAL, SourceStatus.PLANNED),
    LIDL("Lidl", Bundesland.entries.toSet(), PriceScopeKind.NATIONAL, SourceStatus.ACTIVE),
    PENNY("PENNY", Bundesland.entries.toSet(), PriceScopeKind.NATIONAL, SourceStatus.PLANNED),
    // product-search.services.dmtech.com answers again (15.12.2026) and has GTINs.
    DM("dm", Bundesland.entries.toSet(), PriceScopeKind.NATIONAL, SourceStatus.PLANNED),
    SUTTERLUETY("Sutterlüty", setOf(Bundesland.VORARLBERG), PriceScopeKind.NATIONAL, SourceStatus.PRESENCE_ONLY),
    ;

    fun isPresentIn(bundesland: Bundesland): Boolean = bundesland in presence
}

/** Where a price applies. Persisted via [asString]/[parse]. */
sealed interface PriceScope {
    data object National : PriceScope

    data class Store(val storeId: String) : PriceScope

    fun asString(): String = when (this) {
        National -> "national"
        is Store -> "store:$storeId"
    }

    fun label(): String = when (this) {
        National -> "österreichweit"
        is Store -> "Filiale $storeId"
    }

    companion object {
        fun parse(value: String): PriceScope =
            if (value.startsWith("store:")) Store(value.removePrefix("store:")) else National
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
