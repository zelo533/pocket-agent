package pocketagent.app.device

import android.content.pm.PackageManager
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import pocketagent.tools.Shell
import pocketagent.tools.ShellResult
import pocketagent.tools.ToolException
import rikka.shizuku.Shizuku

/** Runs commands with the rights of adb, through Shizuku, which the person installs and starts. */
object AdbShell : Shell {
    val running get() = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
    val ready get() = running && runCatching { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }.getOrDefault(false)

    fun request() { if (running && !ready) Shizuku.requestPermission(1) }

    private fun start(command: String, dir: File): Process {
        // Shizuku keeps this call private since version 13, and its replacement needs a second app process.
        val m = Shizuku::class.java.getDeclaredMethod("newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java)
        m.isAccessible = true
        return m.invoke(null, arrayOf("sh", "-c", "$command\n"), null, dir.path.takeIf { it.startsWith("/storage") || it.startsWith("/sdcard") }) as Process
    }

    override suspend fun run(command: String, dir: File, timeoutMs: Long): ShellResult = withContext(Dispatchers.IO) {
        if (!ready) throw ToolException("Shizuku is not running.")
        val p = start("exec 2>&1\n$command", dir)
        try {
            coroutineScope {
                val out = async { runCatching { p.inputStream.bufferedReader().readText() }.getOrDefault("") }
                val end = System.nanoTime() + timeoutMs * 1_000_000
                while (p.isAlive && System.nanoTime() < end) delay(40)
                val timedOut = p.isAlive
                if (timedOut) p.destroy()
                val text = out.await()
                ShellResult(if (text.length > 12_000) text.take(6_000) + "\n...\n" + text.takeLast(6_000) else text, if (timedOut) -1 else p.exitValue(), timedOut)
            }
        } finally {
            if (p.isAlive) p.destroy()
        }
    }
}
