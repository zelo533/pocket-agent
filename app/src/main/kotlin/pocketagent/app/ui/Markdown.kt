package pocketagent.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

sealed interface Md {
    data class Heading(val level: Int, val text: String) : Md
    data class Paragraph(val text: String) : Md
    data class Item(val depth: Int, val marker: String, val text: String) : Md
    data class Quote(val text: String) : Md
    data class Code(val language: String, val text: String) : Md
    data class Table(val rows: List<List<String>>) : Md
    data object Rule : Md
}

private val item = Regex("^(\\s*)([-*+]|\\d{1,3}[.)])\\s+(.*)$")
private val heading = Regex("^(#{1,6})\\s+(.*)$")

/** Reads text that may still be arriving: an unclosed code block is shown as code. */
fun parseMarkdown(text: String): List<Md> {
    val out = ArrayList<Md>()
    val para = StringBuilder()
    fun flush() { if (para.isNotBlank()) out += Md.Paragraph(para.toString().trim()); para.clear() }
    val lines = text.lines()
    var i = 0
    while (i < lines.size) {
        val l = lines[i]
        val t = l.trim()
        val h = heading.find(t)
        val li = item.find(l)
        when {
            t.startsWith("```") -> {
                flush()
                val body = ArrayList<String>()
                i++
                while (i < lines.size && !lines[i].trim().startsWith("```")) body += lines[i++]
                out += Md.Code(t.removePrefix("```").trim(), body.joinToString("\n"))
            }
            t.isEmpty() -> flush()
            h != null -> { flush(); out += Md.Heading(h.groupValues[1].length, h.groupValues[2]) }
            t == "---" || t == "***" -> { flush(); out += Md.Rule }
            t.startsWith(">") -> { flush(); out += Md.Quote(t.removePrefix(">").trim()) }
            t.startsWith("|") && t.endsWith("|") && t.length > 2 -> {
                flush()
                val rows = ArrayList<List<String>>()
                while (i < lines.size && lines[i].trim().startsWith("|")) {
                    val cells = lines[i].trim().trim('|').split("|").map { it.trim() }
                    if (!cells.all { c -> c.isNotEmpty() && c.all { it in "-: " } }) rows += cells
                    i++
                }
                i--
                out += Md.Table(rows)
            }
            li != null -> {
                flush()
                val m = li.groupValues[2]
                out += Md.Item(li.groupValues[1].replace("\t", "  ").length / 2, if (m[0].isDigit()) m else "•", li.groupValues[3])
            }
            else -> { if (para.isNotEmpty()) para.append('\n'); para.append(t) }
        }
        i++
    }
    flush()
    return out
}

private val inline = Regex("`([^`]+)`|\\*\\*(.+?)\\*\\*|(?<![\\w*])\\*([^*\\s][^*]*?)\\*(?!\\w)|~~(.+?)~~|\\[([^\\]]+)]\\((https?://[^)\\s]+)\\)|(https?://[^\\s)>\\]]+)")

fun inlineText(s: String, code: Color, codeBack: Color, link: Color): AnnotatedString = buildAnnotatedString {
    var at = 0
    for (m in inline.findAll(s)) {
        append(s.substring(at, m.range.first))
        val g = m.groupValues
        val style = TextLinkStyles(SpanStyle(color = link, textDecoration = TextDecoration.Underline))
        when {
            g[1].isNotEmpty() -> withStyle(SpanStyle(fontFamily = Mono, fontSize = 0.9.em(), color = code, background = codeBack)) { append(g[1]) }
            g[2].isNotEmpty() -> withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(inlineText(g[2], code, codeBack, link)) }
            g[3].isNotEmpty() -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { append(g[3]) }
            g[4].isNotEmpty() -> withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) { append(g[4]) }
            g[6].isNotEmpty() -> withLink(LinkAnnotation.Url(g[6], style)) { append(g[5]) }
            else -> withLink(LinkAnnotation.Url(g[7], style)) { append(g[7]) }
        }
        at = m.range.last + 1
    }
    append(s.substring(at))
}

private fun Double.em() = androidx.compose.ui.unit.TextUnit(toFloat(), androidx.compose.ui.unit.TextUnitType.Em)

@Composable
fun Markdown(text: String, modifier: Modifier = Modifier) {
    val blocks = remember(text) { parseMarkdown(text) }
    val c = MaterialTheme.colorScheme
    val t = MaterialTheme.typography
    @Composable fun rich(s: String) = remember(s, c) { inlineText(s, c.onSurface, c.surfaceContainerHighest, c.primary) }
    SelectionContainer(modifier) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            blocks.forEach { b ->
                when (b) {
                    is Md.Heading -> Text(rich(b.text), style = if (b.level <= 2) t.titleLarge else t.titleMedium, modifier = Modifier.padding(top = 4.dp))
                    is Md.Paragraph -> Text(rich(b.text), style = t.bodyLarge)
                    is Md.Item -> Row(Modifier.padding(start = (b.depth * 18).dp)) {
                        Text(b.marker, style = t.bodyLarge, color = c.onSurfaceVariant, modifier = Modifier.widthIn(min = 20.dp).padding(end = 6.dp))
                        Text(rich(b.text), style = t.bodyLarge)
                    }
                    is Md.Quote -> Row(Modifier.height(IntrinsicSize.Min)) {
                        Box(Modifier.width(3.dp).fillMaxHeight().background(c.outlineVariant))
                        Text(rich(b.text), style = t.bodyLarge, color = c.onSurfaceVariant, modifier = Modifier.padding(start = 12.dp))
                    }
                    is Md.Code -> CodeBlock(b.language, b.text)
                    is Md.Table -> Column(Modifier.horizontalScroll(rememberScrollState()).border(1.dp, c.outlineVariant, MaterialTheme.shapes.small)) {
                        b.rows.forEachIndexed { n, r ->
                            Row { r.forEach { Text(rich(it), style = t.bodyMedium, fontWeight = if (n == 0) FontWeight.SemiBold else null, modifier = Modifier.width(132.dp).padding(10.dp, 8.dp)) } }
                            if (n < b.rows.lastIndex) HorizontalDivider(Modifier.width((132 * r.size).dp), color = c.outlineVariant)
                        }
                    }
                    Md.Rule -> HorizontalDivider(color = c.outlineVariant)
                }
            }
        }
    }
}

@Composable
fun CodeBlock(language: String, text: String) {
    val c = MaterialTheme.colorScheme
    val x = extra
    Column(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium).background(c.surfaceContainerLow).border(1.dp, c.outlineVariant, MaterialTheme.shapes.medium)) {
        Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(language.ifEmpty { "text" }, style = MaterialTheme.typography.labelMedium, color = c.onSurfaceVariant, modifier = Modifier.weight(1f))
            CopyButton(text)
        }
        Text(
            remember(text, x) { highlight(text, x) }, fontFamily = Mono, fontSize = 13.sp, lineHeight = 19.sp, softWrap = false,
            modifier = Modifier.horizontalScroll(rememberScrollState()).padding(start = 14.dp, end = 14.dp, bottom = 14.dp),
        )
    }
}

private val tokens = Regex(
    "(\"(?:\\\\.|[^\"\\\\\\n])*\"|'(?:\\\\.|[^'\\\\\\n])*'|`[^`]*`)|((?://|#(?![0-9a-fA-F]{3,8}\\b))[^\\n]*|/\\*[\\s\\S]*?\\*/)|\\b(\\d[\\w.]*)\\b|" +
        "\\b(abstract|and|as|async|await|break|case|catch|class|const|continue|def|do|elif|else|enum|except|export|extends|false|False|final|finally|fn|for|from|fun|func|function|if|impl|import|in|interface|is|lambda|let|match|mut|new|nil|None|not|null|object|or|override|package|private|pub|public|raise|return|self|static|struct|super|suspend|switch|this|throw|true|True|try|type|use|val|var|void|when|while|with|yield)\\b"
)

/** Colours strings, comments, numbers and common keywords; enough to read code in any language. */
fun highlight(text: String, x: Extra): AnnotatedString = buildAnnotatedString {
    append(text)
    if (text.length > 20_000) return@buildAnnotatedString
    tokens.findAll(text).forEach { m ->
        val color = when {
            m.groups[1] != null -> x.string
            m.groups[2] != null -> x.comment
            m.groups[3] != null -> x.number
            else -> x.keyword
        }
        addStyle(SpanStyle(color = color), m.range.first, m.range.last + 1)
    }
}
