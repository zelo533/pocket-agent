package pocketagent.app.device

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.location.LocationManager
import android.net.Uri
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.Telephony
import android.telephony.SmsManager
import java.net.InetAddress
import java.text.DateFormat
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Date
import java.util.TimeZone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import okhttp3.Dns
import okhttp3.Request
import pocketagent.app.data.Ability
import pocketagent.llm.ToolSpec
import pocketagent.llm.defaultHttp
import pocketagent.tools.*

private fun JsonObject.s(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull ?: throw ToolException("Missing parameter: $k")
private fun JsonObject.opt(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull
private fun JsonObject.i(k: String) = (this[k] as? JsonPrimitive)?.intOrNull

private class DeviceTool(
    override val spec: ToolSpec,
    private val level: Risk,
    private val label: (JsonObject) -> String,
    private val show: ((JsonObject) -> String)? = null,
    private val act: suspend (JsonObject) -> String,
) : Tool {
    override fun risk(input: JsonObject, ctx: ToolContext) = level
    override fun title(input: JsonObject) = label(input)
    override suspend fun preview(input: JsonObject, ctx: ToolContext) = show?.let { Preview.Plain(it(input)) }
    override suspend fun run(input: JsonObject, ctx: ToolContext) = ToolOutput(act(input))
}

/** Permissions an ability needs before its tools are offered. */
val Ability.permissions: List<String>
    get() = when (this) {
        Ability.Messages -> listOf(Manifest.permission.READ_SMS, Manifest.permission.SEND_SMS)
        Ability.Contacts -> listOf(Manifest.permission.READ_CONTACTS)
        Ability.Calendar -> listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
        Ability.Location -> listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        else -> emptyList()
    }

fun Ability.granted(c: Context): Boolean = when (this) {
    Ability.Screen -> ScreenService.current != null
    Ability.Notifications -> NotificationService.current != null
    Ability.Adb -> AdbShell.ready
    Ability.Location -> permissions.any { c.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    else -> permissions.all { c.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
}

/** Only abilities that are on and granted cost prompt space. Reading private data asks too. */
fun deviceTools(c: Context, abilities: Set<Ability>): List<Tool> = abilities.filter { it.granted(c) }.sortedBy { it.ordinal }.flatMap { a ->
    when (a) {
        Ability.Web -> listOf(webTool())
        Ability.Screen -> screenTools(c)
        Ability.Notifications -> listOf(DeviceTool(toolSpec("notifications", "Read the current notifications."), Risk.Act, { "Read notifications" }) {
            NotificationService.current?.describe() ?: throw ToolException("Notification access is off.")
        })
        Ability.Messages -> messageTools(c)
        Ability.Contacts -> listOf(DeviceTool(toolSpec("contacts", "Find contacts by name.", Param("name", "string", "Part of the name")), Risk.Act, { "Look up ${it.opt("name")} in contacts" }) { i ->
            query(c, ContactsContract.CommonDataKinds.Phone.CONTENT_URI, arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?", arrayOf("%${i.s("name")}%"), null, 20) { "${it.getString(0)}: ${it.getString(1)}" }
        })
        Ability.Calendar -> calendarTools(c)
        Ability.Location -> listOf(DeviceTool(toolSpec("location", "Get the last known position."), Risk.Act, { "Get location" }) { location(c) })
        Ability.Clipboard -> listOf(DeviceTool(toolSpec("copy", "Put text on the clipboard.", Param("text", "string", "Text")), Risk.Act, { "Copy to clipboard" }, { it.opt("text").orEmpty() }) { i ->
            withContext(Dispatchers.Main) { c.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Pocket Agent", i.s("text"))) }
            "Copied."
        })
        Ability.Adb -> emptyList() // changes what bash may do
    }
}

private suspend fun query(c: Context, uri: Uri, columns: Array<String>, where: String?, args: Array<String>?, order: String?, limit: Int, row: (Cursor) -> String) =
    withContext(Dispatchers.IO) {
        c.contentResolver.query(uri, columns, where, args, order)?.use { q ->
            buildList { while (q.moveToNext() && size < limit) add(row(q)) }.joinToString("\n")
        }.orEmpty().ifEmpty { "Nothing found." }
    }

private fun screenTools(c: Context): List<Tool> {
    fun screen() = ScreenService.current ?: throw ToolException("Screen control is off.")
    suspend fun after(): String { delay(900); return withContext(Dispatchers.Main) { screen().describe() } }
    return listOf(
        DeviceTool(toolSpec("screen", "Read the visible screen as a numbered list of elements."), Risk.Act, { "Read the screen" }) { withContext(Dispatchers.Main) { screen().describe() } },
        DeviceTool(toolSpec("tap", "Tap an element by its number; returns the new screen.", Param("element", "integer", "Number from screen"), Param("label", "string", "What it says")), Risk.Act, { "Tap \"${it.opt("label")}\"" }) { i ->
            withContext(Dispatchers.Main) { screen().tap(i.i("element") ?: throw ToolException("Missing parameter: element")) }; after()
        },
        DeviceTool(toolSpec("type", "Fill a text field.", Param("element", "integer", "Number from screen"), Param("text", "string", "Text")), Risk.Act, { "Type text" }, { it.opt("text").orEmpty() }) { i ->
            withContext(Dispatchers.Main) { screen().type(i.i("element") ?: throw ToolException("Missing parameter: element"), i.s("text")) }; after()
        },
        DeviceTool(toolSpec("scroll", "Scroll the screen.", Param("direction", "string", "up or down")), Risk.Act, { "Scroll ${it.opt("direction")}" }) { i ->
            withContext(Dispatchers.Main) { screen().scroll(i.s("direction") != "up") }; after()
        },
        DeviceTool(toolSpec("press", "Press back, home or recents.", Param("key", "string", "back, home or recents")), Risk.Act, { "Press ${it.opt("key")}" }) { i ->
            val key = when (i.s("key")) {
                "back" -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK
                "home" -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME
                "recents" -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_RECENTS
                else -> throw ToolException("key must be back, home or recents.")
            }
            withContext(Dispatchers.Main) { screen().performGlobalAction(key) }; after()
        },
        DeviceTool(toolSpec("open_app", "Open an app by name.", Param("name", "string", "App name")), Risk.Act, { "Open ${it.opt("name")}" }) { i ->
            val pm = c.packageManager
            val apps = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            val hit = apps.firstOrNull { it.loadLabel(pm).toString().equals(i.s("name"), true) }
                ?: apps.firstOrNull { it.loadLabel(pm).toString().contains(i.s("name"), true) } ?: throw ToolException("No app named ${i.s("name")}.")
            c.startActivity(pm.getLaunchIntentForPackage(hit.activityInfo.packageName)!!.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            after()
        },
    )
}

private fun messageTools(c: Context) = listOf<Tool>(
    DeviceTool(toolSpec("sms_read", "Read recent text messages.", Param("number", "string", "Only this number", false)), Risk.Act, { "Read text messages" }) { i ->
        val n = i.opt("number")
        query(c, Telephony.Sms.CONTENT_URI, arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.DATE, Telephony.Sms.TYPE, Telephony.Sms.BODY),
            n?.let { "${Telephony.Sms.ADDRESS} LIKE ?" }, n?.let { arrayOf("%${it.takeLast(10)}") }, "${Telephony.Sms.DATE} DESC", 25) {
            "${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(it.getLong(1)))} ${if (it.getInt(2) == Telephony.Sms.MESSAGE_TYPE_SENT) "to" else "from"} ${it.getString(0)}: ${it.getString(3)}"
        }
    },
    DeviceTool(toolSpec("sms_send", "Send a text message.", Param("number", "string", "Phone number"), Param("text", "string", "Message")), Risk.Act,
        { "Text ${it.opt("number")}" }, { "To ${it.opt("number")}\n\n${it.opt("text")}" }) { i ->
        val sms = c.getSystemService(SmsManager::class.java)
        val parts = sms.divideMessage(i.s("text"))
        sms.sendMultipartTextMessage(i.s("number"), null, parts, null, null)
        "Handed to the phone for sending."
    },
)

private fun calendarTools(c: Context) = listOf<Tool>(
    DeviceTool(toolSpec("calendar", "List events in the coming days.", Param("days", "integer", "How many days, default 7", false)), Risk.Act, { "Read the calendar" }) { i ->
        val now = System.currentTimeMillis()
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().let {
            android.content.ContentUris.appendId(it, now)
            android.content.ContentUris.appendId(it, now + (i.i("days") ?: 7).coerceIn(1, 90) * 86_400_000L); it.build()
        }
        query(c, uri, arrayOf(CalendarContract.Instances.BEGIN, CalendarContract.Instances.TITLE, CalendarContract.Instances.EVENT_LOCATION), null, null, "${CalendarContract.Instances.BEGIN} ASC", 50) {
            "${DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(it.getLong(0)))}: ${it.getString(1)} ${it.getString(2).orEmpty()}".trim()
        }
    },
    DeviceTool(toolSpec("calendar_add", "Add an event.", Param("title", "string", "Title"), Param("start", "string", "Local time, 2026-01-31T14:00"), Param("minutes", "integer", "Length, default 60", false)), Risk.Act,
        { "Add \"${it.opt("title")}\" to the calendar" }, { "${it.opt("title")}\n${it.opt("start")}, ${it.i("minutes") ?: 60} minutes" }) { i ->
        val start = runCatching { LocalDateTime.parse(i.s("start")).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() }.getOrElse { throw ToolException("start must look like 2026-01-31T14:00.") }
        withContext(Dispatchers.IO) {
            val id = c.contentResolver.query(CalendarContract.Calendars.CONTENT_URI, arrayOf(CalendarContract.Calendars._ID),
                "${CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL} >= ${CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR}", null, "${CalendarContract.Calendars.IS_PRIMARY} DESC")
                ?.use { if (it.moveToFirst()) it.getLong(0) else null } ?: throw ToolException("No calendar can be written to.")
            c.contentResolver.insert(CalendarContract.Events.CONTENT_URI, ContentValues().apply {
                put(CalendarContract.Events.CALENDAR_ID, id); put(CalendarContract.Events.TITLE, i.s("title"))
                put(CalendarContract.Events.DTSTART, start); put(CalendarContract.Events.DTEND, start + (i.i("minutes") ?: 60) * 60_000L)
                put(CalendarContract.Events.EVENT_TIMEZONE, TimeZone.getDefault().id)
            }) ?: throw ToolException("The event was not saved.")
        }
        "Added."
    },
)

@SuppressLint("MissingPermission") // granted() was checked before the tool was offered
private fun location(c: Context): String {
    val lm = c.getSystemService(LocationManager::class.java)
    val l = lm.getProviders(true).mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }.maxByOrNull { it.time } ?: throw ToolException("No position is known yet.")
    return "${l.latitude}, ${l.longitude}, accurate to ${l.accuracy.toInt()} m, ${(System.currentTimeMillis() - l.time) / 60_000} min old"
}

/** Names that lead into the home network are refused, so a web page cannot steer the agent to a router. */
private val publicOnly = Dns { host ->
    Dns.SYSTEM.lookup(host).also { all ->
        if (all.any { it.isLoopbackAddress || it.isSiteLocalAddress || it.isLinkLocalAddress || it.isAnyLocalAddress || it.isUniqueLocal() }) throw java.net.UnknownHostException("$host is a local address")
    }
}
private fun InetAddress.isUniqueLocal() = address.size == 16 && (address[0].toInt() and 0xfe) == 0xfc
private val web by lazy { defaultHttp.newBuilder().dns(publicOnly).callTimeout(30, java.util.concurrent.TimeUnit.SECONDS).build() }

/** It asks, because an address can carry private text out of the phone. */
private fun webTool() = DeviceTool(toolSpec("web", "Read a web page as text.", Param("url", "string", "https address")), Risk.Act, { "Open ${it.opt("url")}" }) { i ->
    val url = i.s("url")
    if (!url.startsWith("https://")) throw ToolException("Only https addresses are allowed.")
    runInterruptible(Dispatchers.IO) {
        web.newCall(Request.Builder().url(url).header("User-Agent", "Mozilla/5.0 (Android) PocketAgent").build()).execute().use { r ->
            if (!r.isSuccessful) throw ToolException("The page answered with error ${r.code}.")
            val body = r.peekBody(2_000_000).string()
            val text = if (body.contains("<html", true)) android.text.Html.fromHtml(
                body.replace(Regex("(?is)<(script|style|nav|footer|svg)\\b.*?</\\1>"), ""), android.text.Html.FROM_HTML_MODE_COMPACT).toString() else body
            text.replace(Regex("\\n\\s*\\n+"), "\n\n").trim().take(12_000)
        }
    }
}
