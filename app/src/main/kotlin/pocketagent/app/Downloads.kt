package pocketagent.app

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import pocketagent.app.engine.ModelState

/** Keeps the model download going while the app is closed. */
class Downloads : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(ID, note("Starting", 0), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        if (job?.isActive == true) return START_NOT_STICKY
        job = scope.launch {
            val work = launch { parts.models.download() }
            val manager = getSystemService(NotificationManager::class.java)
            while (work.isActive) {
                (parts.models.status.value as? ModelState.Downloading)?.let { manager.notify(ID, note("%.1f of %.1f GB".format(it.done / 1e9, it.total / 1e9), (it.done * 100 / it.total).toInt())) }
                delay(1500)
            }
        }.also { j -> j.invokeOnCompletion { stopSelf() } }
        return START_NOT_STICKY
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    private fun note(text: String, percent: Int) = NotificationCompat.Builder(this, PocketApp.CHANNEL_WORK).setSmallIcon(R.drawable.ic_mark)
        .setContentTitle("Downloading Qwen4").setContentText(text).setProgress(100, percent, percent == 0).setOngoing(true).setOnlyAlertOnce(true).build()

    companion object {
        private const val ID = 3
        private var job: Job? = null
        fun start(c: Context) { c.startForegroundService(Intent(c, Downloads::class.java)) }
        fun stop() { job?.cancel() }
    }
}
