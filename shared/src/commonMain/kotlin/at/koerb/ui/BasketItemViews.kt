package at.koerb.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import at.koerb.alerts.AlertChoice
import at.koerb.alerts.AlertInput
import at.koerb.alerts.AlertMode
import at.koerb.data.BasketRow
import at.koerb.data.HistorySource
import at.koerb.data.lineTotal
import at.koerb.data.multiBuy
import at.koerb.data.targetReached
import at.koerb.history.PriceStats
import at.koerb.model.BaseUnit
import at.koerb.model.Cents
import at.koerb.model.Chain
import at.koerb.model.PriceScope
import at.koerb.model.Quantity
import kotlin.time.Instant

/** A product in the basket: what it costs and what's new about that; tapping it shows its history and what you can do. */
@Composable
internal fun BasketRowView(
    row: BasketRow,
    stats: PriceStats?,
    source: HistorySource?,
    outdated: Boolean,
    open: Boolean,
    onToggle: () -> Unit,
    onCount: (delta: Int) -> Unit,
    onAlert: () -> Unit,
    onRemove: () -> Unit,
) {
    val small = MaterialTheme.typography.bodySmall
    val colors = MaterialTheme.colorScheme
    val quantity = row.quantityAmount?.let { amount -> row.quantityUnit?.let { unit -> runCatching { Quantity(amount, BaseUnit.valueOf(unit)) }.getOrNull() } }
    val price = row.priceCents?.let(::Cents)
    val onOffer = row.regularPriceCents != null && price != null && row.regularPriceCents > price.value
    Column(Modifier.fillMaxWidth().clickable(onClickLabel = if (open) "Weniger zeigen" else "Mehr zeigen", onClick = onToggle)) {
        Line()
        Row(Modifier.padding(top = 14.dp, bottom = if (open) 8.dp else 14.dp)) {
            ProductImage(row.imageUrl)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(row.name, style = productStyle, maxLines = if (open) 4 else 3, overflow = TextOverflow.Ellipsis)
                val scope = row.scope?.let(PriceScope::parse)
                val chain = Chain.entries.firstOrNull { it.name == row.chain }
                Quiet(listOfNotNull(chainName(row.chain), quantity?.label()).joinToString())
                if (open) scopeNote(chain, scope)?.let { Quiet(it) }
                promoNote(row.promoText, onLabel = onOffer)?.let { Text(it, style = small) }
                availabilityNote(chain, scope, row.available != false)?.let { Quiet(it) }
                if (outdated) {
                    val seen = row.lastSeenAtEpochMs?.let { formatLocal(Instant.fromEpochMilliseconds(it)) } ?: "unbekannt"
                    Text("Preis vom $seen", style = small, color = colors.error)
                }
                if (!open) {
                    stats?.headline?.let { Text(it.text, style = small, fontWeight = FontWeight.SemiBold, color = if (it.cheaper) cheaperColor else colors.error) }
                    alertLabel(row)?.let { AlertLabel(it) }
                }
            }
            Column(Modifier.padding(start = 12.dp), horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Price(price, offer = onOffer)
                row.regularPriceCents?.let { Quiet("statt ${Cents(it).format()}") }
                price?.let { quantity?.unitPrice(it) }?.let { Quiet(it.format()) }
                if (!open && row.count > 1) row.lineTotal?.let { Text("${row.count} Stk. ${it.format()}", style = small, fontWeight = FontWeight.SemiBold) }
            }
            Icon(if (open) Icons.Up else Icons.Down, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.padding(start = 8.dp, top = 2.dp).size(22.dp))
        }
        if (open) {
            CountAndTotal(row, onCount)
            stats?.let { ItemHistory(it) }
            source?.let { HistorySourceNote(it) }
            // wraps on narrow phones and with large text
            FlowRow(Modifier.fillMaxWidth().padding(bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                Link(alertLabel(row) ?: "Preisalarm", icon = Icons.Bell, onClick = onAlert)
                ShopLink(row.webUrl)
                Link("Entfernen", color = colors.error, onClick = onRemove)
            }
        }
    }
}

@Composable
private fun AlertLabel(text: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Icon(Icons.Bell, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 1.dp).size(17.dp))
        Quiet(text)
    }
}

/** "− 6 +" and what that many cost, with the multi-buy deal they reach. */
@Composable
private fun CountAndTotal(row: BasketRow, onCount: (delta: Int) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedIconButton(onClick = { onCount(-1) }, enabled = row.count > 1, shape = MaterialTheme.shapes.small) { Icon(Icons.Minus, contentDescription = "Ein Stück weniger") }
        Text("${row.count}", textAlign = TextAlign.Center, style = MaterialTheme.typography.titleMedium, modifier = Modifier.widthIn(min = 32.dp).padding(horizontal = 4.dp))
        OutlinedIconButton(onClick = { onCount(1) }, enabled = row.count < 99, shape = MaterialTheme.shapes.small) { Icon(Icons.Plus, contentDescription = "Ein Stück mehr") }
        val total = row.lineTotal ?: return@Row
        if (row.count == 1) return@Row
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.End) {
            Text("zusammen ${total.format()}", style = productStyle)
            val regular = Cents(row.priceCents!! * row.count)
            if (total < regular) {
                Quiet("statt ${regular.format()}")
            }
        }
    }
}

/** The price alarm in a few words; null when none is set. */
private fun alertLabel(row: BasketRow): String? {
    val target = row.targetPriceCents?.let { Cents(it).format().replace(' ', '\u00A0') } // no line break after the €
    return when {
        target != null && row.targetReached -> "Alarm: $target erreicht"
        target != null -> "Alarm bis $target"
        row.alertMode == AlertMode.DROPS_ONLY.name -> "Meldet nur, wenn es günstiger wird"
        else -> null
    }
}

/** "Sag mir, wenn es unter … kostet", and what else to report for this product. */
@Composable
internal fun PriceAlertDialog(row: BasketRow, onSave: (AlertChoice) -> Unit, onDismiss: () -> Unit) {
    var text by rememberSaveable(row.productKey) { mutableStateOf(row.targetPriceCents?.let { Cents(it).format().removePrefix("€ ") }.orEmpty()) }
    var mode by rememberSaveable(row.productKey) { mutableStateOf(AlertMode.entries.firstOrNull { it.name == row.alertMode } ?: AlertMode.ANY_CHANGE) }
    val choice = AlertInput.choice(text, mode)
    val now = row.multiBuy?.pricePerItem ?: row.priceCents?.let(::Cents)
    val hint = when {
        choice == null -> "Bitte einen Preis wie 1,49 eingeben."
        choice.target == null -> "Leer lassen für keinen Alarm."
        now != null && row.available != false && now <= choice.target ->
            "Kostet schon jetzt ${now.format()}. Körb meldet sich erst, wenn der Preis steigt und dann wieder so weit fällt."
        else -> "Körb meldet sich, sobald es höchstens so viel kostet. Mengenaktionen zählen mit ihrem Preis je Stück."
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Preisalarm") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(row.name + (row.priceCents?.let { ", jetzt ${Cents(it).format()}" } ?: ""), style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text("Höchstpreis") },
                    prefix = { Text("€ ") },
                    supportingText = { Text(hint) },
                    isError = choice == null,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                )
                Text("Außerdem melden:", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
                listOf(
                    AlertMode.ANY_CHANGE to "jede Preisänderung",
                    AlertMode.DROPS_ONLY to "nur, wenn es günstiger wird",
                    AlertMode.BELOW_TARGET to "nichts, nur den Preisalarm",
                ).forEach { (option, label) ->
                    val enabled = option != AlertMode.BELOW_TARGET || text.isNotBlank()
                    Row(Modifier.fillMaxWidth().clickable(enabled = enabled) { mode = option }, verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = (choice?.mode ?: mode) == option, onClick = { mode = option }, enabled = enabled)
                        Text(label)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { choice?.let(onSave) }, enabled = choice != null) { Text("Speichern") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Abbrechen") } },
    )
}
