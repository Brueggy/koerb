package at.koerb.alerts

/** Platform-neutral notification text; Android/iOS render it. */
data class NotificationContent(
    val title: String,
    val lines: List<String>,
    /** Collapsed one-liner. */
    val summary: String,
)

/** Turns the events of one refresh into ONE bundled notification (German UI). */
object NotificationComposer {

    fun compose(events: List<PriceEvent>): NotificationContent? {
        if (events.isEmpty()) return null
        val sorted = events.sortedBy { priority(it) }
        val lines = sorted.map(::line)

        val title = if (events.size == 1) singleTitle(events.first()) else "${events.size} Preisänderungen in deinem Korb"
        val drops = events.filterIsInstance<PriceEvent.Dropped>()
        val summary = when {
            events.size == 1 -> lines.first()
            drops.isNotEmpty() -> "${drops.size}× günstiger · ${lines.first()}"
            else -> lines.first()
        }
        return NotificationContent(title, lines, summary)
    }

    private fun priority(event: PriceEvent): Int = when (event) {
        is PriceEvent.TargetReached -> 0
        is PriceEvent.Dropped -> 1
        is PriceEvent.BackAvailable -> 2
        is PriceEvent.Rose -> 3
        is PriceEvent.Unavailable -> 4
    }

    private fun singleTitle(event: PriceEvent): String = when (event) {
        is PriceEvent.TargetReached -> "Zielpreis erreicht"
        is PriceEvent.Dropped -> "Preis gesunken"
        is PriceEvent.Rose -> if (event.offerOver) "Nicht mehr im Angebot" else "Preis gestiegen"
        is PriceEvent.Unavailable -> if (event.item.chain.listsOnlyOffers) "Nicht mehr im Angebot" else "Nicht mehr verfügbar"
        is PriceEvent.BackAvailable -> "Wieder verfügbar"
    }

    fun line(event: PriceEvent): String {
        val item = event.item
        val where = item.chain.displayName
        return when (event) {
            is PriceEvent.TargetReached ->
                "🎯 ${item.productName} · $where ${event.new.format()}" +
                    (event.deal?.let { " je Stück ab ${it.quantity} Stk." } ?: "") + " (Ziel ${event.target.format()})"
            is PriceEvent.Dropped -> {
                val promo = event.promoText?.let { " · $it" } ?: ""
                val low = event.newLow?.let { " · Tiefstpreis ${it.sinceText}" } ?: ""
                "↓ ${item.productName} · $where ${event.new.format()} (vorher ${event.old.format()})$promo$low"
            }
            is PriceEvent.Rose ->
                "↑ ${item.productName} · $where ${event.new.format()} (" + (if (event.offerOver) "Normalpreis, " else "") + "vorher ${event.old.format()})"
            is PriceEvent.Unavailable ->
                "✕ ${item.productName} · bei $where derzeit " + if (item.chain.listsOnlyOffers) "nicht im Angebot" else "nicht verfügbar"
            is PriceEvent.BackAvailable ->
                "✓ ${item.productName} · wieder bei $where, ${event.new.format()}"
        }
    }
}
