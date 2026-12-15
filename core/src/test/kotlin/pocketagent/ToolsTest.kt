package pocketagent

import java.io.File
import java.nio.file.Files
import kotlin.test.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import pocketagent.agent.*
import pocketagent.tools.*

class ToolsTest {
    private val dir: File = Files.createTempDirectory("ws").toFile().canonicalFile
    private val ctx = ToolContext(dir, LocalShell("/bin/sh"))
    private fun args(vararg p: Pair<String, Any>) = buildJsonObject {
        p.forEach { (k, v) -> when (v) { is Boolean -> put(k, v); is Int -> put(k, v); else -> put(k, v.toString()) } }
    }
    private fun run(t: Tool, vararg p: Pair<String, Any>) = runBlocking { t.run(args(*p), ctx) }
    @AfterTest fun clean() { dir.deleteRecursively() }

    @Test fun editNeedsAReadFirstAndAUniqueMatch() {
        File(dir, "a.txt").writeText("one\ntwo\ntwo\n")
        assertFailsWith<ToolException> { run(EditTool, "path" to "a.txt", "old" to "one", "new" to "1") }
        run(ReadTool, "path" to "a.txt")
        assertFailsWith<ToolException> { run(EditTool, "path" to "a.txt", "old" to "two", "new" to "2") }
        run(EditTool, "path" to "a.txt", "old" to "one", "new" to "1")
        run(EditTool, "path" to "a.txt", "old" to "two", "new" to "2", "all" to true)
        assertEquals("1\n2\n2\n", File(dir, "a.txt").readText())
    }

    @Test fun editRefusesAFileChangedSinceTheRead() {
        val f = File(dir, "a.txt").apply { writeText("one\n") }
        run(ReadTool, "path" to "a.txt")
        f.writeText("other\n"); f.setLastModified(f.lastModified() + 5_000)
        assertFailsWith<ToolException> { run(EditTool, "path" to "a.txt", "old" to "other", "new" to "x") }
    }

    @Test fun searchFindsFilesAndLines() {
        File(dir, "src/deep").mkdirs()
        File(dir, "src/deep/x.kt").writeText("val answer = 42\n"); File(dir, "top.kt").writeText("nothing\n")
        assertEquals(setOf("src/deep/x.kt", "top.kt"), run(GlobTool, "pattern" to "*.kt").text.lines().toSet())
        assertEquals("src/deep/x.kt:1: val answer = 42", run(GrepTool, "pattern" to "answer\\s=").text)
    }

    @Test fun shellReportsExitCodeAndStopsOnTimeout() {
        val bash = BashTool("")
        assertEquals("hi", run(bash, "command" to "echo hi").text)
        assertTrue(run(bash, "command" to "echo bad; exit 3").let { it.isError && "Exit code 3" in it.text })
        val t = System.nanoTime()
        assertTrue(run(bash, "command" to "sleep 30", "timeout" to 1).isError)
        assertTrue(System.nanoTime() - t < 10_000_000_000)
    }

    @Test fun onlyPlainReadsCountAsReadOnly() {
        listOf("ls -la", "cat a.txt | head -5", "pwd").forEach { assertTrue(BashTool.isReadOnly(it), it) }
        listOf("ls; rm x", "cat /etc/passwd", "cat ../x", "ls > f", "echo \$(id)", "rm x", "ls && rm x", "cat ~/x", "find . -delete", "")
            .forEach { assertFalse(BashTool.isReadOnly(it), it) }
    }

    @Test fun modesDecideWhatRuns() {
        val read = args("path" to "a.txt"); val edit = args("path" to "a.txt", "content" to "x"); val outside = args("path" to "/etc/hosts", "content" to "x")
        fun d(m: Mode, t: Tool, i: JsonObject, vararg r: Rule) = decide(m, r.toList(), t, i, ctx)
        assertEquals(Decision.Run, d(Mode.Ask, ReadTool, read)); assertEquals(Decision.Ask, d(Mode.Ask, WriteTool, edit))
        assertEquals(Decision.Ask, d(Mode.Ask, ReadTool, args("path" to "/etc/hosts")))
        assertEquals(Decision.Run, d(Mode.AcceptEdits, WriteTool, edit)); assertEquals(Decision.Ask, d(Mode.AcceptEdits, WriteTool, outside))
        assertEquals(Decision.Refuse, d(Mode.Plan, WriteTool, edit)); assertEquals(Decision.Run, d(Mode.Bypass, WriteTool, outside))
        assertEquals(Decision.Refuse, d(Mode.Bypass, WriteTool, edit, Rule("write", "a.txt", allow = false)))
    }

    @Test fun rulesCannotBeStretched() {
        val r = Rule("bash", "git status")
        assertTrue(r.matches("bash", "git status -s"))
        listOf("git statusx", "git status; rm -rf .", "git status && x", "git status \$(x)", "git status\nrm x").forEach { assertFalse(r.matches("bash", it), it) }
        assertTrue(Rule("edit", "src/").matches("edit", "src/a.kt")); assertFalse(Rule("edit", "src/").matches("edit", "src/../x"))
    }

    @Test fun diffShowsChangesWithNumbers() {
        val d = diffLines("a\nb\nc\n", "a\nx\nc\n")
        assertEquals(listOf(Change.Same, Change.Removed, Change.Added, Change.Same), d.map { it.change })
        assertEquals(2, d[1].oldNumber); assertEquals(2, d[2].newNumber)
        assertTrue(diffLines("same\n", "same\n").isEmpty())
    }
}
