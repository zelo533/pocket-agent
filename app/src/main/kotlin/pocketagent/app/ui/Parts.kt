package pocketagent.app.ui

import android.content.ClipData
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import pocketagent.app.LiveTool
import pocketagent.app.ToolState
import pocketagent.tools.Change
import pocketagent.tools.DiffLine
import pocketagent.tools.Preview

@Composable
fun Tap(icon: ImageVector, label: String, modifier: Modifier = Modifier, tint: Color = MaterialTheme.colorScheme.onSurfaceVariant, enabled: Boolean = true, onClick: () -> Unit) =
    IconButton(onClick, modifier, enabled) { Icon(icon, label, Modifier.size(22.dp), tint = if (enabled) tint else tint.copy(alpha = 0.4f)) }

@Composable
fun CopyButton(text: String) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var done by remember { mutableStateOf(false) }
    Tap(if (done) Icons.Check else Icons.Copy, if (done) "Copied" else "Copy", tint = if (done) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant) {
        scope.launch {
            clipboard.setClipEntry(ClipData.newPlainText("code", text).toClipEntry())
            done = true; delay(1500); done = false
        }
    }
}

@Composable
fun DiffView(lines: List<DiffLine>, modifier: Modifier = Modifier) {
    val c = MaterialTheme.colorScheme
    val x = extra
    if (lines.isEmpty()) { Text("No changes.", style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, modifier = modifier.padding(12.dp)); return }
    val digits = (lines.maxOf { maxOf(it.oldNumber ?: 0, it.newNumber ?: 0) }).toString().length
    Column(modifier.horizontalScroll(rememberScrollState()).width(IntrinsicSize.Max)) {
        lines.take(400).forEach { l ->
            val (mark, color, back) = when (l.change) {
                Change.Added -> Triple("+", x.added, x.addedBack)
                Change.Removed -> Triple("-", x.removed, x.removedBack)
                Change.Gap -> Triple(" ", c.onSurfaceVariant, c.surfaceContainerHigh)
                Change.Same -> Triple(" ", c.onSurface, Color.Transparent)
            }
            Row(Modifier.fillMaxWidth().background(back).padding(horizontal = 10.dp, vertical = 1.dp)) {
                Text(if (l.change == Change.Gap) "⋯" else (l.newNumber ?: l.oldNumber ?: "").toString().padStart(digits), fontFamily = Mono, fontSize = 12.sp, lineHeight = 18.sp, color = c.onSurfaceVariant.copy(alpha = 0.7f), softWrap = false)
                Text(" $mark ${l.text}", fontFamily = Mono, fontSize = 12.sp, lineHeight = 18.sp, color = color, softWrap = false)
            }
        }
        if (lines.size > 400) Text("${lines.size - 400} more lines", style = MaterialTheme.typography.labelMedium, color = c.onSurfaceVariant, modifier = Modifier.padding(10.dp, 6.dp))
    }
}

@Composable
fun PreviewBox(p: Preview, maxHeight: Int = 280) {
    val c = MaterialTheme.colorScheme
    Box(Modifier.fillMaxWidth().heightIn(max = maxHeight.dp).clip(MaterialTheme.shapes.small).background(c.surfaceContainerLowest).verticalScroll(rememberScrollState())) {
        when (p) {
            is Preview.Diff -> DiffView(p.lines, Modifier.padding(vertical = 6.dp))
            is Preview.Command -> Text(p.command, fontFamily = Mono, fontSize = 13.sp, lineHeight = 19.sp, modifier = Modifier.padding(12.dp))
            is Preview.Plain -> Text(p.text, fontFamily = Mono, fontSize = 13.sp, lineHeight = 19.sp, modifier = Modifier.padding(12.dp))
        }
    }
}

fun toolIcon(name: String) = when (name) {
    "read" -> Icons.File; "write", "edit" -> Icons.Edit; "glob", "grep" -> Icons.Search; "bash" -> Icons.Terminal
    "web" -> Icons.Cloud; "skill" -> Icons.Spark
    "screen", "tap", "type", "scroll", "press", "open_app", "notifications", "sms_read", "sms_send", "contacts", "calendar", "calendar_add", "location", "copy" -> Icons.Phone
    else -> Icons.Puzzle
}

/** One line per call; a tap shows what it did. */
@Composable
fun ToolRow(t: LiveTool) {
    val c = MaterialTheme.colorScheme
    var open by remember(t.id) { mutableStateOf(false) }
    val detail = t.preview != null || t.output.isNotBlank()
    val turn by animateFloatAsState(if (open) 180f else 0f, label = "turn")
    Column(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium).background(c.surfaceContainerLow)) {
        Row(
            Modifier.fillMaxWidth().clickable(enabled = detail, role = Role.Button, onClickLabel = if (open) "Hide details" else "Show details") { open = !open }.heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(toolIcon(t.name), null, Modifier.size(18.dp), tint = if (t.state == ToolState.Failed) c.error else c.onSurfaceVariant)
            Text(t.title, style = MaterialTheme.typography.bodyMedium, fontFamily = if (t.name == "bash") Mono else null, maxLines = if (open) 6 else 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(horizontal = 10.dp))
            (t.preview as? Preview.Diff)?.let { d ->
                Text("+${d.lines.count { it.change == Change.Added }}", style = MaterialTheme.typography.labelMedium, color = extra.added)
                Text(" -${d.lines.count { it.change == Change.Removed }}", style = MaterialTheme.typography.labelMedium, color = extra.removed, modifier = Modifier.padding(end = 8.dp))
            }
            when (t.state) {
                ToolState.Composing, ToolState.Running -> Pulse()
                ToolState.Waiting -> Text("Waiting", style = MaterialTheme.typography.labelMedium, color = extra.warn)
                ToolState.Failed -> Text("Failed", style = MaterialTheme.typography.labelMedium, color = c.error)
                ToolState.Done -> if (detail) Icon(Icons.Down, null, Modifier.size(16.dp).rotate(turn), tint = c.onSurfaceVariant)
            }
        }
        AnimatedVisibility(open) {
            Column(Modifier.padding(start = 10.dp, end = 10.dp, bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                t.preview?.let { PreviewBox(it) }
                if (t.output.isNotBlank() && t.preview !is Preview.Diff) PreviewBox(Preview.Plain(t.output.take(8_000)))
            }
        }
    }
}

@Composable
fun Pulse(modifier: Modifier = Modifier) {
    val a by rememberInfiniteTransition(label = "pulse").animateFloat(0.25f, 1f, infiniteRepeatable(tween(700, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "alpha")
    Box(modifier.size(8.dp).alpha(a).background(MaterialTheme.colorScheme.primary, CircleShape))
}

@Composable
fun Choice(selected: Boolean, title: String, about: String, icon: ImageVector? = null, trailing: @Composable (() -> Unit)? = null, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val line by animateColorAsState(if (selected) c.primary else c.outlineVariant, label = "line")
    Row(
        Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium).border(if (selected) 1.5.dp else 1.dp, line, MaterialTheme.shapes.medium)
            .clickable(role = Role.RadioButton, onClick = onClick).padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        icon?.let { Icon(it, null, Modifier.padding(end = 14.dp).size(22.dp), tint = if (selected) c.primary else c.onSurfaceVariant) }
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            if (about.isNotEmpty()) Text(about, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
        }
        trailing?.invoke()
    }
}

@Composable
fun SwitchRow(title: String, about: String, on: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(enabled, role = Role.Switch) { onChange(!on) }.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 16.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            Text(about, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(on, null, enabled = enabled)
    }
}
