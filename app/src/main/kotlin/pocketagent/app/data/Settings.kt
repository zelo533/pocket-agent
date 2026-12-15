package pocketagent.app.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.serialization.Serializable
import pocketagent.agent.Mode
import pocketagent.agent.Rule
import pocketagent.llm.AppJson
import pocketagent.llm.ProviderConfig
import pocketagent.llm.ProviderKind

@Serializable
enum class Ability { Web, Screen, Notifications, Messages, Contacts, Calendar, Location, Clipboard, Adb }

@Serializable
enum class ThemeChoice { System, Light, Dark }

@Serializable
data class Settings(
    val providers: List<ProviderConfig> = listOf(ON_DEVICE),
    val providerId: String = ON_DEVICE.id,
    val mode: Mode = Mode.Ask,
    val thinking: Boolean = false,
    val uncensored: Boolean = false,
    val rules: List<Rule> = emptyList(),
    val abilities: Set<Ability> = setOf(Ability.Web),
    val disabledPlugins: Set<String> = emptySet(),
    val theme: ThemeChoice = ThemeChoice.System,
    val onboarded: Boolean = false,
) {
    val provider get() = providers.firstOrNull { it.id == providerId } ?: providers.first()
}

const val ENGINE_PORT = 18765

/** 16,000 and not more: from 16,384 the engine switches to approximate attention on its own. */
val ON_DEVICE = ProviderConfig(
    "phone", "Qwen4 35B", ProviderKind.OnDevice, "http://127.0.0.1:$ENGINE_PORT/v1", "local",
    contextTokens = 16_000, maxOutputTokens = 2_048,
)

class SettingsStore(context: Context) {
    private val file = File(context.filesDir, "settings.json")
    private val secrets = Secrets(File(context.filesDir, "keys.json"))
    private val state = MutableStateFlow(
        runCatching { AppJson.decodeFromString<Settings>(file.readText()) }.getOrDefault(Settings())
    )
    val settings: StateFlow<Settings> = state.asStateFlow()
    val value get() = state.value

    fun update(change: (Settings) -> Settings) = synchronized(file) {
        writeAtomically(file, AppJson.encodeToString(Settings.serializer(), state.updateAndGet(change)))
    }

    fun key(providerId: String): String? = secrets.get(providerId)
    fun setKey(providerId: String, key: String?) = secrets.set(providerId, key)
}

internal fun writeAtomically(file: File, text: String) {
    val tmp = File(file.path + ".tmp")
    tmp.writeText(text)
    check(tmp.renameTo(file)) { "Could not save ${file.name}" }
}

/** API keys, encrypted with a key that never leaves the phone's secure hardware. */
private class Secrets(private val file: File) {
    private val alias = "pocket-agent-keys"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build()
            )
            generateKey()
        }
    }

    private fun all(): Map<String, String> = runCatching { AppJson.decodeFromString<Map<String, String>>(file.readText()) }.getOrDefault(emptyMap())

    fun get(id: String): String? = all()[id]?.let { v ->
        runCatching {
            val raw = Base64.decode(v, Base64.NO_WRAP)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw, 0, 12))
            c.doFinal(raw, 12, raw.size - 12).decodeToString()
        }.getOrNull()
    }

    @Synchronized
    fun set(id: String, value: String?) {
        val next = all().toMutableMap()
        if (value.isNullOrBlank()) next.remove(id) else {
            val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
            next[id] = Base64.encodeToString(c.iv + c.doFinal(value.trim().encodeToByteArray()), Base64.NO_WRAP)
        }
        writeAtomically(file, AppJson.encodeToString(next as Map<String, String>))
    }
}
