package pocketagent.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import pocketagent.app.data.PluginStore
import pocketagent.app.data.SessionStore
import pocketagent.app.data.SettingsStore
import pocketagent.app.engine.Engine
import pocketagent.app.engine.ModelStore

/** Long-lived parts of the app, created once. */
class Parts(app: Context) {
    val settings = SettingsStore(app)
    val sessions = SessionStore(app)
    val plugins = PluginStore(app)
    val models = ModelStore(app)
    val engine = Engine(app, models)
    val runner = AgentRunner(app, this)
}

class PocketApp : Application() {
    val parts by lazy { Parts(this) }

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannels(
            listOf(
                NotificationChannel(CHANNEL_WORK, "Running tasks", NotificationManager.IMPORTANCE_LOW),
                NotificationChannel(CHANNEL_ASK, "Questions from the agent", NotificationManager.IMPORTANCE_HIGH),
            )
        )
    }

    companion object {
        const val CHANNEL_WORK = "work"
        const val CHANNEL_ASK = "ask"
    }
}

val Context.parts get() = (applicationContext as PocketApp).parts
