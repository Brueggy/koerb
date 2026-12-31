package at.koerb.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import at.koerb.model.Cents

// The pieces that every screen is made of. Things that belong together stand between two thin lines, like on a receipt.

@Composable
internal fun Line() = HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

/** Less important than what stands beside it. */
@Composable
internal fun Quiet(text: String, modifier: Modifier = Modifier, style: TextStyle = MaterialTheme.typography.bodySmall, textAlign: TextAlign? = null) =
    Text(text, modifier = modifier, style = style, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = textAlign)

@Composable
internal fun ScreenTitle(text: String, actions: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(top = 12.dp).heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f).semantics { heading() })
        actions()
    }
}

/** The way back and what is shown here. Tapping either goes back. */
@Composable
internal fun BackTitle(title: String, onBack: () -> Unit, backTo: String, below: String? = null) {
    Row(
        Modifier.fillMaxWidth().clickable(onClickLabel = backTo, role = Role.Button, onClick = onBack).heightIn(min = 48.dp).padding(vertical = 10.dp),
    ) {
        Icon(Icons.Back, contentDescription = backTo, modifier = Modifier.padding(top = 2.dp, end = 8.dp).size(24.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.headlineSmall)
            below?.let { Quiet(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 2.dp)) }
        }
    }
}

/** A price to compare at a glance; [offer] prints it on a yellow label. */
@Composable
internal fun Price(price: Cents?, offer: Boolean = false) = PriceTag(price?.format() ?: "–", priceStyle, offer)

@Composable
internal fun PriceTag(text: String, style: TextStyle, offer: Boolean) {
    if (!offer) return Text(text, style = style, maxLines = 1, softWrap = false)
    Text(
        text,
        style = style,
        color = onPriceTagColor,
        maxLines = 1,
        softWrap = false,
        modifier = Modifier.background(priceTagColor, RoundedCornerShape(4.dp)).padding(horizontal = 7.dp, vertical = 1.dp),
    )
}

/** Puts a product into the basket or takes it out. */
@Composable
internal fun BasketButton(name: String, inBasket: Boolean, onToggle: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(8.dp)
    Box(
        Modifier.toggleable(inBasket, role = Role.Checkbox, onValueChange = { onToggle() }).semantics { contentDescription = "Im Korb: $name" }.size(48.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(38.dp).let { if (inBasket) it.background(colors.primary, shape) else it.border(1.5.dp, colors.primary, shape) },
            contentAlignment = Alignment.Center,
        ) {
            Icon(if (inBasket) Icons.Check else Icons.Plus, contentDescription = null, tint = if (inBasket) colors.onPrimary else colors.primary, modifier = Modifier.size(22.dp))
        }
    }
}

/** Text to tap that starts where the other text does, unlike a TextButton. */
@Composable
internal fun Link(text: String, icon: ImageVector? = null, color: Color = MaterialTheme.colorScheme.primary, onClick: () -> Unit) {
    Row(
        Modifier.clickable(role = Role.Button, onClick = onClick).heightIn(min = 44.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        icon?.let { Icon(it, contentDescription = null, tint = color, modifier = Modifier.size(20.dp)) }
        Text(text, style = MaterialTheme.typography.labelLarge, color = color)
    }
}

/** A shop without a price to show, and why. */
@Composable
internal fun ShopLine(name: String, text: String) {
    Column {
        Line()
        Row(Modifier.fillMaxWidth().padding(vertical = 13.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(name, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Quiet(text, modifier = Modifier.weight(1f).padding(top = 2.dp), textAlign = TextAlign.End)
        }
    }
}

/** How something works, for those who want to know: closed until tapped. */
@Composable
internal fun Explanation(title: String, text: String) {
    var open by rememberSaveable(title) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        Link(title, icon = if (open) Icons.Up else Icons.Down, color = MaterialTheme.colorScheme.onSurfaceVariant) { open = !open }
        if (open) Quiet(text, modifier = Modifier.padding(bottom = 12.dp))
    }
}

/** Little room beside a product: a narrow phone or large text. The buttons then go below the price. */
@Composable
internal fun isTight(): Boolean {
    val density = LocalDensity.current
    return LocalWindowInfo.current.containerSize.width / density.density / density.fontScale < 350
}
