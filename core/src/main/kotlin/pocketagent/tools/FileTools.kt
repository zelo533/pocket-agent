package pocketagent.tools

import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

private const val MAX_READ_LINES = 600
private const val MAX_LINE = 1_000
private const val MAX_FILE = 5_000_000L

private fun readText(f: File, label: String): String {
    if (!f.exists()) throw ToolException("$label does not exist.")
    if (f.isDirectory) throw ToolException("$label is a folder. Use glob or bash to list it.")
    if (f.length() > MAX_FILE) throw ToolException("$label is too large to read (${f.length() / 1_000_000} MB).")
    val bytes = f.readBytes()
    if (bytes.take(8_000).any { it == 0.toByte() }) throw ToolException("$label is a binary file.")
    return bytes.decodeToString()
}

private fun writeText(f: File, text: String) {
    f.parentFile?.mkdirs()
    // Write beside the target and rename, so a crash never leaves half a file.
    val tmp = File.createTempFile(".pocket", null, f.parentFile)
    try {
        tmp.writeText(text)
        if (f.exists()) tmp.setExecutable(f.canExecute())
        Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING)
    } finally {
        tmp.delete()
    }
}

/** Reading inside the workspace is free; anything outside it is worth a question. */
private fun readRisk(path: String?, ctx: ToolContext) =
    if (path == null || ctx.inWorkspace(ctx.resolve(path))) Risk.Read else Risk.Act

private fun writeRisk(path: String?, ctx: ToolContext) =
    if (path != null && ctx.inWorkspace(ctx.resolve(path))) Risk.Edit else Risk.Act

object ReadTool : Tool {
    override val spec = toolSpec(
        "read", "Read a text file. Lines are numbered.",
        Param("path", "string", "File path"),
        Param("offset", "integer", "First line to read", false),
        Param("limit", "integer", "Number of lines", false),
    )
    override fun risk(input: JsonObject, ctx: ToolContext) = readRisk(input.text("path"), ctx)
    override fun title(input: JsonObject) = "Read ${input.text("path")}"
    override fun subject(input: JsonObject) = input.text("path").orEmpty()
    override suspend fun run(input: JsonObject, ctx: ToolContext) = withContext(Dispatchers.IO) {
        val f = ctx.resolve(input.need("path"))
        val lines = readText(f, ctx.label(f)).removeSuffix("\n").split("\n")
        ctx.markSeen(f)
        val from = (input.number("offset") ?: 1).coerceAtLeast(1)
        val count = (input.number("limit") ?: MAX_READ_LINES).coerceIn(1, MAX_READ_LINES)
        if (from > lines.size) throw ToolException("${ctx.label(f)} has only ${lines.size} lines.")
        val part = lines.drop(from - 1).take(count)
        val body = part.withIndex().joinToString("\n") { (i, l) -> "${from + i}\t${l.take(MAX_LINE)}" }
        val end = from + part.size - 1
        ToolOutput(if (end < lines.size) "$body\n(lines $from-$end of ${lines.size})" else body)
    }
}

object WriteTool : Tool {
    override val spec = toolSpec(
        "write", "Create a file or replace all of its content.",
        Param("path", "string", "File path"), Param("content", "string", "The whole content"),
    )
    override fun risk(input: JsonObject, ctx: ToolContext) = writeRisk(input.text("path"), ctx)
    override fun title(input: JsonObject) = "Write ${input.text("path")}"
    override fun subject(input: JsonObject) = input.text("path").orEmpty()
    override suspend fun preview(input: JsonObject, ctx: ToolContext) = withContext(Dispatchers.IO) {
        val f = ctx.resolve(input.need("path"))
        Preview.Diff(ctx.label(f), diffLines(if (f.exists()) readText(f, ctx.label(f)) else "", input.need("content")))
    }
    override suspend fun run(input: JsonObject, ctx: ToolContext) = withContext(Dispatchers.IO) {
        val f = ctx.resolve(input.need("path"))
        val existed = f.exists()
        if (existed) ctx.requireSeen(f)
        writeText(f, input.need("content"))
        ctx.markSeen(f)
        ToolOutput(if (existed) "Replaced ${ctx.label(f)}." else "Created ${ctx.label(f)}.")
    }
}

object EditTool : Tool {
    override val spec = toolSpec(
        "edit", "Replace exact text in a file you have read. old must occur exactly once unless all is true.",
        Param("path", "string", "File path"), Param("old", "string", "Exact text to replace"),
        Param("new", "string", "Replacement"), Param("all", "boolean", "Replace every occurrence", false),
    )
    override fun risk(input: JsonObject, ctx: ToolContext) = writeRisk(input.text("path"), ctx)
    override fun title(input: JsonObject) = "Edit ${input.text("path")}"
    override fun subject(input: JsonObject) = input.text("path").orEmpty()

    private fun edited(input: JsonObject, ctx: ToolContext): Triple<File, String, String> {
        val f = ctx.resolve(input.need("path"))
        val before = readText(f, ctx.label(f))
        ctx.requireSeen(f)
        val old = input.need("old")
        val new = input.need("new")
        if (old.isEmpty()) throw ToolException("old is empty. Use write to create a file.")
        if (old == new) throw ToolException("old and new are the same.")
        val count = before.windowed(old)
        return when {
            count == 0 -> throw ToolException("The text was not found in ${ctx.label(f)}. Copy it exactly, without line numbers.")
            count > 1 && !input.flag("all") -> throw ToolException("The text occurs $count times. Include more lines around it, or set all.")
            else -> Triple(f, before, before.replace(old, new))
        }
    }

    private fun String.windowed(part: String): Int {
        var n = 0
        var i = indexOf(part)
        while (i >= 0) { n++; i = indexOf(part, i + part.length) }
        return n
    }

    override suspend fun preview(input: JsonObject, ctx: ToolContext) = withContext(Dispatchers.IO) {
        val (f, a, b) = edited(input, ctx)
        Preview.Diff(ctx.label(f), diffLines(a, b))
    }
    override suspend fun run(input: JsonObject, ctx: ToolContext) = withContext(Dispatchers.IO) {
        val (f, _, after) = edited(input, ctx)
        writeText(f, after)
        ctx.markSeen(f)
        ToolOutput("Edited ${ctx.label(f)}.")
    }
}

private val SKIPPED_DIRS = setOf(".git", "node_modules", ".gradle", "build", "__pycache__", ".venv")

private fun files(root: File): Sequence<File> =
    if (root.isFile) sequenceOf(root)
    else root.walkTopDown().onEnter { it == root || it.name !in SKIPPED_DIRS }.filter { it.isFile }

private fun matcher(glob: String): (String) -> Boolean {
    // "*.kt" means any folder, as people expect from a search box.
    val full = if ('/' in glob) glob else "**/$glob"
    val fs = FileSystems.getDefault()
    val all = buildList {
        add(fs.getPathMatcher("glob:$full"))
        if (full.startsWith("**/")) add(fs.getPathMatcher("glob:" + full.removePrefix("**/")))
    }
    return { path -> val p = fs.getPath(path); all.any { it.matches(p) } }
}

object GlobTool : Tool {
    override val spec = toolSpec(
        "glob", "Find files by name pattern, newest first.",
        Param("pattern", "string", "For example **/*.kt"), Param("path", "string", "Folder to search", false),
    )
    override fun risk(input: JsonObject, ctx: ToolContext) = readRisk(input.text("path"), ctx)
    override fun title(input: JsonObject) = "Find ${input.text("pattern")}"
    override suspend fun run(input: JsonObject, ctx: ToolContext) = withContext(Dispatchers.IO) {
        val root = ctx.resolve(input.text("path") ?: ".")
        val match = matcher(input.need("pattern"))
        val found = files(root).onEach { ensureActive() }.filter { match(it.toRelativeString(root)) }
            .sortedByDescending { it.lastModified() }.toList()
        val shown = found.take(100).joinToString("\n") { ctx.label(it) }
        ToolOutput(if (found.isEmpty()) "No files match." else if (found.size > 100) "$shown\n(100 of ${found.size})" else shown)
    }
}

object GrepTool : Tool {
    override val spec = toolSpec(
        "grep", "Search file contents with a regular expression.",
        Param("pattern", "string", "Regular expression"), Param("path", "string", "File or folder", false),
        Param("glob", "string", "Only files matching this, e.g. *.kt", false),
        Param("ignore_case", "boolean", "Ignore case", false),
    )
    override fun risk(input: JsonObject, ctx: ToolContext) = readRisk(input.text("path"), ctx)
    override fun title(input: JsonObject) = "Search ${input.text("pattern")}"
    override suspend fun run(input: JsonObject, ctx: ToolContext) = withContext(Dispatchers.IO) {
        val root = ctx.resolve(input.text("path") ?: ".")
        if (!root.exists()) throw ToolException("${ctx.label(root)} does not exist.")
        val options = if (input.flag("ignore_case")) setOf(RegexOption.IGNORE_CASE) else emptySet()
        val regex = runCatching { Regex(input.need("pattern"), options) }
            .getOrElse { throw ToolException("Invalid pattern: ${it.message}") }
        val match = input.text("glob")?.let(::matcher)
        val hits = ArrayList<String>()
        for (f in files(root)) {
            ensureActive()
            if (hits.size >= 100) break
            if (match != null && !match(f.toRelativeString(root).ifEmpty { f.name })) continue
            val text = runCatching { readText(f, "") }.getOrNull() ?: continue
            text.lineSequence().forEachIndexed { i, l ->
                if (hits.size < 100 && regex.containsMatchIn(l)) hits += "${ctx.label(f)}:${i + 1}: ${l.trim().take(300)}"
            }
        }
        ToolOutput(when {
            hits.isEmpty() -> "No matches."
            hits.size >= 100 -> hits.joinToString("\n") + "\n(first 100 matches)"
            else -> hits.joinToString("\n")
        })
    }
}
