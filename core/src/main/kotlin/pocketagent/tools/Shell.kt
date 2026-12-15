package pocketagent.tools

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

data class ShellResult(val output: String, val exitCode: Int, val timedOut: Boolean = false)

/** Where commands run. Android supplies its own shell, and optionally one with adb rights. */
fun interface Shell {
    suspend fun run(command: String, dir: File, timeoutMs: Long): ShellResult
}

class LocalShell(private val shell: String, private val environment: Map<String, String> = emptyMap()) : Shell {
    /** Gives the command its own process group, so stopping it also stops what it started. */
    private val setsid = listOf("/system/bin/setsid", "/usr/bin/setsid", "/bin/setsid").firstOrNull { File(it).canExecute() }

    override suspend fun run(command: String, dir: File, timeoutMs: Long): ShellResult = withContext(Dispatchers.IO) {
        val line = listOfNotNull(setsid, "-w".takeIf { setsid != null }, shell, "-c", "echo $$\n$command")
        val p = ProcessBuilder(line).directory(dir).redirectErrorStream(true)
            .apply { environment().putAll(environment) }.start()
        val output = Capture()
        var finished = false
        try {
            p.outputStream.close()
            val end = System.nanoTime() + timeoutMs * 1_000_000
            val stream = p.inputStream
            val buf = ByteArray(8192)
            var timedOut = false
            // Polling instead of a blocking read: a background child can hold the pipe open for ever.
            while (true) {
                val alive = p.isAlive
                val ready = stream.available()
                if (ready > 0) output.add(buf, stream.read(buf, 0, minOf(ready, buf.size)))
                else if (!alive) break
                else delay(15)
                if (System.nanoTime() > end) { timedOut = true; break }
            }
            finished = !timedOut
            ShellResult(output.text(), if (timedOut) -1 else p.exitValue(), timedOut)
        } finally {
            if (!finished) stop(p, output.pid)
        }
    }

    private fun stop(p: Process, pid: Int?) {
        if (setsid != null && pid != null) {
            runCatching { ProcessBuilder(shell, "-c", "kill -9 -- -$pid").redirectErrorStream(true).start().waitFor(2, TimeUnit.SECONDS) }
        }
        p.destroyForcibly()
    }

    /** Keeps the start and the end: errors are usually last, and the command's shape is first. */
    private class Capture {
        private val head = ByteArrayOutputStream()
        private val tail = ArrayDeque<Byte>()
        private var dropped = 0L
        private var first: String? = null
        val pid get() = first?.toIntOrNull()

        fun add(b: ByteArray, n: Int) {
            for (i in 0 until n) when {
                first == null && b[i] == '\n'.code.toByte() -> { first = head.toByteArray().decodeToString().trim(); head.reset() }
                first == null || head.size() < HEAD -> head.write(b[i].toInt())
                else -> { tail.addLast(b[i]); if (tail.size > TAIL) { tail.removeFirst(); dropped++ } }
            }
        }

        fun text(): String {
            val a = head.toByteArray()
            val z = tail.toByteArray()
            return if (dropped > 0) "${a.decodeToString()}\n... $dropped bytes left out ...\n${z.decodeToString()}" else (a + z).decodeToString()
        }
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
