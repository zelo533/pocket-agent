package pocketagent.app.data

import android.content.Context
import java.io.File
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import okhttp3.Request
import pocketagent.agent.Session
import pocketagent.llm.AppJson
import pocketagent.llm.defaultHttp
import pocketagent.plugins.Plugin
import pocketagent.plugins.PluginException
import pocketagent.plugins.loadPlugin

/** One file per conversation, so a damaged one never takes the others with it. */
class SessionStore(context: Context) {
    private val dir = File(context.filesDir, "sessions").apply { mkdirs() }
    private val state = MutableStateFlow(
        dir.listFiles { f -> f.extension == "json" }.orEmpty()
            .mapNotNull { runCatching { AppJson.decodeFromString<Session>(it.readText()) }.getOrNull() }
            .sortedByDescending { it.updatedAt }
    )
    val sessions: StateFlow<List<Session>> = state.asStateFlow()

    fun get(id: String) = state.value.firstOrNull { it.id == id }

    @Synchronized
    fun save(session: Session) {
        val s = session.copy(updatedAt = System.currentTimeMillis())
        writeAtomically(File(dir, "${s.id}.json"), AppJson.encodeToString(s))
        state.update { list -> listOf(s) + list.filterNot { it.id == s.id } }
    }

    @Synchronized
    fun delete(id: String) {
        File(dir, "$id.json").delete()
        state.update { list -> list.filterNot { it.id == id } }
    }
}

class PluginStore(context: Context) {
    private val dir = File(context.filesDir, "plugins").apply { mkdirs() }
    private val state = MutableStateFlow(load())
    val plugins: StateFlow<List<Plugin>> = state.asStateFlow()

    private fun load() = dir.listFiles { f -> f.isDirectory && !f.name.startsWith(".") }.orEmpty().sortedBy { it.name }
        .mapNotNull { runCatching { loadPlugin(it) }.getOrNull() }

    fun remove(name: String) { File(dir, name).deleteRecursively(); state.value = load() }

    /**
     * Downloads a plugin without enabling it: the caller shows what it contains and calls [accept].
     * Takes a .zip address or a GitHub repository address.
     */
    suspend fun fetch(address: String): Plugin = withContext(Dispatchers.IO) {
        val url = archiveUrl(address)
        val staging = File(dir, ".staging").apply { deleteRecursively(); mkdirs() }
        runInterruptible {
            defaultHttp.newCall(Request.Builder().url(url).build()).execute().use { r ->
                if (!r.isSuccessful) throw PluginException("Download failed with error ${r.code}.")
                unzip(ZipInputStream(r.body.byteStream()), staging)
            }
        }
        val root = staging.walkTopDown().maxDepth(2).firstOrNull { File(it, "plugin.json").isFile }
            ?: throw PluginException("This archive has no plugin.json.")
        loadPlugin(root)
    }

    fun accept(plugin: Plugin) {
        val target = File(dir, plugin.manifest.name)
        target.deleteRecursively()
        if (!plugin.dir.renameTo(target)) throw PluginException("Could not install ${plugin.manifest.name}.")
        File(dir, ".staging").deleteRecursively()
        state.value = load()
    }

    private fun unzip(zip: ZipInputStream, target: File) {
        val root = target.canonicalPath + "/"
        var total = 0L
        var files = 0
        zip.use {
            while (true) {
                val e = it.nextEntry ?: break
                val f = File(target, e.name)
                // An entry such as "../../settings.json" must not leave the folder.
                if (!f.canonicalPath.startsWith(root)) throw PluginException("The archive contains an unsafe path.")
                if (e.isDirectory) { f.mkdirs(); continue }
                if (++files > 2_000) throw PluginException("The archive has too many files.")
                f.parentFile?.mkdirs()
                f.outputStream().use { out ->
                    val buf = ByteArray(16_384)
                    while (true) {
                        val n = it.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > 50_000_000) throw PluginException("The plugin is larger than 50 MB.")
                        out.write(buf, 0, n)
                    }
                }
            }
        }
    }

    companion object {
        internal fun archiveUrl(address: String): String {
            val a = address.trim().removeSuffix("/").removeSuffix(".git")
            val repo = Regex("https://github\\.com/([\\w.-]+)/([\\w.-]+)").matchEntire(a)
            return when {
                repo != null -> "https://github.com/${repo.groupValues[1]}/${repo.groupValues[2]}/archive/HEAD.zip"
                a.startsWith("https://") && a.endsWith(".zip") -> a
                else -> throw PluginException("Use a GitHub repository address or an https address that ends in .zip.")
            }
        }
    }
}
