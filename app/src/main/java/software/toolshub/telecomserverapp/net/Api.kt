package software.toolshub.telecomserverapp.net

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import software.toolshub.telecomserverapp.BuildConfig
import software.toolshub.telecomserverapp.data.DeviceInfo
import software.toolshub.telecomserverapp.data.Store
import software.toolshub.telecomserverapp.sim.SimSlot
import software.toolshub.telecomserverapp.util.parseObject
import software.toolshub.telecomserverapp.util.str
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** What a call returned: 2xx (Ok, with its HTTP status), or the server's error code + message. */
sealed interface ApiResult {
    data class Ok(val status: Int, val body: JsonObject) : ApiResult
    data class Fail(val status: Int, val code: String?, val message: String) : ApiResult {
        /** Token gone / device revoked / account disabled: sign in again. */
        val signedOut: Boolean
            get() = status == 401 || code in setOf("device_revoked", "account_disabled", "token_invalid", "device_unknown")
    }
}

/**
 * The server API ({server}/api), see the server's docs/android-phone-api.md.
 * Every call runs on the IO dispatcher and never throws.
 */
class Api(private val store: Store) {

    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .pingInterval(25, TimeUnit.SECONDS)   // WebSocket keep-alive frames
        .build()

    private val jsonType = "application/json; charset=utf-8".toMediaType()

    // ── Sign in ───────────────────────────────────────────────────────

    suspend fun login(server: String, email: String, password: String): ApiResult =
        call("POST", "/app/login", buildJsonObject {
            put("email", email)
            put("password", password)
            put("device", DeviceInfo.json(store))
        }, server = server, auth = false)

    /** QR pairing: 202 pair_pending until the admin approves, then 200 with the token. */
    suspend fun pair(server: String, code: String): ApiResult =
        call("POST", "/app/pair", buildJsonObject {
            put("code", code)
            put("device", DeviceInfo.json(store))
        }, server = server, auth = false)

    suspend fun logout(): ApiResult = call("POST", "/app/logout")

    // ── Phone ─────────────────────────────────────────────────────────

    suspend fun status(): ApiResult = call("GET", "/phone/status")

    suspend fun register(nickname: String, sims: List<SimSlot>, numbers: Map<Int, String>): ApiResult =
        call("POST", "/phone/register", buildJsonObject {
            put("nickname", nickname)
            put("app_version", BuildConfig.VERSION_NAME)
            putJsonArray("sims") {
                sims.forEach { sim ->
                    addJsonObject {
                        put("slot", sim.slot)
                        (numbers[sim.slot] ?: sim.number)?.trim()?.takeIf { it.isNotEmpty() }?.let { put("number", it) }
                        sim.carrier?.let { put("carrier", it.take(60)) }
                        put("subscription_id", sim.subscriptionId.toString())
                    }
                }
            }
        })

    suspend fun heartbeat(battery: Int?, charging: Boolean?, network: String?): ApiResult =
        call("POST", "/phone/heartbeat", buildJsonObject {
            battery?.let { put("battery", it) }
            charging?.let { put("charging", it) }
            network?.let { put("network", it) }
            put("app_version", BuildConfig.VERSION_NAME)
        })

    suspend fun pause(paused: Boolean): ApiResult =
        call("POST", "/phone/pause", buildJsonObject { put("paused", paused) })

    /** "app-received" over HTTP, when the socket can't send it. */
    suspend fun received(msgId: String): ApiResult =
        call("POST", "/phone/received", buildJsonObject { put("msg_id", msgId) })

    /** Received SMS, up to 100: {"messages": [ … ]}. */
    suspend fun sms(messages: List<JsonObject>): ApiResult =
        call("POST", "/phone/sms", buildJsonObject { put("messages", JsonArray(messages)) })

    /** "app-job-result" over HTTP. */
    suspend fun jobResult(result: JsonObject): ApiResult = call("POST", "/phone/job-result", result)

    /** "app-job-status" over HTTP. */
    suspend fun jobStatus(state: JsonObject): ApiResult = call("POST", "/phone/job-status", state)

    /** Before every dial: {"go": true} or {"go": false, "reason": …}. */
    suspend fun jobStart(msgId: String, attempt: Int): ApiResult = call("POST", "/phone/job-start", buildJsonObject {
        put("msg_id", msgId)
        put("attempt", attempt)
    })

    /** "app-need-input" over HTTP. */
    suspend fun jobInput(question: JsonObject): ApiResult = call("POST", "/phone/job-input", question)

    /**
     * A wallet app receipt shared to the app (multipart): the picture + id, package,
     * text (shared with it), ocr (read on the phone), shared_at.
     */
    suspend fun proof(meta: JsonObject, image: File?): ApiResult = withContext(Dispatchers.IO) {
        val url = store.server?.trim()?.trimEnd('/')?.let { "$it/api/phone/proof" }
            ?: return@withContext ApiResult.Fail(0, "no_server", "Server address is not set")
        val body = MultipartBody.Builder().setType(MultipartBody.FORM).apply {
            listOf("id", "package", "text", "ocr", "shared_at").forEach { key ->
                meta.str(key)?.takeIf { it.isNotEmpty() }?.let { addFormDataPart(key, it) }
            }
            if (image != null) {
                val mime = meta.str("mime")?.takeIf { it.startsWith("image/") } ?: "image/png"
                val ext = mime.substringAfter('/').substringBefore(';').ifEmpty { "png" }
                addFormDataPart("image", "receipt.$ext", image.asRequestBody(mime.toMediaType()))
            }
        }.build()
        try {
            val request = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .apply { store.token?.let { header("Authorization", "Bearer $it") } }
                .post(body)
                .build()
            execute(request)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalArgumentException) {
            ApiResult.Fail(0, "bad_url", "Not a valid server address: $url")
        } catch (e: Exception) {
            ApiResult.Fail(0, "network", "Can't reach the server (${e.message ?: e.javaClass.simpleName})")
        }
    }

    /** Pusher private-channel auth: {"auth": "key:signature"}. */
    suspend fun socketAuth(authUrl: String, socketId: String, channel: String): ApiResult =
        call("POST", "", buildJsonObject {
            put("socket_id", socketId)
            put("channel_name", channel)
        }, absoluteUrl = authUrl)

    // ── HTTP ──────────────────────────────────────────────────────────

    private suspend fun call(
        verb: String,
        path: String,
        body: JsonElement? = null,
        server: String? = store.server,
        auth: Boolean = true,
        absoluteUrl: String? = null,
    ): ApiResult = withContext(Dispatchers.IO) {
        val url = absoluteUrl ?: (server?.trim()?.trimEnd('/')?.let { "$it/api$path" }
            ?: return@withContext ApiResult.Fail(0, "no_server", "Server address is not set"))

        try {
            val request = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .apply { if (auth) store.token?.let { header("Authorization", "Bearer $it") } }
                .apply {
                    if (verb == "GET") get()
                    else method(verb, (body?.toString() ?: "{}").toRequestBody(jsonType))
                }
                .build()

            execute(request)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalArgumentException) {
            ApiResult.Fail(0, "bad_url", "Not a valid server address: $url")
        } catch (e: Exception) {
            ApiResult.Fail(0, "network", "Can't reach the server (${e.message ?: e.javaClass.simpleName})")
        }
    }

    /** Cancelling the coroutine (withTimeout) really stops the call. */
    private suspend fun execute(request: Request): ApiResult = suspendCancellableCoroutine { cont ->
        val call = http.newCall(request)
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                val result = runCatching { parse(response) }
                if (cont.isActive) result.fold({ cont.resume(it) }, { cont.resumeWithException(it) })
            }
        })
    }

    private fun parse(answer: Response): ApiResult =
        answer.use { response ->
            val json = parseObject(response.body?.string()) ?: JsonObject(emptyMap())
            if (response.isSuccessful) {
                ApiResult.Ok(response.code, json)
            } else {
                val message = json.str("message") ?: "Server error (HTTP ${response.code})"
                ApiResult.Fail(response.code, json.str("code"), message)
            }
        }
}
