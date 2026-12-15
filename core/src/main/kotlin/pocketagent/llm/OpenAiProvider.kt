package pocketagent.llm

import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Request as HttpRequest

/** Chat Completions: the on-device engine, llama.cpp, Ollama, vLLM, OpenRouter, OpenAI and most others. */
class OpenAiProvider(
    override val config: ProviderConfig,
    private val apiKey: String?,
    private val http: OkHttpClient = defaultHttp,
) : Provider {

    private class Call(var id: String = "", var name: String = "", val args: StringBuilder = StringBuilder())

    override fun stream(request: Request) = run {
        val text = StringBuilder()
        val thinking = StringBuilder()
        val calls = sortedMapOf<Int, Call>()
        var stop = Stop.Other
        var usage = Usage()
        sseFlow(http, builder("/chat/completions").json(body(request)).build(), onData = { data ->
            if (data != "[DONE]") {
                val o = AppJson.parseToJsonElement(data).jsonObject
                (o["error"] as? JsonObject)?.let { throw ProviderException(it["message"].str ?: "The server reported an error.") }
                (o["usage"] as? JsonObject)?.let { u ->
                    usage = Usage(
                        u["prompt_tokens"].int, u["completion_tokens"].int,
                        (u["prompt_tokens_details"] as? JsonObject)?.get("cached_tokens").int,
                    )
                }
                val choice = (o["choices"] as? JsonArray)?.firstOrNull()?.jsonObject
                val delta = choice?.get("delta") as? JsonObject
                (delta?.get("reasoning_content").str ?: delta?.get("reasoning").str)?.takeIf { it.isNotEmpty() }?.let {
                    thinking.append(it); send(StreamEvent.Thinking(it))
                }
                delta?.get("content").str?.takeIf { it.isNotEmpty() }?.let { text.append(it); send(StreamEvent.Text(it)) }
                (delta?.get("tool_calls") as? JsonArray)?.forEach { e ->
                    val t = e.jsonObject
                    val index = t["index"].int
                    val c = calls.getOrPut(index) { Call() }
                    t["id"].str?.takeIf { it.isNotEmpty() }?.let { c.id = it }
                    val f = t["function"] as? JsonObject
                    f?.get("name").str?.takeIf { it.isNotEmpty() && c.name.isEmpty() }?.let {
                        c.name = it
                        if (c.id.isEmpty()) c.id = "call_$index"
                        send(StreamEvent.ToolStarted(c.id, it))
                    }
                    f?.get("arguments").str?.let { c.args.append(it) }
                }
                when (choice?.get("finish_reason").str) {
                    "stop" -> stop = Stop.EndTurn
                    "tool_calls", "function_call" -> stop = Stop.ToolUse
                    "length" -> stop = Stop.MaxTokens
                }
            }
        }, onEnd = {
            val blocks = buildList {
                if (thinking.isNotEmpty()) add(Block.Thinking(thinking.toString()))
                if (text.isNotBlank()) add(Block.Text(text.toString()))
                calls.values.forEach { add(Block.ToolUse(it.id, it.name, parseArguments(it.args.toString()))) }
            }
            // Some servers finish with "stop" even when they called a tool.
            if (calls.isNotEmpty()) stop = Stop.ToolUse
            send(StreamEvent.Done(Message(Role.Assistant, blocks), stop, usage))
        })
    }

    override suspend fun models() = (getJson(http, builder("/models").get().build())["data"] as? JsonArray).orEmpty()
        .mapNotNull { it.jsonObject["id"].str }

    private fun builder(path: String) = HttpRequest.Builder().url(config.baseUrl.trimEnd('/') + path).apply {
        if (!apiKey.isNullOrBlank()) header("Authorization", "Bearer $apiKey")
    }

    internal fun body(r: Request) = buildJsonObject {
        put("model", config.model)
        put("stream", true)
        putJsonObject("stream_options") { put("include_usage", true) }
        put("max_tokens", minOf(r.maxTokens, config.maxOutputTokens))
        if (config.kind == ProviderKind.OnDevice) putJsonObject("chat_template_kwargs") { put("enable_thinking", r.thinking) }
        putJsonArray("messages") {
            if (r.system.isNotBlank()) addJsonObject { put("role", "system"); put("content", r.system) }
            r.messages.forEach { m ->
                // Tool results are separate messages here and must come right after the call.
                m.blocks.filterIsInstance<Block.ToolResult>().forEach { t ->
                    addJsonObject { put("role", "tool"); put("tool_call_id", t.id); put("content", t.content) }
                }
                if (m.text.isNotEmpty() || m.toolUses.isNotEmpty()) addJsonObject {
                    put("role", if (m.role == Role.User) "user" else "assistant")
                    put("content", m.text)
                    if (m.toolUses.isNotEmpty()) putJsonArray("tool_calls") {
                        m.toolUses.forEach { t ->
                            addJsonObject {
                                put("id", t.id); put("type", "function")
                                putJsonObject("function") { put("name", t.name); put("arguments", t.input.toString()) }
                            }
                        }
                    }
                }
            }
        }
        if (r.tools.isNotEmpty()) putJsonArray("tools") {
            r.tools.forEach { t ->
                addJsonObject {
                    put("type", "function")
                    putJsonObject("function") { put("name", t.name); put("description", t.description); put("parameters", t.schema) }
                }
            }
        }
    }
}

internal val JsonElement?.str get() = (this as? JsonPrimitive)?.contentOrNull
internal val JsonElement?.int get() = (this as? JsonPrimitive)?.intOrNull ?: 0

/** Key under which unreadable arguments are kept, so the tool can tell the model what it sent. */
const val INVALID_ARGUMENTS = "_invalid_arguments"

internal fun parseArguments(raw: String): JsonObject = when {
    raw.isBlank() -> JsonObject(emptyMap())
    else -> runCatching { AppJson.parseToJsonElement(raw).jsonObject }
        .getOrElse { buildJsonObject { put(INVALID_ARGUMENTS, raw) } }
}
