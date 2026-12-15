package pocketagent.llm

import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Request as HttpRequest

/** The Messages API, with prompt caching on the system prompt, the tools and the latest turn. */
class AnthropicProvider(
    override val config: ProviderConfig,
    private val apiKey: String?,
    private val http: OkHttpClient = defaultHttp,
) : Provider {

    private class Part(val type: String, val id: String = "", val name: String = "") {
        val text = StringBuilder()
        var signature: String? = null
    }

    override fun stream(request: Request) = run {
        val parts = sortedMapOf<Int, Part>()
        var stop = Stop.Other
        var usage = Usage()
        sseFlow(http, builder("/v1/messages").json(body(request)).build(), onData = { data ->
            val o = AppJson.parseToJsonElement(data).jsonObject
            when (o["type"].str) {
                "error" -> throw ProviderException((o["error"] as? JsonObject)?.get("message").str ?: "The server reported an error.")
                "message_start" -> (o["message"]?.jsonObject?.get("usage") as? JsonObject)?.let { u ->
                    val cached = u["cache_read_input_tokens"].int
                    usage = Usage(u["input_tokens"].int + u["cache_creation_input_tokens"].int + cached, 0, cached)
                }
                "content_block_start" -> {
                    val b = o.getValue("content_block").jsonObject
                    val p = Part(b["type"].str.orEmpty(), b["id"].str.orEmpty(), b["name"].str.orEmpty())
                    parts[o["index"].int] = p
                    if (p.type == "tool_use") send(StreamEvent.ToolStarted(p.id, p.name))
                }
                "content_block_delta" -> {
                    val d = o.getValue("delta").jsonObject
                    val p = parts.getValue(o["index"].int)
                    when (d["type"].str) {
                        "text_delta" -> d["text"].str?.let { p.text.append(it); send(StreamEvent.Text(it)) }
                        "thinking_delta" -> d["thinking"].str?.let { p.text.append(it); send(StreamEvent.Thinking(it)) }
                        "signature_delta" -> p.signature = p.signature.orEmpty() + d["signature"].str.orEmpty()
                        "input_json_delta" -> p.text.append(d["partial_json"].str.orEmpty())
                    }
                }
                "message_delta" -> {
                    usage = usage.copy(output = (o["usage"] as? JsonObject)?.get("output_tokens").int)
                    stop = when ((o["delta"] as? JsonObject)?.get("stop_reason").str) {
                        "end_turn", "stop_sequence" -> Stop.EndTurn
                        "tool_use" -> Stop.ToolUse
                        "max_tokens" -> Stop.MaxTokens
                        else -> Stop.Other
                    }
                }
            }
        }, onEnd = {
            val blocks = parts.values.mapNotNull { p ->
                when (p.type) {
                    "text" -> Block.Text(p.text.toString()).takeIf { p.text.isNotBlank() }
                    "thinking" -> Block.Thinking(p.text.toString(), p.signature)
                    "tool_use" -> Block.ToolUse(p.id, p.name, parseArguments(p.text.toString()))
                    else -> null
                }
            }
            send(StreamEvent.Done(Message(Role.Assistant, blocks), stop, usage))
        })
    }

    override suspend fun models() = (getJson(http, builder("/v1/models?limit=100").get().build())["data"] as? JsonArray).orEmpty()
        .mapNotNull { it.jsonObject["id"].str }

    private fun builder(path: String) = HttpRequest.Builder().url(config.baseUrl.trimEnd('/') + path)
        .header("anthropic-version", "2023-06-01")
        .apply { if (!apiKey.isNullOrBlank()) header("x-api-key", apiKey) }

    internal fun body(r: Request) = buildJsonObject {
        put("model", config.model)
        put("stream", true)
        put("max_tokens", minOf(r.maxTokens, config.maxOutputTokens))
        putJsonArray("system") {
            if (r.system.isNotBlank()) addJsonObject { put("type", "text"); put("text", r.system); cache() }
        }
        if (r.tools.isNotEmpty()) putJsonArray("tools") {
            r.tools.forEach { t -> addJsonObject { put("name", t.name); put("description", t.description); put("input_schema", t.schema) } }
        }
        putJsonArray("messages") {
            r.messages.forEachIndexed { i, m ->
                addJsonObject {
                    put("role", if (m.role == Role.User) "user" else "assistant")
                    putJsonArray("content") {
                        // Thinking without a signature came from another provider and would be rejected.
                        val blocks = m.blocks.filterNot { it is Block.Thinking && it.signature == null }
                        blocks.forEachIndexed { j, b ->
                            addJsonObject {
                                when (b) {
                                    is Block.Text -> { put("type", "text"); put("text", b.text) }
                                    is Block.Thinking -> { put("type", "thinking"); put("thinking", b.text); put("signature", b.signature) }
                                    is Block.ToolUse -> { put("type", "tool_use"); put("id", b.id); put("name", b.name); put("input", b.input) }
                                    is Block.ToolResult -> {
                                        put("type", "tool_result"); put("tool_use_id", b.id); put("content", b.content)
                                        if (b.isError) put("is_error", true)
                                    }
                                }
                                if (i == r.messages.lastIndex && j == blocks.lastIndex && b !is Block.Thinking) cache()
                            }
                        }
                    }
                }
            }
        }
    }

    private fun JsonObjectBuilder.cache() = putJsonObject("cache_control") { put("type", "ephemeral") }
}
