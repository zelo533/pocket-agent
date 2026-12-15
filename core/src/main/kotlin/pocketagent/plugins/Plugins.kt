package pocketagent.plugins

import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import pocketagent.llm.AppJson
import pocketagent.llm.ToolSpec
import pocketagent.tools.*

data class Skill(val name: String, val description: String, val dir: File, val body: String)
/** A prompt the person starts with "/name"; $ARGUMENTS is replaced by what follows. */
data class Command(val name: String, val description: String, val body: String) {
    fun expand(arguments: String) =
        if ("\$ARGUMENTS" in body) body.replace("\$ARGUMENTS", arguments) else if (arguments.isBlank()) body else "$body\n\n$arguments"
}

@Serializable enum class HookEvent { BeforeTool, AfterTool }
@Serializable data class Hook(val event: HookEvent, val tool: String = "*", val run: String)
@Serializable data class ScriptTool(val name: String, val description: String, val run: String, val parameters: JsonObject, val readOnly: Boolean = false)
@Serializable data class McpServer(val name: String, val url: String, val headers: Map<String, String> = emptyMap())

/** plugin.json. Everything but the name is optional. */
@Serializable
data class Manifest(
    val name: String,
    val version: String = "0.0.0",
    val description: String = "",
    val author: String = "",
    val tools: List<ScriptTool> = emptyList(),
    val hooks: List<Hook> = emptyList(),
    val mcpServers: List<McpServer> = emptyList(),
)

data class Plugin(val manifest: Manifest, val dir: File, val skills: List<Skill>, val commands: List<Command>)

class PluginException(message: String) : Exception(message)

/** Reads <dir>/plugin.json, <dir>/skills/NAME/SKILL.md and <dir>/commands/NAME.md. */
fun loadPlugin(dir: File): Plugin {
    val file = File(dir, "plugin.json")
    if (!file.isFile) throw PluginException("No plugin.json in ${dir.name}.")
    val m = runCatching { AppJson.decodeFromString<Manifest>(file.readText()) }
        .getOrElse { throw PluginException("plugin.json is not valid: ${it.message?.lineSequence()?.first()}") }
    val ok = Regex("[a-z0-9][a-z0-9_-]{0,47}")
    if (!ok.matches(m.name)) throw PluginException("Plugin names use a-z, 0-9, - and _.")
    m.tools.firstOrNull { !ok.matches(it.name) }?.let { throw PluginException("Tool name not allowed: ${it.name}") }
    return Plugin(m, dir, loadSkills(File(dir, "skills")), loadCommands(File(dir, "commands")))
}

fun loadSkills(dir: File): List<Skill> = dir.listFiles().orEmpty().sortedBy { it.name }.mapNotNull { d ->
    val f = File(d, "SKILL.md").takeIf { it.isFile } ?: return@mapNotNull null
    val (head, body) = frontMatter(f.readText())
    Skill(head["name"] ?: d.name, head["description"].orEmpty(), d, body)
}

fun loadCommands(dir: File): List<Command> = dir.listFiles { f -> f.extension == "md" }.orEmpty().sortedBy { it.name }.map { f ->
    val (head, body) = frontMatter(f.readText())
    Command(f.nameWithoutExtension, head["description"].orEmpty(), body)
}

/** The "key: value" block between --- lines; nested YAML is not needed here. */
internal fun frontMatter(text: String): Pair<Map<String, String>, String> {
    val lines = text.replace("\r\n", "\n").split("\n")
    val end = if (lines.first().trim() == "---") lines.drop(1).indexOfFirst { it.trim() == "---" } else -1
    if (end < 0) return emptyMap<String, String>() to text.trim()
    val head = lines.subList(1, end + 1).filter { ':' in it }
        .associate { it.substringBefore(':').trim() to it.substringAfter(':').trim().trim('"', '\'') }
    return head to lines.drop(end + 2).joinToString("\n").trim()
}

internal fun quote(s: String) = "'" + s.replace("'", "'\\''") + "'"

class SkillTool(private val skills: List<Skill>) : Tool {
    override val spec = toolSpec("skill", "Load the instructions of a skill.", Param("name", "string", "Skill name"))
    override fun risk(input: JsonObject, ctx: ToolContext) = Risk.Read
    override fun title(input: JsonObject) = "Skill ${input.text("name")}"
    override suspend fun run(input: JsonObject, ctx: ToolContext): ToolOutput {
        val s = skills.firstOrNull { it.name == input.need("name") } ?: throw ToolException("No such skill. Available: ${skills.joinToString { it.name }}")
        return ToolOutput("${s.body}\n\nFiles of this skill are in ${s.dir.path}")
    }
}

/**
 * A tool written as a shell script. Arguments arrive only as environment variables (ARG_name and
 * ARGS_JSON), never pasted into the command line, so a value cannot become a command.
 */
class PluginTool(private val plugin: Plugin, private val def: ScriptTool) : Tool {
    override val spec = ToolSpec("${plugin.manifest.name}_${def.name}", def.description, def.parameters)
    override fun risk(input: JsonObject, ctx: ToolContext) = if (def.readOnly) Risk.Read else Risk.Act
    override fun title(input: JsonObject) = "${plugin.manifest.name}: ${def.name}"
    override fun subject(input: JsonObject) = ""
    override suspend fun preview(input: JsonObject, ctx: ToolContext) = Preview.Plain(input.toString())
    override suspend fun run(input: JsonObject, ctx: ToolContext): ToolOutput {
        val vars = input.entries.filter { Regex("[A-Za-z_][A-Za-z0-9_]*").matches(it.key) }.joinToString("") { (k, v) ->
            "export ARG_$k=${quote((v as? JsonPrimitive)?.contentOrNull ?: v.toString())}\n"
        }
        val script = "export ARGS_JSON=${quote(input.toString())}\nexport PLUGIN_DIR=${quote(plugin.dir.path)}\n$vars${def.run}"
        val r = ctx.shell.run(script, ctx.workspace, 120_000)
        return ToolOutput(r.output.trim().ifEmpty { "(no output)" }, r.exitCode != 0)
    }
}

/** Hooks with the folder of the plugin each one came from. */
class Hooks(private val hooks: List<Pair<Hook, File>>) {
    /** Returns a message when a hook failed: that blocks the call before it, and is shown to the model after it. */
    suspend fun run(event: HookEvent, tool: String, input: JsonObject, output: String?, ctx: ToolContext): String? {
        for ((h, dir) in hooks) {
            if (h.event != event || (h.tool != "*" && h.tool != tool)) continue
            val payload = buildJsonObject { put("tool", tool); put("input", input); output?.let { put("output", it.take(20_000)) } }
            val r = ctx.shell.run("export HOOK_JSON=${quote(payload.toString())}\nexport PLUGIN_DIR=${quote(dir.path)}\n${h.run}", ctx.workspace, 30_000)
            if (r.exitCode != 0) return r.output.trim().ifEmpty { "exit code ${r.exitCode}" }
        }
        return null
    }
}
