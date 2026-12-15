package pocketagent.app.ui

import androidx.compose.animation.*
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import pocketagent.agent.*
import pocketagent.app.LiveTool
import pocketagent.app.Run
import pocketagent.app.ToolState
import pocketagent.app.parts
import pocketagent.llm.*
import pocketagent.tools.Preview
import pocketagent.tools.diffLines

sealed interface ChatItem {
    val key: String
    data class User(override val key: String, val text: String) : ChatItem
    data class Answer(override val key: String, val text: String) : ChatItem
    data class Thought(override val key: String, val text: String) : ChatItem
    data class Call(override val key: String, val tool: LiveTool) : ChatItem
}

private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull

private fun storedTool(u: Block.ToolUse, r: Block.ToolResult?): LiveTool {
    val path = u.input.str("path")
    val title = when (u.name) {
        "read" -> "Read $path"; "write" -> "Write $path"; "edit" -> "Edit $path"
        "glob" -> "Find ${u.input.str("pattern")}"; "grep" -> "Search ${u.input.str("pattern")}"
        "bash" -> u.input.str("command").orEmpty(); "web" -> "Open ${u.input.str("url")}"
        else -> u.name.replace('_', ' ').replaceFirstChar { it.uppercase() }
    }
    val preview = when (u.name) {
        "edit" -> Preview.Diff(path.orEmpty(), diffLines(u.input.str("old").orEmpty(), u.input.str("new").orEmpty()))
        "write" -> Preview.Diff(path.orEmpty(), diffLines("", u.input.str("content").orEmpty()))
        "bash" -> Preview.Command(title)
        else -> null
    }
    val state = when { r == null -> ToolState.Running; r.isError -> ToolState.Failed; else -> ToolState.Done }
    return LiveTool(u.id, u.name, title, state, preview.takeUnless { r?.isError == true && u.name != "bash" }, r?.content.orEmpty())
}

fun chatItems(session: Session, run: Run?): List<ChatItem> = buildList {
    val results = session.messages.flatMap { it.blocks }.filterIsInstance<Block.ToolResult>().associateBy { it.id }
    session.messages.forEachIndexed { i, m ->
        m.blocks.forEachIndexed { j, b ->
            val key = "$i-$j"
            when (b) {
                is Block.Text -> add(if (m.role == Role.User) ChatItem.User(key, b.text) else ChatItem.Answer(key, b.text))
                is Block.Thinking -> if (b.text.isNotBlank()) add(ChatItem.Thought(key, b.text))
                is Block.ToolUse -> add(ChatItem.Call("call-${b.id}-$key", storedTool(b, results[b.id])))
                is Block.ToolResult -> {}
            }
        }
    }
    if (run != null && run.sessionId == session.id) {
        if (run.thinking.isNotBlank()) add(ChatItem.Thought("live-thought", run.thinking))
        if (run.text.isNotBlank()) add(ChatItem.Answer("live-text", run.text))
        run.tools.forEach { add(ChatItem.Call("live-${it.id}", it)) }
    }
}

@Composable
fun ChatScreen(session: Session, onMenu: (() -> Unit)?, onNew: () -> Unit, onSettings: (Page) -> Unit, modifier: Modifier = Modifier) {
    val parts = LocalContext.current.parts
    val running by parts.runner.run.collectAsStateWithLifecycle()
    val failures by parts.runner.failures.collectAsStateWithLifecycle()
    val settings by parts.settings.settings.collectAsStateWithLifecycle()
    val plugins by parts.plugins.plugins.collectAsStateWithLifecycle()
    val run = running?.takeIf { it.sessionId == session.id }
    val items = remember(session.messages, run) { chatItems(session, run) }
    val list = rememberLazyListState()
    val dragged by list.interactionSource.collectIsDraggedAsState()
    var follow by remember(session.id) { mutableStateOf(true) }
    val c = MaterialTheme.colorScheme

    // Follow new text, but leave the list alone once the person scrolls up.
    LaunchedEffect(dragged, list.canScrollForward) { if (dragged) follow = !list.canScrollForward else if (!list.canScrollForward) follow = true }
    LaunchedEffect(items, run?.status, run?.approval) { if (follow && items.isNotEmpty()) list.scrollToItem(items.size + 1) }

    Column(modifier.fillMaxSize().background(c.background).imePadding()) {
        Row(Modifier.fillMaxWidth().statusBarsPadding().height(56.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (onMenu != null) Tap(Icons.Menu, "Conversations", onClick = onMenu) else Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f).padding(horizontal = 4.dp)) {
                Text(session.title.ifEmpty { "New conversation" }, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val used = session.usage.input + session.usage.output
                Text(settings.provider.name + if (used > 0) " · ${compact(used)} tokens" else "", style = MaterialTheme.typography.labelMedium, color = c.onSurfaceVariant, maxLines = 1)
            }
            Tap(Icons.Plus, "New conversation", onClick = onNew)
        }
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
            if (items.isEmpty() && run == null) Welcome { parts.runner.send(session, it) }
            else LazyColumn(Modifier.widthIn(max = 760.dp).fillMaxSize(), list, PaddingValues(16.dp, 8.dp, 16.dp, 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                items(items, key = { it.key }, contentType = { it::class }) { item ->
                    when (item) {
                        is ChatItem.User -> Box(Modifier.fillMaxWidth().padding(top = 8.dp), contentAlignment = Alignment.CenterEnd) {
                            Text(item.text, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(start = 48.dp).background(c.surfaceContainerHigh, RoundedCornerShape(20.dp, 20.dp, 6.dp, 20.dp)).padding(16.dp, 11.dp))
                        }
                        is ChatItem.Answer -> Markdown(item.text, Modifier.fillMaxWidth())
                        is ChatItem.Thought -> Thought(item.text)
                        is ChatItem.Call -> ToolRow(item.tool)
                    }
                }
                item(key = "status") {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (run != null && run.approval == null) Row(Modifier.semantics { liveRegion = LiveRegionMode.Polite }, verticalAlignment = Alignment.CenterVertically) {
                            Pulse(Modifier.padding(0.dp)); Text(run.status, style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant, modifier = Modifier.padding(start = 10.dp))
                        }
                        failures[session.id]?.let { Failure(it) { onSettings(Page.Models) } }
                    }
                }
                item(key = "end") { Spacer(Modifier.height(1.dp)) }
            }
        }
        Column(Modifier.align(Alignment.CenterHorizontally).widthIn(max = 792.dp).padding(horizontal = 12.dp).navigationBarsPadding().padding(bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            AnimatedContent(run?.approval, transitionSpec = { (slideInVertically { it / 3 } + fadeIn()) togetherWith fadeOut() }, label = "approval") { a ->
                if (a != null) ApprovalCard(a) { parts.runner.answer(it) } else Spacer(Modifier.fillMaxWidth())
            }
            Composer(
                session = session, run = run, busyElsewhere = running != null && run == null, settings.provider,
                commands = plugins.filter { it.manifest.name !in settings.disabledPlugins }.flatMap { it.commands },
                onMode = { m -> parts.sessions.save(session.copy(mode = m)); parts.settings.update { it.copy(mode = m) } },
                onModel = { onSettings(Page.Models) },
                onSend = { text -> if (run?.approval != null) { parts.runner.answer(Answer.No(text)); true } else { follow = true; parts.runner.send(session.copy(providerId = settings.providerId), text) } },
                onStop = { parts.runner.stop() }, onNew = onNew,
            )
        }
    }
}

private fun compact(n: Int) = when { n < 1_000 -> "$n"; n < 1_000_000 -> "${n / 1_000}k"; else -> "%.1fM".format(n / 1e6) }

@Composable
private fun Welcome(onPick: (String) -> Unit) {
    val ideas = listOf(
        "Write a small script" to "Write a shell script that lists the ten largest files in this folder, then run it.",
        "Explain a project" to "Look through this workspace and explain what is in it.",
        "Plan before building" to "Help me plan a small web page for a local business. Ask me what you need to know first.",
    )
    Column(Modifier.widthIn(max = 560.dp).fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center) {
        Text("What should we work on?", style = MaterialTheme.typography.headlineMedium)
        Text("It reads and changes files, runs commands, and asks before it acts.", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp, bottom = 24.dp))
        ideas.forEach { (title, prompt) ->
            Column(Modifier.fillMaxWidth().padding(bottom = 10.dp).clip(MaterialTheme.shapes.medium).background(MaterialTheme.colorScheme.surfaceContainer).clickable { onPick(prompt) }.padding(16.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(prompt, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun Thought(text: String) {
    var open by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small).clickable { open = !open }.padding(vertical = 6.dp)) {
        Text(if (open) "Hide thinking" else "Thinking", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        AnimatedVisibility(open) { Text(text.trim(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp)) }
    }
}

@Composable
private fun Failure(text: String, onModels: () -> Unit) {
    val c = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().background(c.errorContainer, MaterialTheme.shapes.medium).padding(start = 14.dp, top = 6.dp, bottom = 6.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Warning, null, Modifier.size(20.dp), tint = c.onErrorContainer)
        Text(text, style = MaterialTheme.typography.bodyMedium, color = c.onErrorContainer, modifier = Modifier.weight(1f).padding(12.dp, 8.dp))
        TextButton(onModels) { Text("Models", color = c.onErrorContainer) }
    }
}

@Composable
private fun ApprovalCard(a: Approval, onAnswer: (Answer) -> Unit) {
    val c = MaterialTheme.colorScheme
    val haptic = LocalHapticFeedback.current
    LaunchedEffect(a.callId) { haptic.performHapticFeedback(HapticFeedbackType.LongPress) }
    Column(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.large).background(c.surfaceContainerHigh).border(1.dp, c.outlineVariant, MaterialTheme.shapes.large).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(toolIcon(a.tool), null, Modifier.size(20.dp), tint = c.primary)
            Text(if (a.tool == "bash") "Run this command?" else a.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 10.dp))
        }
        a.preview?.let { PreviewBox(it, 240) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton({ onAnswer(Answer.No()) }, Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Deny") }
            Button({ haptic.performHapticFeedback(HapticFeedbackType.Confirm); onAnswer(Answer.Once) }, Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Allow") }
        }
        val scope = a.rule.prefix.ifEmpty { a.tool.replace('_', ' ') }
        TextButton({ onAnswer(Answer.Always) }, Modifier.fillMaxWidth().heightIn(min = 44.dp)) { Text("Always allow $scope", maxLines = 1, overflow = TextOverflow.Ellipsis) }
    }
}

val Mode.label get() = when (this) { Mode.Ask -> "Ask first"; Mode.AcceptEdits -> "Accept edits"; Mode.Plan -> "Plan"; Mode.Bypass -> "Allow everything" }
val Mode.about get() = when (this) {
    Mode.Ask -> "Reads freely, asks before changes and commands"
    Mode.AcceptEdits -> "Edits files in the workspace, asks before commands"
    Mode.Plan -> "Only reads, then proposes a plan"
    Mode.Bypass -> "Never asks. Text the model reads could trick it"
}

@Composable
private fun Composer(
    session: Session, run: Run?, busyElsewhere: Boolean, provider: ProviderConfig, commands: List<pocketagent.plugins.Command>,
    onMode: (Mode) -> Unit, onModel: () -> Unit, onSend: (String) -> Boolean, onStop: () -> Unit, onNew: () -> Unit,
) {
    val c = MaterialTheme.colorScheme
    var text by rememberSaveable(session.id) { mutableStateOf("") }
    var modes by remember { mutableStateOf(false) }
    val builtIn = listOf("new" to "Start a new conversation", "plan" to "Read only, then propose a plan", "ask" to "Ask before changes")
    val matches = if (text.startsWith("/") && ' ' !in text && '\n' !in text)
        (builtIn + commands.map { it.name to it.description }).filter { it.first.startsWith(text.drop(1), true) } else emptyList()

    fun submit(raw: String) {
        val name = raw.removePrefix("/").substringBefore(' ')
        val rest = raw.substringAfter(' ', "")
        if (raw.startsWith("/")) when (name) {
            "new" -> { text = ""; onNew(); return }
            "plan" -> { onMode(Mode.Plan); if (rest.isBlank()) { text = ""; return } }
            "ask" -> { onMode(Mode.Ask); if (rest.isBlank()) { text = ""; return } }
        }
        val command = commands.firstOrNull { raw.startsWith("/") && it.name == name }
        if (onSend(command?.expand(rest) ?: if (name == "plan" || name == "ask") rest else raw.trim())) text = ""
    }

    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(26.dp)).background(c.surfaceContainer).border(1.dp, c.outlineVariant, RoundedCornerShape(26.dp))) {
        AnimatedVisibility(matches.isNotEmpty()) {
            Column(Modifier.padding(top = 8.dp)) {
                matches.take(5).forEach { (n, about) ->
                    Row(Modifier.fillMaxWidth().clickable { if (builtIn.any { it.first == n }) submit("/$n") else text = "/$n " }.heightIn(min = 48.dp).padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("/$n", fontFamily = Mono, style = MaterialTheme.typography.bodyMedium, color = c.primary)
                        Text(about, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 12.dp))
                    }
                }
            }
        }
        Box(Modifier.fillMaxWidth().padding(18.dp, 14.dp, 18.dp, 4.dp)) {
            if (text.isEmpty()) Text(
                when { run?.approval != null -> "Deny and say what to do instead"; busyElsewhere -> "Another conversation is running"; run != null -> "Working"; else -> "Ask, or type / for commands" },
                style = MaterialTheme.typography.bodyLarge, color = c.onSurfaceVariant,
            )
            BasicTextField(
                text, { text = it }, Modifier.fillMaxWidth().heightIn(min = 24.dp, max = 180.dp),
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = c.onSurface), cursorBrush = SolidColor(c.primary),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
            )
        }
        Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box {
                TextButton({ modes = true }, contentPadding = PaddingValues(horizontal = 10.dp)) {
                    Text(session.mode.label, style = MaterialTheme.typography.labelLarge, color = if (session.mode == Mode.Bypass) extra.warn else c.onSurfaceVariant)
                }
                DropdownMenu(modes, { modes = false }, shape = MaterialTheme.shapes.medium) {
                    Mode.entries.forEach { m ->
                        DropdownMenuItem(
                            { Column(Modifier.padding(vertical = 6.dp)) { Text(m.label, style = MaterialTheme.typography.titleMedium); Text(m.about, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant) } },
                            { modes = false; onMode(m) }, trailingIcon = { if (m == session.mode) Icon(Icons.Check, "Selected", Modifier.size(18.dp), tint = c.primary) },
                        )
                    }
                }
            }
            TextButton(onModel, Modifier.weight(1f, fill = false), contentPadding = PaddingValues(horizontal = 10.dp)) {
                Text(provider.name, style = MaterialTheme.typography.labelLarge, color = c.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.weight(1f))
            val stop = run != null && !(run.approval != null && text.isNotBlank())
            val ready = stop || (text.isNotBlank() && !busyElsewhere)
            FilledIconButton({ if (stop) onStop() else submit(text) }, Modifier.size(44.dp), enabled = ready, shape = CircleShape) {
                Icon(if (stop) Icons.Stop else Icons.Send, if (stop) "Stop" else "Send", Modifier.size(22.dp))
            }
        }
    }
}
