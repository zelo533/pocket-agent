package pocketagent.app

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import pocketagent.agent.Answer
import pocketagent.agent.Approval

/** Keeps a task alive in the background and unloads the model when it has been idle. */
class AgentService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var wake: PowerManager.WakeLock

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "pocketagent:task")
        startForeground(WORK_ID, notification("Working"), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        scope.launch {
            parts.runner.run.map { it?.status }.distinctUntilChanged().collectLatest { status ->
                val manager = getSystemService(NotificationManager::class.java)
                if (status != null) {
                    if (!wake.isHeld) wake.acquire(60 * 60 * 1000L)
                    manager.notify(WORK_ID, notification(status))
                } else {
                    if (wake.isHeld) wake.release()
                    // Loading takes seconds, so keep the model for a follow-up question.
                    manager.notify(WORK_ID, notification("Model ready"))
                    delay(IDLE_MS)
                    parts.engine.stop()
                    stopSelf()
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) parts.runner.stop()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        if (wake.isHeld) wake.release()
        super.onDestroy()
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, AgentService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, PocketApp.CHANNEL_WORK).setSmallIcon(R.drawable.ic_mark)
            .setContentTitle("Pocket Agent").setContentText(text).setContentIntent(open).setOngoing(true)
            .apply { if (parts.runner.run.value != null) addAction(0, "Stop", stop) }.build()
    }

    companion object {
        private const val WORK_ID = 1
        private const val ASK_ID = 2
        private const val STOP = "stop"
        private const val IDLE_MS = 5 * 60 * 1000L

        fun start(c: Context) { c.startForegroundService(Intent(c, AgentService::class.java)) }

        fun question(c: Context, a: Approval) {
            fun reply(code: Int, yes: Boolean) = PendingIntent.getBroadcast(
                c, code, Intent(c, ApprovalReceiver::class.java).putExtra("yes", yes).putExtra("call", a.callId),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val open = PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            c.getSystemService(NotificationManager::class.java).notify(
                ASK_ID,
                NotificationCompat.Builder(c, PocketApp.CHANNEL_ASK).setSmallIcon(R.drawable.ic_mark)
                    .setContentTitle("Allow this?").setContentText(a.title).setStyle(NotificationCompat.BigTextStyle().bigText(a.title))
                    .setContentIntent(open).setAutoCancel(true)
                    // Content may be private, and an answer from a locked screen could come from anyone.
                    .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                    .addAction(NotificationCompat.Action.Builder(0, "Allow", reply(10, true)).setAuthenticationRequired(true).build())
                    .addAction(0, "Deny", reply(11, false)).build(),
            )
        }

        fun questionAnswered(c: Context) = c.getSystemService(NotificationManager::class.java).cancel(ASK_ID)
    }
}

class ApprovalReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val runner = context.parts.runner
        // An old notification must not answer a newer question.
        if (runner.run.value?.approval?.callId != intent.getStringExtra("call")) return
        runner.answer(if (intent.getBooleanExtra("yes", false)) Answer.Once else Answer.No())
    }
}
