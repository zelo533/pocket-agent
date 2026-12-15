package pocketagent.llm

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

val AppJson = Json { ignoreUnknownKeys = true; encodeDefaults = false; explicitNulls = false }

@Serializable
enum class Role { @SerialName("user") User, @SerialName("assistant") Assistant }

/** One part of a message. Tool results travel in user messages, as in the Anthropic API. */
@Serializable
sealed interface Block {
    @Serializable @SerialName("text")
    data class Text(val text: String) : Block

    @Serializable @SerialName("thinking")
    data class Thinking(val text: String, val signature: String? = null) : Block

    @Serializable @SerialName("tool_use")
    data class ToolUse(val id: String, val name: String, val input: JsonObject) : Block

    @Serializable @SerialName("tool_result")
    data class ToolResult(val id: String, val content: String, val isError: Boolean = false) : Block
}

@Serializable
data class Message(val role: Role, val blocks: List<Block>) {
    val text get() = blocks.filterIsInstance<Block.Text>().joinToString("") { it.text }
    val toolUses get() = blocks.filterIsInstance<Block.ToolUse>()

    companion object { fun user(text: String) = Message(Role.User, listOf(Block.Text(text))) }
}

data class ToolSpec(val name: String, val description: String, val schema: JsonObject)

data class Request(
    val system: String,
    val messages: List<Message>,
    val tools: List<ToolSpec> = emptyList(),
    val maxTokens: Int = 4096,
    val thinking: Boolean = false,
)

@Serializable
data class Usage(val input: Int = 0, val output: Int = 0, val cachedInput: Int = 0) {
    operator fun plus(o: Usage) = Usage(input + o.input, output + o.output, cachedInput + o.cachedInput)
}

enum class Stop { EndTurn, ToolUse, MaxTokens, Other }

sealed interface StreamEvent {
    data class Text(val delta: String) : StreamEvent
    data class Thinking(val delta: String) : StreamEvent
    /** The model began a tool call; its arguments are still arriving. */
    data class ToolStarted(val id: String, val name: String) : StreamEvent
    data class Done(val message: Message, val stop: Stop, val usage: Usage) : StreamEvent
}

@Serializable
enum class ProviderKind { OnDevice, OpenAiCompatible, Anthropic }

/** Where a model runs. The phone, a machine you host, and a paid API differ only in these fields. */
@Serializable
data class ProviderConfig(
    val id: String,
    val name: String,
    val kind: ProviderKind,
    val baseUrl: String,
    val model: String,
    val contextTokens: Int = 32_768,
    val maxOutputTokens: Int = 4096,
)

interface Provider {
    val config: ProviderConfig
    fun stream(request: Request): Flow<StreamEvent>
    suspend fun models(): List<String>
}

class ProviderException(message: String, val status: Int? = null, cause: Throwable? = null) : Exception(message, cause) {
    val retryable get() = status == null || status == 408 || status == 429 || status >= 500
}
