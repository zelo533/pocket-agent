package pocketagent.tools

import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

data class ShellResult(val output: String, val exitCode: Int, val timedOut: Boolean = false)

/** Where commands run. Android supplies its own shell, and optionally one with adb rights. */
fun interface Shell {
    suspend fun run(command: String, dir: File, timeoutMs: Long): ShellResult
}

class LocalShell(private val shell: String, private val environment: Map<String, String> = emptyMap()) : Shell {
    override suspend fun run(command: String, dir: File, timeoutMs: Long): ShellResult = withContext(Dispatchers.IO) {
        val p = ProcessBuilder(shell, "-c", command).directory(dir).redirectErrorStream(true)
            .apply { environment().putAll(environment) }.start()
        try {
            p.outputStream.close()
            coroutineScope {
                val output = async { readCapped(p) }
                val end = System.nanoTime() + timeoutMs * 1_000_000
                var timedOut = false
                while (p.isAlive) {
                    if (System.nanoTime() > end) { timedOut = true; stop(p); break }
                    delay(25)
                }
                ShellResult(output.await(), if (timedOut) -1 else p.exitValue(), timedOut)
            }
        } finally {
            if (p.isAlive) stop(p)
        }
    }

    private fun stop(p: Process) {
        p.destroy()
        if (!p.waitFor(500, TimeUnit.MILLISECONDS)) p.destroyForcibly()
        // A child that still holds the pipe would keep the reader waiting.
        runCatching { p.inputStream.close() }
    }

    /** Keeps the start and the end: errors are usually last, and the command's shape is first. */
    private fun readCapped(p: Process): String {
        val head = StringBuilder()
        val tail = ArrayDeque<Char>()
        var dropped = 0L
        runCatching {
            p.inputStream.reader().use { r ->
                val buf = CharArray(8192)
                while (true) {
                    val n = r.read(buf)
                    if (n < 0) break
                    for (i in 0 until n) {
                        if (head.length < HEAD) head.append(buf[i])
                        else { tail.addLast(buf[i]); if (tail.size > TAIL) { tail.removeFirst(); dropped++ } }
                    }
                }
            }
        }
        val end = tail.joinToString("")
        return if (dropped > 0) "$head\n... $dropped characters left out ...\n$end" else "$head$end"
    }

    private companion object { const val HEAD = 6_000; const val TAIL = 6_000 }
}

class BashTool(private val about: String) : Tool {
    override val spec = toolSpec(
        "bash", "Run a shell command in the workspace. $about",
        Param("command", "string", "The command"), Param("timeout", "integer", "Seconds, default 120, at most 600", false),
    )
    override fun risk(input: JsonObject, ctx: ToolContext) = if (isReadOnly(input.text("command").orEmpty())) Risk.Read else Risk.Act
    override fun title(input: JsonObject) = input.text("command").orEmpty().lineSequence().firstOrNull().orEmpty()
    override fun subject(input: JsonObject) = input.text("command").orEmpty()
    override suspend fun preview(input: JsonObject, ctx: ToolContext) = Preview.Command(input.need("command"))
    override suspend fun run(input: JsonObject, ctx: ToolContext): ToolOutput {
        val seconds = (input.number("timeout") ?: 120).coerceIn(1, 600)
        val r = ctx.shell.run(input.need("command"), ctx.workspace, seconds * 1000L)
        val text = r.output.trimEnd()
        return when {
            r.timedOut -> ToolOutput("$text\nStopped after $seconds s.".trim(), true)
            r.exitCode != 0 -> ToolOutput("$text\nExit code ${r.exitCode}".trim(), true)
            else -> ToolOutput(text.ifEmpty { "(no output)" })
        }
    }

    companion object {
        private val SAFE = setOf("ls", "pwd", "cat", "head", "tail", "wc", "date", "whoami", "uname", "df", "du", "stat", "file", "basename", "dirname")

        /**
         * True only when nothing in the line can write, run something else or leave the workspace.
         * Anything unclear counts as a change, so the person is asked.
         */
        fun isReadOnly(command: String): Boolean {
            if (command.isBlank() || command.any { it in "><;&`$(){}\\\n~*?[" }) return false
            return command.split("|").all { stage ->
                val words = stage.trim().split(Regex("\\s+"))
                words.first() in SAFE && words.drop(1).none { it.trim('"', '\'').startsWith("/") || ".." in it }
            }
        }
    }
}
