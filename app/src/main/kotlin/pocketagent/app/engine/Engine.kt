package pocketagent.app.engine

import android.content.Context
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import pocketagent.app.data.ENGINE_PORT
import pocketagent.app.data.ON_DEVICE
import pocketagent.llm.ProviderException

enum class EngineState { Stopped, Starting, Running }

/** Runs the model as a separate program on this phone and talks to it over the loopback address. */
class Engine(private val context: Context, private val models: ModelStore) {
    private val lock = Mutex()
    private val state = MutableStateFlow(EngineState.Stopped)
    val status: StateFlow<EngineState> = state.asStateFlow()
    private var process: Process? = null
    private var startedUncensored = false
    private val log = ArrayDeque<String>()
    private val probe = OkHttpClient.Builder().callTimeout(2, TimeUnit.SECONDS).build()

    val logText get() = synchronized(log) { log.joinToString("\n") }

    suspend fun ensure(uncensored: Boolean) = lock.withLock {
        if (process?.isAlive == true && startedUncensored == uncensored) return@withLock
        stopNow()
        val folder = models.folder ?: throw ProviderException("The model is not on this phone yet. Download it in Settings, Models.", 404)
        state.value = EngineState.Starting
        try {
            withContext(Dispatchers.IO) { launch(folder, uncensored) }
            startedUncensored = uncensored
            state.value = EngineState.Running
        } catch (e: Throwable) {
            stopNow()
            throw e
        }
    }

    private suspend fun launch(folder: File, uncensored: Boolean) {
        val features = runCatching { File("/proc/cpuinfo").readText() }.getOrDefault("")
        val name = if (Regex("\\bi8mm\\b").containsMatchIn(features)) "libpocketengine_i8mm.so" else "libpocketengine.so"
        val binary = File(context.applicationInfo.nativeLibraryDir, name)
        if (!binary.exists()) throw ProviderException("This build has no on-device engine.", 404)
        val cache = File(context.cacheDir, "kv").apply { mkdirs() }
        val command = buildList {
            add(binary.path)
            addAll(listOf("--server", "--host", "127.0.0.1", "--port", "$ENGINE_PORT", "--alias", "local"))
            addAll(listOf("--model", File(folder, Qwen4.model.name).path, "--ple-file", File(folder, Qwen4.ngrams.name).path))
            addAll(listOf("--ctx-size", "${ON_DEVICE.contextTokens}", "--kv-cache-dir", cache.path))
            addAll(EngineFlags.forDrafter(File(folder, Qwen4.drafter.name).path))
            if (uncensored) addAll(listOf("--output-direction", direction().path))
        }
        synchronized(log) { log.clear() }
        val p = ProcessBuilder(command).directory(context.filesDir).redirectErrorStream(true)
            .apply { environment()["TMPDIR"] = context.cacheDir.path }.start()
        process = p
        thread(name = "engine-log", isDaemon = true) {
            runCatching {
                p.inputStream.bufferedReader().forEachLine { line ->
                    synchronized(log) { log.addLast(line.take(400)); while (log.size > 300) log.removeFirst() }
                }
            }
            if (process === p) state.value = EngineState.Stopped
        }
        val end = System.nanoTime() + TimeUnit.MINUTES.toNanos(3)
        while (System.nanoTime() < end) {
            if (!p.isAlive) throw ProviderException("The engine stopped while loading (exit ${p.exitValue()}). ${lastError()}", 500)
            if (healthy()) return
            delay(300)
        }
        throw ProviderException("The engine took too long to load.", 500)
    }

    private fun healthy() = try {
        probe.newCall(Request.Builder().url("http://127.0.0.1:$ENGINE_PORT/health").build()).execute().use { it.isSuccessful }
    } catch (_: IOException) { false }

    private fun lastError() = synchronized(log) { log.lastOrNull { it.contains("error", true) }.orEmpty() }

    private fun direction(): File {
        val out = File(context.filesDir, "uncensor-qwen4-35b.dir")
        context.assets.open(out.name).use { i -> out.outputStream().use { i.copyTo(it) } }
        return out
    }

    suspend fun stop() = lock.withLock { stopNow() }

    private fun stopNow() {
        process?.let { p ->
            p.destroy()
            if (!p.waitFor(2, TimeUnit.SECONDS)) p.destroyForcibly()
        }
        process = null
        state.value = EngineState.Stopped
    }
}
