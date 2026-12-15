package pocketagent.app.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/** One small line set, so every icon has the same weight and no icon library is needed. */
object Icons {
    private fun icon(name: String, vararg d: String) = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
        d.forEach { addPath(addPathNodes(it), stroke = SolidColor(Color.Black), strokeLineWidth = 1.8f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) }
    }.build()

    val Menu = icon("menu", "M4 7h16", "M4 12h10", "M4 17h16")
    val Plus = icon("plus", "M12 5v14", "M5 12h14")
    val Send = icon("send", "M12 19V5", "M6 11l6-6 6 6")
    val Stop = icon("stop", "M8 8h8v8h-8z")
    val Back = icon("back", "M15 5l-7 7 7 7")
    val Next = icon("next", "M9 5l7 7-7 7")
    val Down = icon("down", "M6 9l6 6 6-6")
    val Check = icon("check", "M5 12.5l4.5 4.5L19 7.5")
    val Close = icon("close", "M6 6l12 12", "M18 6L6 18")
    val Copy = icon("copy", "M9 9h10v11H9z", "M15 9V4H5v11h4")
    val Trash = icon("trash", "M5 7h14", "M10 7V4h4v3", "M7 7l1 13h8l1-13")
    val File = icon("file", "M6 3h8l4 4v14H6z", "M14 3v4h4")
    val Edit = icon("edit", "M4 20l1-4L16 5l3 3L8 19z")
    val Search = icon("search", "M11 5a6 6 0 1 0 0 12a6 6 0 1 0 0-12", "M15.5 15.5L20 20")
    val Terminal = icon("terminal", "M5 7l5 5-5 5", "M12 17h7")
    val Phone = icon("phone", "M8 3h8v18H8z", "M11 18h2")
    val Server = icon("server", "M4 5h16v6H4z", "M4 13h16v6H4z", "M7.5 8h.01", "M7.5 16h.01")
    val Cloud = icon("cloud", "M7 18a4 4 0 0 1-.5-8A5.5 5.5 0 0 1 17 9a4.5 4.5 0 0 1 0 9z")
    val Puzzle = icon("puzzle", "M5 8h4a2 2 0 1 1 4 0h5v4a2 2 0 1 1 0 4v4H5z")
    val Shield = icon("shield", "M12 3l7 3v5c0 5-3 8-7 10c-4-2-7-5-7-10V6z")
    val Sliders = icon("sliders", "M4 8h9", "M17 8h3", "M15 6v4", "M4 16h3", "M11 16h9", "M9 14v4")
    val Spark = icon("spark", "M12 4v5", "M12 15v5", "M4 12h5", "M15 12h5")
    val Warning = icon("warning", "M12 4l9 16H3z", "M12 10v4", "M12 17h.01")
}
