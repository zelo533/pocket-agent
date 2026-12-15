package pocketagent.app

import android.Manifest
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.UUID
import kotlinx.coroutines.launch
import pocketagent.agent.Session
import pocketagent.app.data.ON_DEVICE
import pocketagent.app.ui.*
import pocketagent.llm.ProviderConfig
import pocketagent.llm.ProviderKind

class MainActivity : ComponentActivity() {
    private var shared by mutableStateOf<String?>(null)
    private val notifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) take(intent)
        setContent {
            val s by parts.settings.settings.collectAsStateWithLifecycle()
            PocketTheme(s.theme) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    if (s.onboarded) Home(shared) { shared = null } else Start { notifications.launch(Manifest.permission.POST_NOTIFICATIONS) }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); take(intent) }

    private fun take(i: Intent) { if (i.action == Intent.ACTION_SEND) shared = i.getStringExtra(Intent.EXTRA_TEXT) }
}

@Composable
private fun Home(shared: String?, onShared: () -> Unit) {
    val parts = androidx.compose.ui.platform.LocalContext.current.parts
    val sessions by parts.sessions.sessions.collectAsStateWithLifecycle()
    var id by rememberSaveable { mutableStateOf<String?>(null) }
    var draft by remember { mutableStateOf(parts.runner.newSession()) }
    var settings by rememberSaveable { mutableStateOf(false) }
    var page by rememberSaveable { mutableStateOf<Page?>(null) }
    val session = sessions.firstOrNull { it.id == (id ?: draft.id) } ?: draft
    fun fresh() { draft = parts.runner.newSession(); id = draft.id }
    fun openSettings(p: Page?) { page = p; settings = true }
    LaunchedEffect(shared) { if (shared != null) { fresh(); parts.runner.send(draft, shared); onShared() } }

    AnimatedContent(settings, transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "settings") { open ->
        if (open) SettingsScreen(page) { settings = false }
        else BoxWithConstraints {
            if (maxWidth >= 700.dp) Row {
                Sessions(sessions, session.id, Modifier.width(300.dp), { id = it }, ::fresh) { openSettings(null) }
                ChatScreen(session, null, ::fresh, ::openSettings, Modifier.weight(1f))
            } else {
                val drawer = rememberDrawerState(DrawerValue.Closed)
                val scope = rememberCoroutineScope()
                BackHandler(drawer.isOpen) { scope.launch { drawer.close() } }
                ModalNavigationDrawer({
                    ModalDrawerSheet(Modifier.width(310.dp), drawerContainerColor = MaterialTheme.colorScheme.surfaceContainerLow, windowInsets = WindowInsets(0)) {
                        Sessions(sessions, session.id, Modifier, { id = it; scope.launch { drawer.close() } }, { fresh(); scope.launch { drawer.close() } }) { openSettings(null) }
                    }
                }, drawerState = drawer) { ChatScreen(session, { scope.launch { drawer.open() } }, ::fresh, ::openSettings) }
            }
        }
    }
}

@Composable
private fun Sessions(list: List<Session>, current: String, modifier: Modifier, onOpen: (String) -> Unit, onNew: () -> Unit, onSettings: () -> Unit) {
    val parts = androidx.compose.ui.platform.LocalContext.current.parts
    val run by parts.runner.run.collectAsStateWithLifecycle()
    val c = MaterialTheme.colorScheme
    var remove by remember { mutableStateOf<Session?>(null) }
    Column(modifier.fillMaxHeight().background(c.surfaceContainerLow).statusBarsPadding().navigationBarsPadding()) {
        Row(Modifier.padding(start = 20.dp, end = 6.dp).height(56.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Pocket Agent", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            Tap(Icons.Plus, "New conversation", onClick = onNew)
        }
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 10.dp)) {
            items(list, key = { it.id }) { s ->
                Row(Modifier.animateItem().fillMaxWidth().clip(MaterialTheme.shapes.medium).background(if (s.id == current) c.surfaceContainerHighest else c.surfaceContainerLow).clickable { onOpen(s.id) }.heightIn(min = 48.dp).padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (run?.sessionId == s.id) Pulse(Modifier.padding(end = 10.dp))
                    Text(s.title.ifEmpty { "New conversation" }, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    if (s.id == current && run?.sessionId != s.id) Tap(Icons.Trash, "Delete conversation") { remove = s }
                }
            }
            if (list.isEmpty()) item { Text("Your conversations will be here.", style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant, modifier = Modifier.padding(10.dp)) }
        }
        Row(Modifier.fillMaxWidth().clickable(onClick = onSettings).heightIn(min = 56.dp).padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Sliders, null, Modifier.size(22.dp), tint = c.onSurfaceVariant)
            Text("Settings", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(start = 14.dp))
        }
    }
    remove?.let { s ->
        AlertDialog({ remove = null }, title = { Text("Delete this conversation?") }, text = { Text("Files it changed stay as they are.") },
            confirmButton = { TextButton({ parts.sessions.delete(s.id); remove = null; onNew() }) { Text("Delete", color = c.error) } },
            dismissButton = { TextButton({ remove = null }) { Text("Cancel") } })
    }
}

/** First start: one decision, where the model runs. */
@Composable
private fun Start(onReady: () -> Unit) {
    val parts = androidx.compose.ui.platform.LocalContext.current.parts
    var place by rememberSaveable { mutableIntStateOf(0) }
    var sheet by remember { mutableStateOf<ProviderConfig?>(null) }
    fun finish() { parts.settings.update { it.copy(onboarded = true) }; onReady() }
    Column(Modifier.fillMaxSize().safeDrawingPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
        Column(Modifier.weight(1f).widthIn(max = 560.dp).verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Where should the model run?", style = MaterialTheme.typography.headlineMedium, modifier = Modifier.padding(top = 24.dp))
            Text("You can add more and switch at any time.", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(bottom = 12.dp))
            Choice(place == 0, "On this phone", "Private and works offline. Slower, and needs 12 GB of memory", Icons.Phone) { place = 0 }
            Choice(place == 1, "On my own machine", "Any server that speaks the OpenAI API, such as llama.cpp or Ollama", Icons.Server) { place = 1 }
            Choice(place == 2, "Through an API", "Fastest and smartest. Needs a key, and your text leaves the phone", Icons.Cloud) { place = 2 }
            if (place == 0) OnPhoneModel()
        }
        Button({
            when (place) {
                0 -> { parts.settings.update { it.copy(providerId = ON_DEVICE.id) }; finish() }
                1 -> sheet = ProviderConfig(UUID.randomUUID().toString(), "", ProviderKind.OpenAiCompatible, "http://", "")
                else -> sheet = ProviderConfig(UUID.randomUUID().toString(), "", ProviderKind.Anthropic, "https://api.anthropic.com", "", contextTokens = 200_000, maxOutputTokens = 16_000)
            }
        }, Modifier.widthIn(max = 560.dp).fillMaxWidth().padding(24.dp, 12.dp).height(54.dp)) { Text(if (place == 0) "Start" else "Continue", style = MaterialTheme.typography.titleMedium) }
    }
    sheet?.let { s -> ProviderSheet(s, known = false) { sheet = null; if (parts.settings.value.providers.any { it.id == s.id }) finish() } }
}
