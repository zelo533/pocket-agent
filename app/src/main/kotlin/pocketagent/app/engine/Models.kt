package pocketagent.app.engine

import android.content.Context
import android.os.StatFs
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.Request
import pocketagent.llm.defaultHttp

data class ModelFile(val name: String, val url: String, val size: Long, val sha256: String)

private const val REPO = "https://huggingface.co/RTorney/Qwen4-35B-A3B-Tarkh-v2/resolve/main"

/** Sizes and checksums as published; a file that differs is never loaded. */
object Qwen4 {
    val model = ModelFile("M.tarkh", "$REPO/Qwen4-35B-A3B-Tarkh-v2-M.tarkh", 8_544_550_912, "40df844620a50790f3983e105ff438803292861cb5e63d3a58d6c293631d3993")
    val ngrams = ModelFile("ple.tarkh", "$REPO/qwen4_ple.tarkh", 5_440_180_992, "5dccc2778d45451fe3a7ec5ee056842afcf6d999b380b71a5b4f96f6f7234b23")
    val drafter = ModelFile("dflash2.pack", "$REPO/qwen4-35b-dflash2-tarkh-v2.1.pack", 150_940_000, "dc5943c1b203d2dc0ef1a9bc322b0f98013d821e4748c36302b7426ad4dc1c28")
    val files = listOf(drafter, ngrams, model)
    val totalBytes = files.sumOf { it.size }
}

sealed interface ModelState {
    data object Missing : ModelState
    data class Downloading(val done: Long, val total: Long, val bytesPerSecond: Long) : ModelState
    data class Checking(val file: String, val fraction: Float) : ModelState
    data class Failed(val reason: String) : ModelState
    data object Ready : ModelState
}

class ModelStore(context: Context) {
    private val own = File(context.noBackupFilesDir, "models").apply { mkdirs() }
    /** Files pushed with adb are used in place, so developers do not download them twice. */
    private val sideloaded = File("/data/local/tmp/pocket-agent")
    private val state = MutableStateFlow(if (complete(own) || complete(sideloaded)) ModelState.Ready else ModelState.Missing)
    val status: StateFlow<ModelState> = state.asStateFlow()

    val folder: File? get() = listOf(own, sideloaded).firstOrNull(::complete)
    val downloaded get() = complete(own)
    val partialBytes get() = Qwen4.files.sumOf { maxOf(File(own, it.name).length(), File(own, it.name + PART).length()) }

    private fun complete(dir: File) = Qwen4.files.all { File(dir, it.name).length() == it.size }

    suspend fun download() = withContext(Dispatchers.IO) {
        try {
            val need = Qwen4.totalBytes - partialBytes
            val free = StatFs(own.path).availableBytes
            if (free < need + 1_000_000_000) throw IOException("Not enough storage: ${(need + 1_000_000_000) / 1_000_000_000} GB needed, ${free / 1_000_000_000} GB free.")
            Qwen4.files.forEach { fetch(it) }
            state.value = ModelState.Ready
        } catch (e: CancellationException) {
            state.value = ModelState.Missing
            throw e
        } catch (e: IOException) {
            state.value = ModelState.Failed(e.message ?: "Download failed.")
        }
    }

    private suspend fun fetch(f: ModelFile) {
        val target = File(own, f.name)
        if (target.length() == f.size) return
        val part = File(own, f.name + PART)
        var failures = 0
        while (part.length() < f.size) {
            val before = part.length()
            try {
                readInto(f, part)
            } catch (e: IOException) {
                // Progress resets the count: a long download over mobile data drops more than once.
                failures = if (part.length() > before) 1 else failures + 1
                if (failures > 5) throw IOException("The download stopped: ${e.message}", e)
                delay(2_000L * failures)
            }
        }
        verify(f, part)
        if (!part.renameTo(target)) throw IOException("Could not store ${f.name}.")
    }

    private suspend fun readInto(f: ModelFile, part: File) {
        val from = part.length()
        val call = defaultHttp.newCall(Request.Builder().url(f.url).header("Range", "bytes=$from-").build())
        call.execute().use { r ->
            if (r.code != 206 && !(r.code == 200 && from == 0L)) throw IOException("The server answered with error ${r.code}.")
            FileOutputStream(part, true).use { out ->
                val input = r.body.byteStream()
                val buf = ByteArray(1 shl 18)
                var mark = System.nanoTime()
                var since = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    since += n
                    val now = System.nanoTime()
                    if (now - mark > 500_000_000) {
                        state.value = ModelState.Downloading(partialBytes, Qwen4.totalBytes, since * 1_000_000_000 / (now - mark))
                        mark = now; since = 0
                    }
                }
            }
        }
    }

    private suspend fun verify(f: ModelFile, part: File) {
        val md = MessageDigest.getInstance("SHA-256")
        part.inputStream().use { s ->
            val buf = ByteArray(1 shl 20)
            var done = 0L
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = s.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
                done += n
                if (done % (64L shl 20) == 0L) state.value = ModelState.Checking(f.name, done.toFloat() / f.size)
            }
        }
        if (md.digest().joinToString("") { "%02x".format(it) } != f.sha256) {
            part.delete()
            throw IOException("${f.name} arrived damaged and was removed. Start the download again.")
        }
    }

    fun delete() {
        own.listFiles()?.forEach { it.delete() }
        state.value = if (folder != null) ModelState.Ready else ModelState.Missing
    }

    private companion object { const val PART = ".part" }
}
