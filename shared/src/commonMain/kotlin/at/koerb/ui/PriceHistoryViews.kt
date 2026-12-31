package at.koerb.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import at.koerb.AppContainer
import at.koerb.PlatformActions
import at.koerb.data.HistorySource
import at.koerb.history.BasketStats
import at.koerb.history.HeissePreiseArchive
import at.koerb.history.MatchKind
import at.koerb.history.Period
import at.koerb.history.PriceStats
import at.koerb.history.formatChange
import at.koerb.model.Cents
import at.koerb.model.Chain
import at.koerb.refresh.RefreshPolicy
import kotlinx.datetime.LocalDate
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime
import kotlin.math.abs
import kotlin.time.Instant

/** One column of the week / month / year grid. */
private data class PeriodCell(
    val period: Period,
    val change: Cents?,
    val percent: Int?,
    val lowest: Cents?,
    /** Shown under the values, e.g. "2/3 Artikel" or "seit 12.12.". */
    val note: String?,
)

/** What the basket costs, compared with last week / month / year, and its lowest total in each period. */
@Composable
internal fun BasketSummary(stats: BasketStats, withDeals: Cents, title: String, below: String? = null) {
    val total = stats.currentTotal ?: return
    Column(Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Quiet("${stats.items} Artikel" + if (stats.pieces > stats.items) ", ${stats.pieces} Stück" else "")
            }
            Text(total.format(), style = MaterialTheme.typography.headlineSmall)
        }
        if (withDeals < total) {
            Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Quiet("mit Mengenaktionen", modifier = Modifier.weight(1f))
                PriceTag(withDeals.format(), MaterialTheme.typography.titleMedium, offer = true)
            }
        }
        below?.let { Quiet(it, modifier = Modifier.padding(top = 4.dp)) }
        val newLow = stats.periods.filter { it.wholeBasket && it.isNewLow }.maxByOrNull { it.period.ordinal }
        newLow?.let { NewLow("Günstigster Korb ${it.period.sinceText}") }
        PeriodGrid(
            stats.periods.map { p ->
                PeriodCell(
                    period = p.period,
                    change = p.change,
                    percent = p.changePercent,
                    lowest = p.lowestTotal,
                    note = when {
                        p.comparableItems == 0 -> "noch keine Daten"
                        !p.wholeBasket -> "${p.comparableItems}/${stats.items} Artikel"
                        else -> null
                    },
                )
            },
            showPercent = true,
        )
        Explanation("So rechnet Körb", "Verglichen werden nur Artikel, die damals schon im Korb waren und es jetzt zu kaufen gibt, ohne Mengenaktionen.")
    }
}

/** Per-item line: change vs. last week / month / year and the lowest price in each period. */
@Composable
internal fun ItemHistory(stats: PriceStats) {
    if (stats.current == null || stats.periods.isEmpty()) return
    Column(Modifier.fillMaxWidth().padding(top = 6.dp)) {
        stats.newLow?.let { NewLow("Tiefstpreis ${it.sinceText}") }
        val since = stats.trackedSince?.let { "seit ${formatDate(it)}" }
        val gap = stats.gap?.let { (from, to) -> "Lücke ${formatDate(from)}–${formatDate(to)}" }
        PeriodGrid(
            stats.periods.map { p ->
                PeriodCell(
                    period = p.period,
                    change = p.change,
                    percent = p.changePercent,
                    lowest = p.lowest,
                    note = when {
                        p.hasGap -> gap
                        !p.fullPeriod -> since
                        else -> null
                    },
                )
            },
            showPercent = false,
        )
    }
}

@Composable
private fun PeriodGrid(cells: List<PeriodCell>, showPercent: Boolean) {
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        cells.forEach { cell ->
            Column(Modifier.weight(1f)) {
                Quiet("vs. ${cell.period.label}", style = MaterialTheme.typography.labelMedium)
                val change = cell.change
                Text(
                    text = when {
                        change == null -> "–"
                        showPercent && cell.percent != null -> "${change.formatChange()} (${formatPercent(cell.percent)})"
                        else -> change.formatChange()
                    },
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold,
                    color = when {
                        change == null || change.value == 0L -> MaterialTheme.colorScheme.onSurfaceVariant
                        change.value < 0 -> cheaperColor
                        else -> MaterialTheme.colorScheme.error
                    },
                )
                cell.lowest?.let { Quiet("tiefst ${it.format()}") }
                cell.note?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
        }
    }
}

@Composable
private fun NewLow(text: String) {
    Text(text, style = MaterialTheme.typography.titleSmall, color = cheaperColor, modifier = Modifier.padding(top = 6.dp))
}

private fun formatPercent(percent: Int): String = when {
    percent < 0 -> "−${abs(percent)} %"
    percent > 0 -> "+$percent %"
    else -> "±0 %"
}

/** "12.12." this year, "05.04.2017" otherwise. */
internal fun formatDate(instant: Instant): String {
    val t = instant.toLocalDateTime(RefreshPolicy.ZONE)
    val thisYear = kotlin.time.Clock.System.now().toLocalDateTime(RefreshPolicy.ZONE).year
    val dayMonth = "${t.day.toString().padStart(2, '0')}.${t.month.number.toString().padStart(2, '0')}."
    return if (t.year == thisYear) dayMonth else "$dayMonth${t.year}"
}

/** Under a basket item: where its older prices come from. Name matches show the archive's name to check. */
@Composable
internal fun HistorySourceNote(source: HistorySource) {
    val text = buildString {
        append("Verlauf ab ${formatDay(source.from)} von Heisse Preise")
        source.until?.let { append(" (bis ${formatDay(it)})") }
        if (source.kind == MatchKind.NAME) append(", zugeordnet über Name und Größe: „${source.archiveName}“")
    }
    Text(text, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** Einstellungen: status of the Heisse Preise import and a button to load it now. */
@Composable
internal fun HistoryImportSettings(container: AppContainer, platform: PlatformActions) {
    val status by remember { container.repository.observeHistoryImportStatus() }.collectAsState(initial = null)
    // until the import has run or failed
    var requested by remember(status?.lastAttempt) { mutableStateOf(false) }
    SettingsSection("Älterer Preisverlauf") {
        Quiet(
            "Preise von vor dem Hinzufügen kommen aus dem öffentlichen Archiv von Heisse Preise (heisse-preise.io). " +
                "Körb lädt es (ca. 18 MB) nur im WLAN, höchstens einmal am Tag und nur, wenn neue Produkte im Korb sind. " +
                "Behalten wird nur der Verlauf deiner Korb-Produkte.",
        )
        val s = status
        if (s != null) {
            val lines = buildList {
                add("Zuletzt geladen: " + (s.lastSuccess?.let(::formatLocal) ?: "noch nie"))
                if (s.basketItems > 0) add("${s.withHistory} von ${s.basketItems} Korb-Produkten mit älterem Verlauf")
                s.lastError?.let { add("Letzter Versuch fehlgeschlagen: $it") }
                if (s.coverage.isNotEmpty()) {
                    add("Archiv reicht: " + s.coverage.entries.sortedBy { it.key.ordinal }.joinToString { (chain, day) -> "${chain.displayName} bis ${formatDay(day)}" })
                }
                val without = Chain.entries.filter { it !in HeissePreiseArchive.CHAINS_WITH_HISTORY }
                add("Kein Archiv für ${without.joinToString { it.displayName }}: Verlauf ab dem Tag, an dem das Produkt in den Korb kommt.")
            }
            lines.forEach { Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp)) }
        }
        OutlinedButton(
            onClick = { platform.requestHistoryImport(force = true); requested = true },
            enabled = !requested && (status?.waiting ?: 0) > 0,
            shape = MaterialTheme.shapes.small,
            modifier = Modifier.padding(top = 8.dp),
        ) { Text(if (requested) "Wird im WLAN geladen …" else if (status?.waiting == 0) "Nichts nachzuladen" else "Jetzt laden (nur WLAN)") }
    }
}

internal fun formatDay(day: LocalDate): String =
    "${day.day.toString().padStart(2, '0')}.${day.month.number.toString().padStart(2, '0')}.${day.year}"
