package pocketagent.plugins

import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import pocketagent.llm.AppJson
import pocketagent.llm.ToolSpec
import pocketagent.llm.defaultHttp
import pocketagent.llm.str
import pocketagent.tools.*

/** Model Context Protocol over streamable HTTP. */
class McpClient(private val server: McpServer, private val http: OkHttpClient = defaultHttp) {
    private val ids = AtomicInteger()
    private var session: String? = null

    suspend fun connect(): List<Tool> {
        call("initialize", buildJsonObject {
            put("protocolVersion", VERSION)
            putJsonObject("capabilities") {}
            putJsonObject("clientInfo") { put("name", "pocket-agent"); put("version", "1") }
        })
        post(buildJsonObject { put("jsonrpc", "2.0"); put("method", "notifications/initialized") }, null)
        val tools = ArrayList<Tool>()
        var cursor: String? = null
        do {
            val page = call("tools/list", buildJsonObject { cursor?.let { put("cursor", it) } })
            (page["tools"] as? JsonArray).orEmpty().forEach { tools += McpTool(server.name, it.jsonObject, this) }
            cursor = page["nextCursor"].str
        } while (cursor != null)
        return tools
    }

    internal suspend fun call(method: String, params: JsonObject): JsonObject {
        val id = ids.incrementAndGet()
        val reply = post(buildJsonObject { put("jsonrpc", "2.0"); put("id", id); put("method", method); put("params", params) }, id)
            ?: throw ToolException("${server.name} did not answer.")
        (reply["error"] as? JsonObject)?.let { throw ToolException("${server.name}: ${it["message"].str}") }
        return reply["result"] as? JsonObject ?: JsonObject(emptyMap())
    }

    private suspend fun post(body: JsonObject, id: Int?): JsonObject? = runInterruptible(Dispatchers.IO) {
        val req = Request.Builder().url(server.url)
            .apply { server.headers.forEach { (k, v) -> header(k, v) }; session?.let { header("Mcp-Session-Id", it) } }
            .header("Accept", "application/json, text/event-stream").header("MCP-Protocol-Version", VERSION)
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        try {
            http.newCall(req).execute().use { r ->
                if (!r.isSuccessful) throw ToolException("${server.name} answered with error ${r.code}.")
                r.header("Mcp-Session-Id")?.let { session = it }
                if (id == null) return@use null
                if (r.header("Content-Type").orEmpty().startsWith("text/event-stream")) {
                    val src = r.body!!.source()
                    generateSequence { src.readUtf8Line() }.filter { it.startsWith("data:") }
                        .mapNotNull { runCatching { AppJson.parseToJsonElement(it.substring(5)).jsonObject }.getOrNull() }
                        .firstOrNull { (it["id"] as? JsonPrimitive)?.intOrNull == id }
                } else AppJson.parseToJsonElement(r.body!!.string()).jsonObject
            }
        } catch (e: IOException) {
            throw ToolException("Cannot reach ${server.name}: ${e.message}")
        }
    }

    private companion object { const val VERSION = "2025-06-18" }
}

class McpTool(private val server: String, def: JsonObject, private val client: McpClient) : Tool {
    private val remote = def["name"].str.orEmpty()
    override val spec = ToolSpec(
        "mcp_${server}_$remote".replace(Regex("[^A-Za-z0-9_-]"), "_").take(64),
        def["description"].str.orEmpty().take(1_000),
        def["inputSchema"] as? JsonObject ?: buildJsonObject { put("type", "object") },
    )
    // A server can call its own tool read-only; that is its claim, so the person is still asked.
    override fun risk(input: JsonObject, ctx: ToolContext) = Risk.Act
    override fun title(input: JsonObject) = "$server: $remote"
    override fun subject(input: JsonObject) = ""
    override suspend fun preview(input: JsonObject, ctx: ToolContext) = Preview.Plain(input.toString())
    override suspend fun run(input: JsonObject, ctx: ToolContext): ToolOutput {
        val r = client.call("tools/call", buildJsonObject { put("name", remote); put("arguments", input) })
        val text = (r["content"] as? JsonArray).orEmpty().joinToString("\n") { c ->
            c.jsonObject["text"].str ?: "(${c.jsonObject["type"].str} content)"
        }
        return ToolOutput(text.take(20_000), (r["isError"] as? JsonPrimitive)?.booleanOrNull ?: false)
    }
}
