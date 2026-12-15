package pocketagent.app.ui

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Environment
import android.provider.Settings as System
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.UUID
import kotlinx.coroutines.launch
import pocketagent.agent.Mode
import pocketagent.app.Downloads
import pocketagent.app.data.Ability
import pocketagent.app.data.ON_DEVICE
import pocketagent.app.data.ThemeChoice
import pocketagent.app.device.AdbShell
import pocketagent.app.device.granted
import pocketagent.app.device.permissions
import pocketagent.app.engine.EngineState
import pocketagent.app.engine.ModelState
import pocketagent.app.engine.Qwen4
import pocketagent.app.parts
import pocketagent.llm.ProviderConfig
import pocketagent.llm.ProviderKind
import pocketagent.plugins.Plugin

enum class Page(val title: String, val about: String, val icon: ImageVector) {
    Models("Models", "On this phone, your server, or an API", Icons.Server),
    Permissions("Permissions", "What runs without asking", Icons.Shield),
    Abilities("Phone abilities", "Screen, messages, calendar and more", Icons.Phone),
    Plugins("Plugins", "Skills, commands, tools and hooks", Icons.Puzzle),
    Look("Appearance", "Light or dark", Icons.Sliders),
}

@Composable
fun SettingsScreen(start: Page?, onClose: () -> Unit) {
    var page by rememberSaveable { mutableStateOf(start) }
    val direct = start != null
    fun back() { if (page == null || direct) onClose() else page = null }
    androidx.activity.compose.BackHandler { back() }
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).statusBarsPadding().imePadding()) {
        Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Tap(Icons.Back, "Back") { back() }
            Text(page?.title ?: "Settings", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(start = 4.dp))
        }
        Column(Modifier.align(Alignment.CenterHorizontally).widthIn(max = 640.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).navigationBarsPadding().padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            when (page) {
                null -> Page.entries.forEach { p ->
                    Row(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium).clickable { page = p }.padding(vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(p.icon, null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.primary)
                        Column(Modifier.weight(1f).padding(horizontal = 16.dp)) {
                            Text(p.title, style = MaterialTheme.typography.titleMedium)
                            Text(p.about, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Icon(Icons.Next, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Page.Models -> ModelsPage()
                Page.Permissions -> PermissionsPage()
                Page.Abilities -> AbilitiesPage()
                Page.Plugins -> PluginsPage()
                Page.Look -> { val s by LocalContext.current.parts.settings.settings.collectAsStateWithLifecycle(); val store = LocalContext.current.parts.settings
                    ThemeChoice.entries.forEach { t -> Choice(s.theme == t, when (t) { ThemeChoice.System -> "Same as the phone"; ThemeChoice.Light -> "Light"; ThemeChoice.Dark -> "Dark" }, "") { store.update { it.copy(theme = t) } } } }
            }
        }
    }
}

@Composable
private fun Section(title: String) = Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 16.dp))

@Composable
private fun Note(text: String) = Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

private fun gb(bytes: Long) = "%.1f GB".format(bytes / 1e9)

@Composable
fun OnPhoneModel() {
    val c = LocalContext.current
    val p = c.parts
    val state by p.models.status.collectAsStateWithLifecycle()
    val engine by p.engine.status.collectAsStateWithLifecycle()
    var confirm by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val ui = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium).background(ui.surfaceContainer).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Qwen4 35B on this phone", style = MaterialTheme.typography.titleMedium)
        when (val s = state) {
            ModelState.Missing, is ModelState.Failed -> {
                (s as? ModelState.Failed)?.let { Text(it.reason, style = MaterialTheme.typography.bodyMedium, color = ui.error) }
                val have = p.models.partialBytes
                Note(if (have > 0) "${gb(have)} of ${gb(Qwen4.totalBytes)} is here already." else "A ${gb(Qwen4.totalBytes)} download. After that it works without internet.")
                Button({ if (metered(c)) confirm = true else Downloads.start(c) }, Modifier.heightIn(min = 48.dp)) { Text(if (have > 0) "Continue download" else "Download") }
            }
            is ModelState.Downloading -> {
                LinearProgressIndicator({ s.done.toFloat() / s.total }, Modifier.fillMaxWidth())
                val left = if (s.bytesPerSecond > 0) (s.total - s.done) / s.bytesPerSecond / 60 else 0
                Note("${gb(s.done)} of ${gb(s.total)} · %.1f MB/s · about ${left + 1} min left".format(s.bytesPerSecond / 1e6))
                TextButton({ Downloads.stop() }) { Text("Pause") }
            }
            is ModelState.Checking -> { LinearProgressIndicator({ s.fraction }, Modifier.fillMaxWidth()); Note("Checking ${s.file}") }
            ModelState.Ready -> {
                Note(when (engine) { EngineState.Running -> "Loaded"; EngineState.Starting -> "Loading"; EngineState.Stopped -> "Ready. It loads with your first message." })
                Row {
                    if (engine != EngineState.Stopped) TextButton({ scope.launch { p.engine.stop() } }) { Text("Unload") }
                    if (p.models.downloaded) TextButton({ scope.launch { p.engine.stop(); p.models.delete() } }) { Text("Delete files", color = ui.error) }
                }
            }
        }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false }, title = { Text("Use mobile data?") },
        text = { Text("This connection is metered. The download needs ${gb(Qwen4.totalBytes - p.models.partialBytes)}.") },
        confirmButton = { TextButton({ confirm = false; Downloads.start(c) }) { Text("Download anyway") } },
        dismissButton = { TextButton({ confirm = false }) { Text("Wait for Wi-Fi") } },
    )
}

private fun metered(c: Context) = c.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered

@Composable
private fun ModelsPage() {
    val p = LocalContext.current.parts
    val s by p.settings.settings.collectAsStateWithLifecycle()
    var edit by remember { mutableStateOf<ProviderConfig?>(null) }
    s.providers.forEach { m ->
        val icon = when (m.kind) { ProviderKind.OnDevice -> Icons.Phone; ProviderKind.Anthropic -> Icons.Cloud; ProviderKind.OpenAiCompatible -> if (isLocal(m.baseUrl)) Icons.Server else Icons.Cloud }
        Choice(s.providerId == m.id, m.name, if (m.kind == ProviderKind.OnDevice) "On this phone" else m.model, icon, trailing = { if (m.kind != ProviderKind.OnDevice) Tap(Icons.Edit, "Edit ${m.name}") { edit = m } }) {
            p.settings.update { it.copy(providerId = m.id) }
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton({ edit = ProviderConfig(UUID.randomUUID().toString(), "", ProviderKind.OpenAiCompatible, "", "") }, Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Add a server") }
        OutlinedButton({ edit = ProviderConfig(UUID.randomUUID().toString(), "", ProviderKind.OpenAiCompatible, "", "") }, Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Add an API") }
    }
    Section("On this phone")
    OnPhoneModel()
    SwitchRow("Uncensored", "Removes the model's built-in refusals. You are responsible for what you do with the answers.", s.uncensored) { v -> p.settings.update { it.copy(uncensored = v) } }
    SwitchRow("Think before answering", "Better on hard tasks, and much slower on the phone.", s.thinking) { v -> p.settings.update { it.copy(thinking = v) } }
    edit?.let { ProviderSheet(it, known = s.providers.any { x -> x.id == it.id }) { edit = null } }
}

/** Adds the scheme people leave out: http for home and Tailscale addresses, https for the rest. */
fun withScheme(address: String): String {
    val a = address.trim()
    if (a.isEmpty() || "://" in a) return a
    return if (isLocal("http://$a")) "http://$a" else "https://$a"
}

/** True for addresses inside a home network or a private overlay such as Tailscale. */
fun isLocal(url: String): Boolean {
    val host = Uri.parse(url).host ?: return false
    val n = host.split(".").mapNotNull { it.toIntOrNull() }
    return host == "localhost" || host.endsWith(".local") || host.endsWith(".ts.net") ||
        n.size == 4 && (n[0] == 10 || n[0] == 127 || n[0] == 192 && n[1] == 168 || n[0] == 172 && n[1] in 16..31 || n[0] == 100 && n[1] in 64..127)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProviderSheet(initial: ProviderConfig, known: Boolean, onDone: () -> Unit) {
    val p = LocalContext.current.parts
    val scope = rememberCoroutineScope()
    var m by remember { mutableStateOf(initial) }
    var key by remember { mutableStateOf("") }
    var context by remember { mutableStateOf(initial.contextTokens.toString()) }
    var status by remember { mutableStateOf<String?>(null) }
    var names by remember { mutableStateOf<List<String>>(emptyList()) }
    val hasKey = remember { p.settings.key(initial.id) != null }
    val address = withScheme(m.baseUrl)
    val sendsKeyInClear = address.startsWith("http://") && !isLocal(address) && (key.isNotBlank() || hasKey)
    ModalBottomSheet(onDone, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.padding(horizontal = 20.dp).verticalScroll(rememberScrollState()).imePadding().navigationBarsPadding(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(if (known) "Edit model" else "Add a model", style = MaterialTheme.typography.titleLarge)
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                listOf(ProviderKind.OpenAiCompatible to "OpenAI style", ProviderKind.Anthropic to "Anthropic").forEachIndexed { i, (k, label) ->
                    SegmentedButton(m.kind == k, {
                        m = m.copy(kind = k, baseUrl = if (k == ProviderKind.Anthropic && m.baseUrl.length < 9) "https://api.anthropic.com" else m.baseUrl)
                    }, SegmentedButtonDefaults.itemShape(i, 2)) { Text(label) }
                }
            }
            OutlinedTextField(m.baseUrl, { m = m.copy(baseUrl = it.trim()) }, Modifier.fillMaxWidth(), label = { Text("Address") }, singleLine = true,
                placeholder = { Text(if (m.kind == ProviderKind.Anthropic) "api.anthropic.com" else "192.168.1.20:8080/v1") },
                supportingText = { Text(if (m.kind == ProviderKind.Anthropic) "Without /v1" else "Usually ends in /v1") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
            OutlinedTextField(key, { key = it }, Modifier.fillMaxWidth(), label = { Text(if (hasKey) "API key (saved)" else "API key, if it needs one") }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
                supportingText = { Text(if (sendsKeyInClear) "This address is not encrypted. Others on the network could read the key." else "Stored encrypted on this phone.") }, isError = sendsKeyInClear)
            OutlinedButton({
                status = "Connecting"; names = emptyList()
                scope.launch {
                    val config = m.copy(baseUrl = address)
                    val provider = (if (config.kind == ProviderKind.Anthropic) pocketagent.llm.AnthropicProvider(config, key.ifBlank { p.settings.key(config.id) }) else pocketagent.llm.OpenAiProvider(config, key.ifBlank { p.settings.key(config.id) }))
                    status = try { names = provider.models(); if (names.isEmpty()) "Connected, but it lists no models." else null } catch (e: pocketagent.llm.ProviderException) { e.message } catch (e: IllegalArgumentException) { "This address is not valid." }
                }
            }, Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Connect and list models") }
            status?.let { Note(it) }
            AnimatedVisibility(names.isNotEmpty()) {
                Column(Modifier.heightIn(max = 220.dp).verticalScroll(rememberScrollState())) {
                    names.forEach { n -> Text(n, style = MaterialTheme.typography.bodyMedium, fontFamily = Mono, color = if (n == m.model) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface, modifier = Modifier.fillMaxWidth().clickable { m = m.copy(model = n, name = m.name.ifBlank { n.substringAfterLast('/') }) }.padding(vertical = 12.dp)) }
                }
            }
            OutlinedTextField(m.model, { m = m.copy(model = it.trim()) }, Modifier.fillMaxWidth(), label = { Text("Model") }, singleLine = true)
            OutlinedTextField(m.name, { m = m.copy(name = it) }, Modifier.fillMaxWidth(), label = { Text("Name in this app") }, singleLine = true)
            OutlinedTextField(context, { context = it.filter(Char::isDigit) }, Modifier.fillMaxWidth(), label = { Text("Context, in tokens") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            Row(Modifier.fillMaxWidth().padding(bottom = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (known) OutlinedButton({
                    p.settings.setKey(m.id, null)
                    p.settings.update { s -> s.copy(providers = s.providers.filterNot { it.id == m.id }, providerId = if (s.providerId == m.id) ON_DEVICE.id else s.providerId) }
                    onDone()
                }, Modifier.heightIn(min = 48.dp)) { Text("Remove") }
                Button({
                    val saved = m.copy(baseUrl = address, name = m.name.ifBlank { m.model }, contextTokens = (context.toIntOrNull() ?: 32_768).coerceAtLeast(4_096))
                    if (key.isNotBlank()) p.settings.setKey(m.id, key)
                    p.settings.update { s -> s.copy(providers = if (known) s.providers.map { if (it.id == m.id) saved else it } else s.providers + saved, providerId = m.id) }
                    onDone()
                }, Modifier.weight(1f).heightIn(min = 48.dp), enabled = m.model.isNotBlank() && Uri.parse(address).host != null) { Text("Save and use") }
            }
        }
    }
}

@Composable
private fun PermissionsPage() {
    val p = LocalContext.current.parts
    val s by p.settings.settings.collectAsStateWithLifecycle()
    Note("How new conversations start. You can change it in any conversation.")
    Mode.entries.forEach { m -> Choice(s.mode == m, m.label, m.about) { p.settings.update { it.copy(mode = m) } } }
    Section("Remembered answers")
    if (s.rules.isEmpty()) Note("Nothing yet. \"Always allow\" on a question adds it here.")
    s.rules.forEach { r ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("${r.tool}  ${r.prefix}", fontFamily = Mono, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Tap(Icons.Trash, "Forget this answer") { p.settings.update { it.copy(rules = it.rules - r) } }
        }
    }
}

private val Ability.title get() = when (this) {
    Ability.Web -> "Read web pages"; Ability.Screen -> "Control the screen"; Ability.Notifications -> "Read notifications"
    Ability.Messages -> "Text messages"; Ability.Contacts -> "Contacts"; Ability.Calendar -> "Calendar"
    Ability.Location -> "Location"; Ability.Clipboard -> "Copy to clipboard"; Ability.Adb -> "Commands with adb rights"
}
private val Ability.about get() = when (this) {
    Ability.Web -> "Opens an address you approve and reads its text"
    Ability.Screen -> "Reads what is visible, taps, types and scrolls in any app"
    Ability.Notifications -> "Sees the notifications that are showing now"
    Ability.Messages -> "Reads recent texts and sends new ones"
    Ability.Contacts -> "Looks up names and numbers"
    Ability.Calendar -> "Reads your schedule and adds events"
    Ability.Location -> "Uses the last known position"
    Ability.Clipboard -> "Puts text where you can paste it"
    Ability.Adb -> "Needs the Shizuku app. Commands can change system settings"
}

@Composable
private fun AbilitiesPage() {
    val c = LocalContext.current
    val p = c.parts
    val s by p.settings.settings.collectAsStateWithLifecycle()
    var refresh by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) { refresh++; onPauseOrDispose {} }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refresh++ }
    fun open(action: String, own: Boolean = false) = c.startActivity(Intent(action).apply { if (own) data = Uri.fromParts("package", c.packageName, null) })
    fun grant(a: Ability) {
        when (a) {
            Ability.Screen -> open(System.ACTION_ACCESSIBILITY_SETTINGS)
            Ability.Notifications -> open(System.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            Ability.Adb -> AdbShell.request()
            else -> if (a.permissions.isNotEmpty()) ask.launch(a.permissions.toTypedArray())
        }
    }
    Note("Each one is off until you turn it on, and each use asks first unless you allow everything.")
    val files = remember(refresh) { Environment.isExternalStorageManager() }
    SwitchRow("All files", if (files) "The workspace is the PocketAgent folder on your storage" else "Without it, the agent works in a private folder inside the app", files) { open(System.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, true) }
    Ability.entries.forEach { a ->
        val on = a in s.abilities
        val ok = remember(refresh, on) { a.granted(c) }
        SwitchRow(a.title, when {
            on && !ok && a == Ability.Adb -> "Start Shizuku, then turn this on again"
            on && !ok -> "Waiting for Android's permission"
            else -> a.about
        }, on) { v ->
            p.settings.update { it.copy(abilities = if (v) it.abilities + a else it.abilities - a) }
            if (v && !a.granted(c)) grant(a)
        }
        if (on && !ok) TextButton({ grant(a) }) { Text("Grant permission") }
    }
}

@Composable
private fun PluginsPage() {
    val p = LocalContext.current.parts
    val s by p.settings.settings.collectAsStateWithLifecycle()
    val plugins by p.plugins.plugins.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var address by rememberSaveable { mutableStateOf("") }
    var status by remember { mutableStateOf<String?>(null) }
    var review by remember { mutableStateOf<Plugin?>(null) }
    plugins.forEach { x ->
        val n = x.manifest.name
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) { SwitchRow("$n ${x.manifest.version}", x.manifest.description.ifEmpty { contents(x) }, n !in s.disabledPlugins) { v -> p.settings.update { it.copy(disabledPlugins = if (v) it.disabledPlugins - n else it.disabledPlugins + n) } } }
            Tap(Icons.Trash, "Remove $n") { p.plugins.remove(n) }
        }
    }
    if (plugins.isEmpty()) Note("A plugin adds skills, /commands, tools, hooks and MCP servers.")
    OutlinedTextField(address, { address = it }, Modifier.fillMaxWidth(), label = { Text("GitHub repository or .zip address") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
    Button({
        status = "Downloading"
        scope.launch { status = try { review = p.plugins.fetch(address); null } catch (e: Exception) { e.message ?: "Download failed." } }
    }, Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = address.isNotBlank()) { Text("Look at plugin") }
    status?.let { Note(it) }
    review?.let { x ->
        AlertDialog(
            onDismissRequest = { review = null }, title = { Text("Install ${x.manifest.name}?") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(contents(x))
                    val code = x.manifest.hooks.map { "Runs around ${it.tool}: ${it.run}" } + x.manifest.tools.map { "${it.name}: ${it.run}" } + x.manifest.mcpServers.map { "Connects to ${it.url}" }
                    if (code.isNotEmpty()) { Text("It contains commands. Hooks run without asking.", color = MaterialTheme.colorScheme.error); code.forEach { Text(it, fontFamily = Mono, style = MaterialTheme.typography.bodySmall) } }
                }
            },
            confirmButton = { TextButton({ status = runCatching { p.plugins.accept(x) }.exceptionOrNull()?.message; review = null; address = "" }) { Text("Install") } },
            dismissButton = { TextButton({ review = null }) { Text("Cancel") } },
        )
    }
}

private fun contents(x: Plugin) = listOf(x.skills.size to "skills", x.commands.size to "commands", x.manifest.tools.size to "tools", x.manifest.hooks.size to "hooks", x.manifest.mcpServers.size to "MCP servers")
    .filter { it.first > 0 }.joinToString { "${it.first} ${it.second}" }.ifEmpty { "Empty plugin" }
