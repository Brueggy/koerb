package at.koerb.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/** The app's own icons: lines of one width on a 24 × 24 grid. */
internal object Icons {
    val Search = lines("Search", circle(11f, 11f, 6.5f) + "M16 16l5 5")
    val Basket = lines("Basket", "M3 10h18l-2 10H5zM7.5 10L11 4M16.5 10L13 4")
    val Tag = lines("Tag", "M4 4h8l8.5 8.5-8 8L4 12z" + circle(8.3f, 8.3f, 1.2f))
    val Settings = lines("Settings", "M4 7h9M17 7h3M4 17h3M11 17h9" + circle(15f, 7f, 2f) + circle(9f, 17f, 2f))
    val Barcode = lines("Barcode", "M4 6v12M7.5 6v12M11 6v12M13.5 6v12M17 6v12M20 6v12")
    val Camera = lines("Camera", "M4 8h3.5L9 5.5h6L16.5 8H20v11H4z" + circle(12f, 13f, 3.5f))
    val Receipt = lines("Receipt", "M6 3.5h12v17l-3-2-3 2-3-2-3 2zM9 8.5h6M9 12.5h6")
    val Bell = lines("Bell", "M6 17v-6a6 6 0 0 1 12 0v6l1.5 1.5h-15zM10 21h4")
    val Back = lines("Back", "M14.5 5l-7 7 7 7")
    val Down = lines("Down", "M6 9.5l6 6 6-6")
    val Up = lines("Up", "M6 15l6-6 6 6")
    val Check = lines("Check", "M5 12.5l4.5 4.5L19 7.5")
    val Plus = lines("Plus", "M12 5v14M5 12h14")
    val Minus = lines("Minus", "M5 12h14")
    val Close = lines("Close", "M6 6l12 12M18 6L6 18")
    val Sort = lines("Sort", "M8 5v14M4.5 15.5L8 19l3.5-3.5M16 19V5M12.5 8.5L16 5l3.5 3.5")

    private fun circle(x: Float, y: Float, r: Float) = "M${x - r} ${y}a$r $r 0 1 0 ${2 * r} 0a$r $r 0 1 0 ${-2 * r} 0z"

    private fun lines(name: String, path: String): ImageVector =
        ImageVector.Builder(name, defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f)
            .addPath(
                addPathNodes(path),
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.8f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            )
            .build()
}
