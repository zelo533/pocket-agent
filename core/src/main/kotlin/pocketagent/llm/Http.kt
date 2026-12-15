package pocketagent.llm

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request as HttpRequest
import okhttp3.RequestBody.Companion.toRequestBody

/** A phone can need minutes to read a long prompt, so only connecting has a short limit. */
val defaultHttp: OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(15, TimeUnit.SECONDS)
    .readTimeout(15, TimeUnit.MINUTES)
    .build()

private val jsonType = "application/json".toMediaType()

internal fun HttpRequest.Builder.json(body: JsonObject) = post(body.toString().toRequestBody(jsonType))

/** Runs a server-sent-events request; [onData] gets each `data:` payload. Cancelling the flow closes the socket. */
internal fun sseFlow(
    http: OkHttpClient,
    request: HttpRequest,
    onData: suspend ProducerScope<StreamEvent>.(String) -> Unit,
    onEnd: suspend ProducerScope<StreamEvent>.() -> Unit,
): Flow<StreamEvent> = callbackFlow {
    val call = http.newCall(request)
    launch(Dispatchers.IO) {
        try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) throw ProviderException(errorText(resp.body?.string(), resp.code), resp.code)
                val source = resp.body!!.source()
                while (true) {
                    val line = source.readUtf8Line() ?: break
                    if (line.startsWith("data:")) onData(line.substring(5).trim())
                }
            }
            onEnd()
            close()
        } catch (e: IOException) {
            close(if (call.isCanceled()) null else ProviderException("Connection lost: ${e.message}", cause = e))
        } catch (e: ProviderException) {
            close(e)
        }
    }
    awaitClose { call.cancel() }
}

internal suspend fun getJson(http: OkHttpClient, request: HttpRequest): JsonObject = runInterruptible(Dispatchers.IO) {
    try {
        http.newCall(request).execute().use { r ->
            val body = r.body?.string()
            if (!r.isSuccessful) throw ProviderException(errorText(body, r.code), r.code)
            AppJson.parseToJsonElement(body.orEmpty()).jsonObject
        }
    } catch (e: IOException) {
        throw ProviderException("Cannot reach the server: ${e.message}", cause = e)
    }
}

internal fun errorText(body: String?, code: Int): String {
    val detail = runCatching {
        val e = AppJson.parseToJsonElement(body.orEmpty()).jsonObject["error"]
        (e as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull ?: e?.jsonPrimitive?.contentOrNull
    }.getOrNull()
    return when (code) {
        401, 403 -> "The server rejected the API key" + (detail?.let { ": $it" } ?: ".")
        404 -> "Not found. Check the address and the model name" + (detail?.let { ": $it" } ?: ".")
        429 -> "Rate limit reached" + (detail?.let { ": $it" } ?: ".")
        else -> detail ?: "The server answered with error $code."
    }
}
