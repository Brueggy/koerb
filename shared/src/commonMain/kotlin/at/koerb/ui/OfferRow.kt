package at.koerb.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import at.koerb.model.Offer
import at.koerb.model.Product

/**
 * A chain's offer between two lines. [title] is what tells it from its neighbours: the product in a list of one chain, the
 * chain in a list of one product. [notes] go below it. Tapping compares its price in every chain when [onCompare] is
 * given, otherwise there is a link to the shop.
 */
@Composable
internal fun OfferRow(
    offer: Offer,
    title: String,
    notes: List<String>,
    inBasket: Boolean,
    onToggleBasket: (Offer) -> Unit,
    isNew: Boolean = false,
    percent: Int? = null,
    onCompare: ((Offer) -> Unit)? = null,
) {
    val small = MaterialTheme.typography.bodySmall
    val tight = isTight()
    val button = @Composable { BasketButton(offer.product.name, inBasket) { onToggleBasket(offer) } }
    Column(Modifier.fillMaxWidth().let { if (onCompare != null) it.clickable(onClickLabel = "Preise vergleichen") { onCompare(offer) } else it }) {
        Line()
        Row(Modifier.padding(top = 14.dp, bottom = if (onCompare != null) 14.dp else 4.dp)) {
            ProductImage(offer.product.imageUrl)
            Column(Modifier.weight(1f).padding(bottom = if (offer.product.webUrl == null) 10.dp else 0.dp), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(title, style = productStyle, maxLines = 4, overflow = TextOverflow.Ellipsis)
                notes.forEach { Quiet(it) }
                if (isNew) Text("neu", style = small, color = cheaperColor, fontWeight = FontWeight.SemiBold)
                promoNote(offer.promoText, onLabel = offer.isPromo)?.let { Text(it, style = small) }
                availabilityNote(offer.product.key.chain, offer.scope, offer.available)?.let { Quiet(it) }
                if (onCompare == null) ShopLink(offer.product.webUrl)
            }
            Column(Modifier.padding(start = 12.dp), horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Price(offer.price, offer = offer.isPromo)
                if (offer.isPromo) offer.regularPrice?.let { Quiet("statt ${it.format()}") }
                percent?.let { Quiet("−$it\u00A0%") }
                offer.unitPrice?.let { Quiet(it.format()) }
                offer.multiBuy?.let { deal ->
                    PriceTag("ab ${deal.quantity} je ${deal.pricePerItem.format()}", small.copy(fontWeight = FontWeight.SemiBold), offer = true)
                    offer.bestUnitPrice?.let { Quiet(it.format()) }
                }
                if (tight) button()
            }
            // the button's own margin is part of the space beside it
            if (!tight) Column(Modifier.padding(start = 8.dp)) { button() }
        }
    }
}

internal val productStyle @Composable get() = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold)

/** What the shop says about its offer; not a bare "Aktion" when the yellow label and the old price show that already. */
internal fun promoNote(text: String?, onLabel: Boolean): String? = text?.takeUnless { onLabel && it.equals("Aktion", ignoreCase = true) }

/** With the brand, where the name leaves it out. */
internal fun fullName(name: String, brand: String?): String =
    listOfNotNull(brand?.takeUnless { name.contains(it, ignoreCase = true) }, name).joinToString(" ")

internal fun fullName(product: Product): String = fullName(product.name, product.brand)
