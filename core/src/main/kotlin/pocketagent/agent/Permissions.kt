package pocketagent.agent

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import pocketagent.tools.Risk
import pocketagent.tools.Tool
import pocketagent.tools.ToolContext

@Serializable
enum class Mode {
    /** Reads run; changes and commands ask. */
    Ask,
    /** File edits inside the workspace run too. */
    AcceptEdits,
    /** Reads only; the agent writes a plan. */
    Plan,
    /** Everything runs without asking. */
    Bypass,
}

/** A remembered answer such as bash "git status" or edit "src/". Deny wins over allow. */
@Serializable
data class Rule(val tool: String, val prefix: String, val allow: Boolean = true) {
    fun matches(name: String, subject: String): Boolean {
        if (tool != name) return false
        if (prefix.isEmpty() || subject == prefix) return true
        // "git status" must not cover "git statusx", nor "git status; rm -rf ."
        if (!subject.startsWith(prefix)) return false
        // A folder rule must not reach out of that folder through "..".
        if (name != "bash") return prefix.endsWith("/") && ".." !in subject
        return subject[prefix.length] == ' ' && subject.none { it in ";&|`$><\n(" }
    }
}

enum class Decision { Run, Ask, Refuse }

fun decide(mode: Mode, rules: List<Rule>, tool: Tool, input: JsonObject, ctx: ToolContext): Decision {
    val risk = tool.risk(input, ctx)
    val hits = rules.filter { it.matches(tool.spec.name, tool.subject(input)) }
    return when {
        hits.any { !it.allow } -> Decision.Refuse
        mode == Mode.Plan -> if (risk == Risk.Read) Decision.Run else Decision.Refuse
        mode == Mode.Bypass || risk == Risk.Read || hits.isNotEmpty() -> Decision.Run
        mode == Mode.AcceptEdits && risk == Risk.Edit -> Decision.Run
        else -> Decision.Ask
    }
}
