package pocketagent.app

import android.content.Context
import android.os.Environment
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import pocketagent.agent.*
import pocketagent.app.data.Ability
import pocketagent.app.data.ON_DEVICE
import pocketagent.app.device.AdbShell
import pocketagent.app.device.deviceTools
import pocketagent.llm.*
import pocketagent.plugins.*
import pocketagent.tools.*

enum class ToolState { Composing, Waiting, Running, Done, Failed }

data class LiveTool(val id: String, val name: String, val title: String, val state: ToolState, val preview: Preview? = null, val output: String = "")

data class Run(
    val sessionId: String,
    val startedAt: Long = System.currentTimeMillis(),
    val status: String = "Thinking",
    val text: String = "",
    val thinking: String = "",
    val tools: List<LiveTool> = emptyList(),
    val approval: Approval? = null,
)

/** Runs conversations outside any screen, so a task goes on while the app is in the background. */
class AgentRunner(private val context: Context, private val parts: Parts) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val state = MutableStateFlow<Run?>(null)
    val run: StateFlow<Run?> = state.asStateFlow()
    private val errors = MutableStateFlow<Map<String, String>>(emptyMap())
    val failures: StateFlow<Map<String, String>> = errors.asStateFlow()
    private var job: Job? = null
    private var answer: CompletableDeferred<Answer>? = null

    private fun change(f: (Run) -> Run) = state.update { it?.let(f) }

    fun newSession(): Session = parts.settings.value.let { s ->
        Session(workspace = defaultWorkspace().path, providerId = s.providerId, mode = s.mode)
    }

    fun defaultWorkspace(): File {
        val shared = File(Environment.getExternalStorageDirectory(), "PocketAgent")
        val dir = if (Environment.isExternalStorageManager()) shared else File(context.filesDir, "workspace")
        return dir.apply { mkdirs() }
    }

    /** Only one task runs at a time: the phone has memory for one model and one conversation state. */
    fun send(session: Session, text: String): Boolean {
        if (job?.isActive == true) return false
        errors.update { it - session.id }
        state.value = Run(session.id)
        AgentService.start(context)
        job = scope.launch {
            try {
                turn(session, text)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                errors.update { it + (session.id to (e.message ?: e.javaClass.simpleName)) }
            } finally {
                answer = null
                state.value = null
            }
        }
        return true
    }

    fun stop() { job?.cancel() }

    fun answer(value: Answer) { answer?.complete(value) }

    private suspend fun turn(session: Session, text: String) {
        val settings = parts.settings.value
        val config = settings.providers.firstOrNull { it.id == session.providerId } ?: settings.provider
        var current = session.copy(
            title = session.title.ifEmpty { text.lineSequence().first().trim().take(60) },
            providerId = config.id,
        )
        parts.sessions.save(current)

        val plugins = parts.plugins.plugins.value.filter { it.manifest.name !in settings.disabledPlugins }
        val shell = if (Ability.Adb in settings.abilities && AdbShell.ready) AdbShell else LocalShell("/system/bin/sh", mapOf("HOME" to context.filesDir.path, "TMPDIR" to context.cacheDir.path))
        val workspace = File(current.workspace).apply { mkdirs() }
        val toolContext = ToolContext(workspace, shell)
        val skills = plugins.flatMap { it.skills }
        val tools = buildList {
            addAll(listOf(ReadTool, WriteTool, EditTool, GlobTool, GrepTool))
            add(BashTool("It is Android's sh with toybox; there is no package manager."))
            if (skills.isNotEmpty()) add(SkillTool(skills))
            addAll(deviceTools(context, settings.abilities))
            plugins.forEach { p -> p.manifest.tools.forEach { add(PluginTool(p, it)) } }
            plugins.flatMap { it.manifest.mcpServers }.forEach { s ->
                change { it.copy(status = "Connecting to ${s.name}") }
                // A server that is down must not stop the whole conversation.
                try { addAll(McpClient(s).connect()) } catch (e: ToolException) { change { it.copy(status = e.message.orEmpty()) } }
            }
        }
        if (config.kind == ProviderKind.OnDevice) {
            change { it.copy(status = "Loading the model") }
            parts.engine.ensure(settings.uncensored)
        }
        change { it.copy(status = if (config.kind == ProviderKind.OnDevice) "Reading" else "Thinking") }

        val before = current.usage
        val agent = Agent(
            provider = provider(config),
            tools = tools,
            context = toolContext,
            system = systemPrompt(workspace, skills, "Device: ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE}."),
            mode = { parts.sessions.get(session.id)?.mode ?: settings.mode },
            rules = { parts.settings.value.rules },
            approve = ::ask,
            remember = { r -> parts.settings.update { it.copy(rules = it.rules + r) } },
            save = { messages, usage ->
                // The mode can be changed on screen during a run, so keep the stored one.
                current = (parts.sessions.get(session.id) ?: current).copy(messages = messages, usage = before + usage)
                parts.sessions.save(current)
            },
            hooks = Hooks(plugins.flatMap { p -> p.manifest.hooks.map { it to p.dir } }),
            thinking = settings.thinking,
        )
        agent.run(current.messages, Message.user(text)).collect { e ->
            when (e) {
                is AgentEvent.Text -> change { it.copy(text = it.text + e.delta, status = "Writing") }
                is AgentEvent.Thinking -> change { it.copy(thinking = it.thinking + e.delta, status = "Thinking") }
                is AgentEvent.ToolComposing -> change { it.copy(status = "Preparing", tools = it.tools + LiveTool(e.id, e.name, e.name, ToolState.Composing)) }
                is AgentEvent.ToolRunning -> change { r -> r.copy(status = "Working", tools = put(r.tools, LiveTool(e.id, "", e.title, ToolState.Running, e.preview))) }
                is AgentEvent.ToolFinished -> change { r ->
                    val old = r.tools.firstOrNull { it.id == e.id } ?: LiveTool(e.id, "", "", ToolState.Done)
                    r.copy(status = "Thinking", tools = put(r.tools, old.copy(state = if (e.output.isError) ToolState.Failed else ToolState.Done, output = e.output.text)))
                }
                is AgentEvent.Retrying -> change { it.copy(status = "${e.reason} Trying again in ${e.seconds} s") }
                AgentEvent.Compacting -> change { it.copy(status = "Summarising the conversation") }
                AgentEvent.Saved -> change { it.copy(text = "", thinking = "", tools = emptyList()) }
                is AgentEvent.Finished -> if (e.stop == Stop.MaxTokens) fail(session.id, "The answer reached its length limit. Send \"continue\" to go on.")
                is AgentEvent.Failed -> fail(session.id, e.message)
            }
        }
    }

    private fun fail(id: String, message: String) = errors.update { it + (id to message) }

    private fun put(list: List<LiveTool>, t: LiveTool) =
        if (list.any { it.id == t.id }) list.map { if (it.id == t.id) t.copy(name = t.name.ifEmpty { it.name }) else it } else list + t

    private suspend fun ask(a: Approval): Answer {
        val wait = CompletableDeferred<Answer>()
        answer = wait
        change { r -> r.copy(status = "Waiting for you", approval = a, tools = put(r.tools, LiveTool(a.callId, a.tool, a.title, ToolState.Waiting, a.preview))) }
        AgentService.question(context, a)
        try {
            return wait.await()
        } finally {
            answer = null
            AgentService.questionAnswered(context)
            change { it.copy(approval = null, status = "Working") }
        }
    }

    fun provider(config: ProviderConfig): Provider {
        val key = parts.settings.key(config.id)
        return if (config.kind == ProviderKind.Anthropic) AnthropicProvider(config, key) else OpenAiProvider(config, key)
    }
}
