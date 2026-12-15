package pocketagent.tools

import java.io.File
import kotlinx.serialization.json.*
import pocketagent.llm.ToolSpec

/** What a call can do, which decides when the person is asked. */
enum class Risk { Read, Edit, Act }

data class ToolOutput(val text: String, val isError: Boolean = false)

/** What the person sees before saying yes. */
sealed interface Preview {
    data class Diff(val path: String, val lines: List<DiffLine>) : Preview
    data class Command(val command: String) : Preview
    data class Plain(val text: String) : Preview
}

class ToolException(message: String) : Exception(message)

/** Per-conversation state shared by the tools. */
class ToolContext(val workspace: File, val shell: Shell) {
    /** Files the model has seen, with the time they had then, so it never edits blind. */
    private val seen = HashMap<String, Long>()

    fun resolve(path: String): File = (if (path.startsWith("/")) File(path) else File(workspace, path)).canonicalFile
    fun inWorkspace(f: File): Boolean {
        val root = workspace.canonicalPath
        return f.path == root || f.path.startsWith("$root/")
    }
    fun label(f: File): String = if (inWorkspace(f)) f.toRelativeString(workspace.canonicalFile).ifEmpty { "." } else f.path
    fun markSeen(f: File) { seen[f.path] = f.lastModified() }
    fun requireSeen(f: File) {
        val t = seen[f.path] ?: throw ToolException("Read ${label(f)} before changing it.")
        if (t != f.lastModified()) throw ToolException("${label(f)} changed since you read it. Read it again.")
    }
}

interface Tool {
    val spec: ToolSpec
    fun risk(input: JsonObject, ctx: ToolContext): Risk
    /** Short line for the transcript, e.g. "Read src/main.py". */
    fun title(input: JsonObject): String
    /** Text a permission rule is matched against. */
    fun subject(input: JsonObject): String = title(input)
    suspend fun preview(input: JsonObject, ctx: ToolContext): Preview? = null
    suspend fun run(input: JsonObject, ctx: ToolContext): ToolOutput
}

data class Param(val name: String, val type: String, val description: String, val required: Boolean = true)

fun toolSpec(name: String, description: String, vararg params: Param) = ToolSpec(name, description, buildJsonObject {
    put("type", "object")
    putJsonObject("properties") {
        params.forEach { p -> putJsonObject(p.name) { put("type", p.type); put("description", p.description) } }
    }
    putJsonArray("required") { params.filter { it.required }.forEach { add(it.name) } }
})

internal fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
internal fun JsonObject.need(key: String): String = text(key) ?: throw ToolException("Missing parameter: $key")
internal fun JsonObject.number(key: String): Int? = (this[key] as? JsonPrimitive)?.let { it.intOrNull ?: it.doubleOrNull?.toInt() }
internal fun JsonObject.flag(key: String): Boolean = (this[key] as? JsonPrimitive)?.booleanOrNull ?: false
