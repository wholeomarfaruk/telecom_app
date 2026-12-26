package software.toolshub.telecomserverapp.sms

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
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
 *
 * Saving never waits for the network (its own lock): an SMS that arrives while others
 * are being sent, or in the middle of a USSD, is on disk at once.
 */
object SmsOutbox {

    private const val MAX_KEPT = 1000
    private val lock = Mutex()      // the file
    private val sending = Mutex()   // one sender at a time

    /** How many SMS wait for the server, for the app's screen. */
    val waiting = MutableStateFlow(0)

    private fun file(context: Context) = File(context.filesDir, "sms_outbox.json")

    suspend fun add(context: Context, messages: List<JsonObject>) = change(context) { (it + messages).takeLast(MAX_KEPT) }

    /** Count what is on disk (after a start). */
    suspend fun refresh(context: Context) {
        pending(context)
    }

    private suspend fun pending(context: Context): List<JsonObject> = lock.withLock {
        withContext(Dispatchers.IO) { read(context) }.also { waiting.value = it.size }
    }

    private suspend fun change(context: Context, edit: (List<JsonObject>) -> List<JsonObject>) = lock.withLock {
        withContext(NonCancellable + Dispatchers.IO) {
            val now = edit(read(context))
            write(context, now)
            waiting.value = now.size
        }
    }

    /** Send what is waiting. Stops at the first batch the server can't take now. */
    suspend fun flush(context: Context) = sending.withLock {
        val api = TelecomApp.of(context).api
        var oneByOne = 0
        while (true) {
            val list = pending(context)
            if (list.isEmpty()) return@withLock
            val batch = list.take(if (oneByOne-- > 0) 1 else 100)
            when (val r = api.sms(batch)) {
                // stored and duplicate both mean "the server has it".
                is ApiResult.Ok -> remove(context, batch)
                is ApiResult.Fail -> {
                    if (r.status == 422 && batch.size > 1) {
                        oneByOne = batch.size   // one of them is bad: find it, lose no other
                    } else if (r.status == 422) {
                        // Bad data the server will never take: drop it, don't block the rest.
                        remove(context, batch)
                    } else {
                        return@withLock   // offline / not approved yet / signed out: keep for later
                    }
                }
            }
        }
    }

    /** Only what was sent: others may have arrived meanwhile. */
    private suspend fun remove(context: Context, sent: List<JsonObject>) {
        val gone = sent.toSet()
        change(context) { all -> all.filterNot { it in gone } }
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
