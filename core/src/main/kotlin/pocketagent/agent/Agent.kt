package pocketagent.agent

import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import pocketagent.llm.*
import pocketagent.plugins.HookEvent
import pocketagent.plugins.Hooks
import pocketagent.tools.*

@Serializable
data class Session(
    val id: String = UUID.randomUUID().toString(),
    val title: String = "",
    val workspace: String,
    val providerId: String,
    val mode: Mode = Mode.Ask,
    val messages: List<Message> = emptyList(),
    val usage: Usage = Usage(),
    val updatedAt: Long = System.currentTimeMillis(),
)

data class Approval(val callId: String, val tool: String, val title: String, val preview: Preview?, val rule: Rule)

sealed interface Answer {
    data object Once : Answer
    /** Yes, and do not ask again for calls like this one. */
    data object Always : Answer
    data class No(val reason: String = "") : Answer
}

sealed interface AgentEvent {
    data class Text(val delta: String) : AgentEvent
    data class Thinking(val delta: String) : AgentEvent
    data class ToolComposing(val id: String, val name: String) : AgentEvent
    data class ToolRunning(val id: String, val title: String, val preview: Preview?) : AgentEvent
    data class ToolFinished(val id: String, val output: ToolOutput) : AgentEvent
    data class Retrying(val reason: String, val seconds: Int) : AgentEvent
    data object Compacting : AgentEvent
    /** The step is in the history now; what was shown live can be cleared. */
    data object Saved : AgentEvent
    data class Finished(val stop: Stop) : AgentEvent
    data class Failed(val message: String) : AgentEvent
}

class Agent(
    private val provider: Provider,
    private val tools: List<Tool>,
    private val context: ToolContext,
    private val system: String,
    private val mode: () -> Mode,
    private val rules: () -> List<Rule>,
    private val approve: suspend (Approval) -> Answer,
    private val remember: suspend (Rule) -> Unit,
    /** Stores the history after each step, also when the person presses Stop in the middle of one. */
    private val save: suspend (messages: List<Message>, usage: Usage) -> Unit,
    private val hooks: Hooks = Hooks(emptyList()),
    private val thinking: Boolean = false,
    private val maxSteps: Int = 100,
) {
    private val byName = tools.associateBy { it.spec.name }

    /** Runs one turn: the model and its tools, until it answers without calling one. */
    fun run(history: List<Message>, prompt: Message): Flow<AgentEvent> = channelFlow {
        val messages = history.toMutableList().also { it += prompt }
        var usage = Usage()
        var contextTokens = estimate(messages)
        suspend fun store() = withContext(NonCancellable) { save(messages.toList(), usage) }
        suspend fun saved() { store(); send(AgentEvent.Saved) }
        saved()
        try {
            repeat(maxSteps) {
                if (contextTokens > provider.config.contextTokens * COMPACT_AT && messages.size > KEEP_RECENT) {
                    send(AgentEvent.Compacting)
                    compact(messages)
                    contextTokens = estimate(messages)
                    saved()
                }
                val partial = StringBuilder()
                val done = try {
                    request(messages, partial) { send(it) }
                } catch (e: CancellationException) {
                    // Keep what the person already read.
                    if (partial.isNotBlank()) { messages += Message(Role.Assistant, listOf(Block.Text("$partial\n\n*Stopped.*"))); store() }
                    throw e
                }
                usage += done.usage
                contextTokens = (done.usage.input + done.usage.output).takeIf { it > 0 } ?: estimate(messages)
                if (done.message.blocks.isEmpty()) {
                    send(AgentEvent.Failed("The model returned an empty answer."))
                    return@channelFlow
                }
                messages += done.message
                val calls = done.message.toolUses
                if (calls.isEmpty()) {
                    saved()
                    send(AgentEvent.Finished(done.stop))
                    return@channelFlow
                }
                val results = ArrayList<Block>()
                try {
                    for (call in calls) {
                        val out = execute(call) { send(it) }
                        results += Block.ToolResult(call.id, out.text, out.isError)
                        send(AgentEvent.ToolFinished(call.id, out))
                    }
                } finally {
                    // Every call needs a result, or the next request is invalid.
                    calls.drop(results.size).forEach { results += Block.ToolResult(it.id, "Stopped by the user.", true) }
                    messages += Message(Role.User, results)
                    store()
                }
                send(AgentEvent.Saved)
            }
            send(AgentEvent.Failed("Stopped after $maxSteps steps. Send a message to continue."))
        } catch (e: ProviderException) {
            send(AgentEvent.Failed(e.message ?: "The model could not be reached."))
        }
    }

    private suspend fun request(messages: List<Message>, partial: StringBuilder, emit: suspend (AgentEvent) -> Unit): StreamEvent.Done {
        val active = if (mode() == Mode.Plan) "$system\n\n$PLAN_NOTE" else system
        val req = Request(active, messages.toList(), tools.map { it.spec }, provider.config.maxOutputTokens, thinking)
        var attempt = 0
        while (true) {
            var started = false
            try {
                var done: StreamEvent.Done? = null
                provider.stream(req).collect { e ->
                    started = true
                    when (e) {
                        is StreamEvent.Text -> { partial.append(e.delta); emit(AgentEvent.Text(e.delta)) }
                        is StreamEvent.Thinking -> emit(AgentEvent.Thinking(e.delta))
                        is StreamEvent.ToolStarted -> emit(AgentEvent.ToolComposing(e.id, e.name))
                        is StreamEvent.Done -> done = e
                    }
                }
                return done ?: throw ProviderException("The answer ended early.")
            } catch (e: ProviderException) {
                // Once text is on screen a silent restart would show it twice.
                if (started || !e.retryable || attempt >= 3) throw e
                val seconds = 2 shl attempt++
                emit(AgentEvent.Retrying(e.message.orEmpty(), seconds))
                delay(seconds * 1000L)
            }
        }
    }

    private suspend fun execute(call: Block.ToolUse, emit: suspend (AgentEvent) -> Unit): ToolOutput {
        val tool = byName[call.name]
            ?: return ToolOutput("There is no tool named ${call.name}. Available: ${byName.keys.joinToString()}.", true)
        if (INVALID_ARGUMENTS in call.input) return ToolOutput("The arguments were not valid JSON. Send the call again.", true)
        return try {
            val title = tool.title(call.input)
            val decision = decide(mode(), rules(), tool, call.input, context)
            if (decision == Decision.Refuse) {
                return ToolOutput(if (mode() == Mode.Plan) "Plan mode is on: only reading is allowed." else "A permission rule forbids this.", true)
            }
            val blocked = hooks.run(HookEvent.BeforeTool, call.name, call.input, null, context)
            if (blocked != null) return ToolOutput("Blocked by a hook: $blocked", true)
            val preview = tool.preview(call.input, context)
            if (decision == Decision.Ask) {
                val rule = suggestRule(tool, call.input)
                when (val a = approve(Approval(call.id, call.name, title, preview, rule))) {
                    is Answer.No -> return ToolOutput("The user said no." + a.reason.let { if (it.isBlank()) "" else " They said: $it" }, true)
                    Answer.Always -> remember(rule)
                    Answer.Once -> {}
                }
            }
            emit(AgentEvent.ToolRunning(call.id, title, preview))
            val out = tool.run(call.input, context)
            hooks.run(HookEvent.AfterTool, call.name, call.input, out.text, context)
                ?.let { out.copy(text = out.text + "\nHook: $it") } ?: out
        } catch (e: CancellationException) {
            throw e
        } catch (e: ToolException) {
            ToolOutput(e.message.orEmpty(), true)
        } catch (e: Exception) {
            ToolOutput("${call.name} failed: ${e.message ?: e.javaClass.simpleName}", true)
        }
    }

    /** Replaces older messages with a summary written by the model. */
    private suspend fun compact(messages: MutableList<Message>) {
        var cut = messages.size - KEEP_RECENT
        // A tool result must stay together with the call before it.
        while (cut > 0 && messages[cut].blocks.any { it is Block.ToolResult }) cut--
        if (cut <= 0) return
        val transcript = messages.take(cut).joinToString("\n\n") { m ->
            m.blocks.joinToString("\n") { b ->
                when (b) {
                    is Block.Text -> "${m.role.name}: ${b.text}"
                    is Block.ToolUse -> "Called ${b.name} ${b.input.toString().take(400)}"
                    is Block.ToolResult -> "Result: ${b.content.take(600)}"
                    is Block.Thinking -> ""
                }
            }
        }
        val room = provider.config.contextTokens * 2 // characters, about half of the context
        val ask = "Summarise this work so it can be continued: the goal, decisions, files touched, what works, what is left.\n\n" + transcript.takeLast(room)
        var summary = ""
        provider.stream(Request("You write short, exact summaries.", listOf(Message.user(ask)), maxTokens = 1024)).collect {
            if (it is StreamEvent.Done) summary = it.message.text
        }
        if (summary.isBlank()) return
        val rest = messages.drop(cut)
        messages.clear()
        messages += Message.user("Summary of our work so far:\n$summary")
        if (rest.firstOrNull()?.role != Role.Assistant) messages += Message(Role.Assistant, listOf(Block.Text("Understood.")))
        messages += rest
    }

    companion object {
        private const val COMPACT_AT = 0.8
        private const val KEEP_RECENT = 8
        private const val PLAN_NOTE =
            "Plan mode is on. Only read. Work out what to do, then answer with a short numbered plan and wait for the user."

        fun estimate(messages: List<Message>) = messages.sumOf { m ->
            m.blocks.sumOf { b ->
                when (b) {
                    is Block.Text -> b.text.length
                    is Block.Thinking -> 0
                    is Block.ToolUse -> b.input.toString().length + b.name.length
                    is Block.ToolResult -> b.content.length
                }
            }
        } / 4

        fun suggestRule(tool: Tool, input: JsonObject): Rule {
            val subject = tool.subject(input)
            val prefix = when (tool.spec.name) {
                "bash" -> subject.trim().split(Regex("\\s+")).let { w ->
                    // "git status" is a useful rule, "git" alone is too wide.
                    if (w.size > 1 && w[0] in GROUPED && w[1].all { it.isLetterOrDigit() || it == '-' }) "${w[0]} ${w[1]}" else subject
                }
                "write", "edit" -> subject.substringBeforeLast('/', "").let { if (it.isEmpty()) subject else "$it/" }
                else -> subject
            }
            return Rule(tool.spec.name, prefix)
        }

        private val GROUPED = setOf("git", "npm", "pip", "python", "python3", "cargo", "go", "make", "gradle", "node", "pkg", "apt")
    }
}
