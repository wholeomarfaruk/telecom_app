package software.toolshub.telecomserverapp.sms

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import software.toolshub.telecomserverapp.TelecomApp
import software.toolshub.telecomserverapp.net.ApiResult
import java.io.File

/**
 * Received SMS waiting for the server (POST /phone/sms, up to 100 at once).
 * Kept in a file so nothing is lost while offline or after a restart; the server
 * drops duplicates itself, so sending one twice is harmless.
 */
object SmsOutbox {

    private const val MAX_KEPT = 1000
    private val lock = Mutex()

    private fun file(context: Context) = File(context.filesDir, "sms_outbox.json")

    suspend fun add(context: Context, messages: List<JsonObject>) = lock.withLock {
        withContext(Dispatchers.IO) { write(context, (read(context) + messages).takeLast(MAX_KEPT)) }
    }

    suspend fun size(context: Context): Int = lock.withLock { withContext(Dispatchers.IO) { read(context).size } }

    /** Send what is waiting. Stops at the first batch the server can't take now. */
    suspend fun flush(context: Context) = lock.withLock {
        val api = TelecomApp.of(context).api
        while (true) {
            val pending = withContext(Dispatchers.IO) { read(context) }
            if (pending.isEmpty()) return@withLock
            val batch = pending.take(100)
            when (val r = api.sms(batch)) {
                // stored and duplicate both mean "the server has it".
                is ApiResult.Ok -> withContext(Dispatchers.IO) { write(context, pending.drop(batch.size)) }
                is ApiResult.Fail -> {
                    if (r.status == 422) {
                        // Bad data the server will never take: drop it, don't block the rest.
                        withContext(Dispatchers.IO) { write(context, pending.drop(batch.size)) }
                    } else {
                        return@withLock   // offline / not approved yet / signed out: keep for later
                    }
                }
            }
        }
    }

    private fun read(context: Context): List<JsonObject> = runCatching {
        (Json.parseToJsonElement(file(context).readText()) as JsonArray).mapNotNull { it as? JsonObject }
    }.getOrDefault(emptyList())

    private fun write(context: Context, messages: List<JsonObject>) {
        val f = file(context)
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(JsonArray(messages).toString())
        tmp.renameTo(f)
    }
}
