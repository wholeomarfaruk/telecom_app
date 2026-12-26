package software.toolshub.telecomserverapp.agent

import android.annotation.SuppressLint
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import software.toolshub.telecomserverapp.net.Api
import software.toolshub.telecomserverapp.net.ApiResult
import software.toolshub.telecomserverapp.ussd.UssdAccessibilityService
import software.toolshub.telecomserverapp.ussd.UssdEngine
import software.toolshub.telecomserverapp.ussd.UssdJob
import software.toolshub.telecomserverapp.ussd.UssdResult
import software.toolshub.telecomserverapp.util.bool
import software.toolshub.telecomserverapp.util.obj
import software.toolshub.telecomserverapp.util.parseObject
import software.toolshub.telecomserverapp.util.str

/**
 * The phone's job line: USSD jobs run one at a time, in order.
 *
 *  - a msg_id runs once, ever (kept on disk): a re-sent job.assign is acked, not run;
 *  - the server hears "queued (#n)" / "running" (app-job-status);
 *  - a "retry" rule (e.g. "Connection problem or invalid MMI code", before the PIN)
 *    puts the job at the end of the line: the other jobs run, it runs again after
 *    its wait, at most UssdEngine.MAX_RETRIES times; the server hears "queued" + a note;
 *  - a USSD that stops answering is cancelled and the line goes on; before the PIN the
 *    job comes back once the same way, after the PIN never (the server waits for the SMS);
 *  - right before every dial the server must say yes (job-start): a job sent again as
 *    another one, cancelled or already paid is dropped, so nothing is paid twice;
 *  - every result is kept on disk until the server confirms it (POST /phone/job-result),
 *    so a result made while offline still arrives;
 *  - jobs themselves (with the PIN) live in memory only. After an app restart those never
 *    dialed are reported failed (nothing was sent); for one that was running, the
 *    server's job.status gets "unknown" and staff check it.
 *
 * Runs on the service's main thread.
 */
class JobLine(
    private val context: Context,
    private val scope: CoroutineScope,
    private val api: Api,
    private val sendStatus: (JsonObject) -> Unit,
    /** "app-need-input": a USSD list, staff choose on the admin panel. */
    askStaff: (JsonObject) -> Unit,
    private val alert: (String) -> Unit,
) {
    private val store = JobStore(context)
    private val engine = UssdEngine(context, askStaff) { AgentState.log(it) }
    private val line = Channel<UssdJob>(Channel.UNLIMITED)
    private val waiting = mutableListOf<UssdJob>()
    private var running: UssdJob? = null
    /** Why a job waits again (retry rule), sent with each "queued" until it runs. */
    private val notes = mutableMapOf<String, String>()
    /** The USSD screens of the try that is put back: sent once, with its first "queued", for the timeline. */
    private val triedScreens = mutableMapOf<String, List<String>>()

    fun start() {
        // Left in the line when the app stopped: they were never dialed.
        store.undialed().forEach { msgId ->
            store.saveResult(msgId, UssdResult(UssdResult.FAILED, null, "Not dialed: the app restarted, nothing was sent").toJson(msgId, null))
            store.dialed(msgId)
        }
        scope.launch {
            for (job in line) {
                waiting.remove(job)
                try {
                    run(job)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    crashed(job, e)   // one bad job must never stop the line
                }
                waiting.forEachIndexed { index, next -> status(next.msgId, "queued", index + 1) }
            }
        }
        scope.launch {
            while (isActive) {
                deliverResults()
                delay(30_000)
            }
        }
    }

    /** True the first time a msg_id is seen (sms.send …): a re-send must not act twice. */
    fun firstTime(msgId: String): Boolean = store.markSeen(msgId)

    /** A test from the app's screen: runs in the same line, so it never overlaps a job. */
    fun test(code: String, slot: Int) {
        AgentState.testResult.value = "Running $code on SIM $slot…"
        enqueue(UssdJob.test(code, slot))
    }

    /** False when this msg_id was already taken (a re-send). */
    fun enqueue(job: UssdJob): Boolean {
        if (!job.isTest && !store.markSeen(job.msgId)) return false
        if (!job.isTest) store.markUndialed(job.msgId)
        // Decide "queued" before handing it over: on the main thread the worker may
        // start it at once, and must not be followed by a stale "queued (#0)".
        val busy = running != null || waiting.isNotEmpty()
        waiting.add(job)
        if (busy) status(job.msgId, "queued", waiting.size)
        line.trySend(job)
        publish()
        return true
    }

    /** The answer to job.status for [msgId]. */
    fun statusOf(msgId: String): JsonObject {
        running?.takeIf { it.msgId == msgId }?.let { return statusJson(msgId, "running") }
        waiting.indexOfFirst { it.msgId == msgId }.takeIf { it >= 0 }?.let { return statusJson(msgId, "queued", it + 1) }
        if (store.result(msgId) != null) {
            store.markUndelivered(msgId)   // send its result again too
            scope.launch { deliverResults() }
            return statusJson(msgId, "done")
        }
        return statusJson(msgId, "unknown")
    }

    /** "job.input": staff's option for the list the running job waits at (null = none). */
    fun answer(jobMsgId: String, inputId: String, value: String?): Boolean = engine.answer(jobMsgId, inputId, value)

    /** Socket back: send what is waiting. */
    fun onOnline() {
        scope.launch { deliverResults() }
    }

    private fun crashed(job: UssdJob, e: Exception) {
        running = null
        publish()
        AgentState.log("■ ${job.label}: app error ${e.message ?: e.javaClass.simpleName}")
        if (job.isTest || store.result(job.msgId) != null) return
        // Where it stopped is not known: never "failed", so nobody sends it again unchecked.
        store.dialed(job.msgId)
        store.saveResult(job.msgId, UssdResult(UssdResult.WAITING, null, "App error — check the wallet SMS").toJson(job.msgId, job.transaction))
        scope.launch { deliverResults() }
    }

    /** null = dial. Else what the job ends with (or waits for) without a dial. */
    private suspend fun refused(job: UssdJob): UssdResult? {
        if (!job.confirmStart || job.isTest) return null
        repeat(START_TRIES) { n ->
            if (n > 0) delay(3_000)
            when (val r = withTimeoutOrNull(8_000) { api.jobStart(job.msgId, job.attempts) }) {
                is ApiResult.Ok ->
                    return if (r.body.bool("go") == true) null
                    else UssdResult(UssdResult.FAILED, null, "Not dialed: ${r.body.str("reason") ?: "the server said no"}")
                is ApiResult.Fail -> if (r.status == 404) return UssdResult(UssdResult.FAILED, null, "Not dialed: the server doesn't know this job")
                null -> Unit   // too slow: ask again
            }
        }
        // Without the server's yes nothing is dialed: it may have been sent again on another phone.
        val why = "the phone can't reach the server"
        return if (job.attempts < UssdEngine.MAX_RETRIES) UssdResult.retryLater(null, "Not dialed: $why", 20)
        else UssdResult(UssdResult.FAILED, null, "Not dialed: $why")
    }

    private suspend fun run(job: UssdJob) {
        running = job
        notes.remove(job.msgId)
        publish()
        if (!job.isTest) status(job.msgId, "running")
        AgentState.log("▶ ${job.label}")
        if (!UssdAccessibilityService.isEnabled(context)) {
            alert("USSD access is off: jobs fail until you turn it on.")
        }

        val refusal = refused(job)
        if (refusal == null && !job.isTest) store.dialed(job.msgId)   // on disk before the dial
        val result = refusal ?: engine.run(job)

        running = null
        publish()
        if (result.status == UssdResult.RETRY_LATER && !job.isTest) {
            retryLater(job, result)
            return
        }
        AgentState.log("■ ${job.label}: ${result.status}${result.reason?.let { " — $it" } ?: ""}")
        if (job.isTest) {
            AgentState.testResult.value = "${result.status.uppercase()}\n${result.response ?: result.reason.orEmpty()}"
            return
        }
        store.saveResult(job.msgId, result.toJson(job.msgId, job.transaction))
        store.dialed(job.msgId)
        status(job.msgId, "done")
        deliverResults()
    }

    /**
     * Back to the end of the line: it counts as waiting at once (job.status says
     * "queued", the server keeps waiting) and joins the line after its wait.
     */
    private fun retryLater(job: UssdJob, result: UssdResult) {
        job.attempts++
        val note = "${result.reason ?: "USSD problem"} — trying again in ${result.retryAfterSeconds} s (${job.attempts}/${UssdEngine.MAX_RETRIES})"
        AgentState.log("↻ ${job.label}: $note")
        notes[job.msgId] = note
        store.markUndialed(job.msgId)
        if (result.screens.isNotEmpty()) triedScreens[job.msgId] = result.screens
        waiting.add(job)
        status(job.msgId, "queued", waiting.size)
        publish()
        scope.launch {
            delay(result.retryAfterSeconds * 1000L)
            line.trySend(job)
        }
    }

    private suspend fun deliverResults() {
        for ((msgId, body) in store.undelivered()) {
            when (val r = api.jobResult(body)) {
                is ApiResult.Ok -> store.markDelivered(msgId)
                is ApiResult.Fail -> when {
                    // The server will never take it (job gone / bad data): stop trying.
                    r.status == 404 || r.status == 422 -> store.markDelivered(msgId)
                    else -> return   // offline or signed out: try later
                }
            }
        }
    }

    private fun status(msgId: String, state: String, position: Int? = null) {
        if (msgId.startsWith("test")) return   // tests are the app's own, the server doesn't know them
        sendStatus(statusJson(msgId, state, position))
    }

    private fun statusJson(msgId: String, state: String, position: Int? = null) = buildJsonObject {
        put("msg_id", msgId)
        put("state", state)
        position?.let { put("position", it) }
        if (state == "queued") notes[msgId]?.let { put("note", it.take(200)) }
        if (state == "queued") triedScreens.remove(msgId)?.let { list -> put("screens", buildJsonArray { list.take(30).forEach { add(it.take(500)) } }) }
    }

    private fun publish() {
        AgentState.job.value = running?.label
        AgentState.queued.value = waiting.size
    }
}

private const val START_TRIES = 3

private val UssdJob.isTest: Boolean get() = msgId.startsWith("test")

/**
 * What the job line keeps on disk (no PIN, no job steps): the msg_ids it has taken
 * and the results, until the server has them. Plain prefs: nothing secret here.
 */
class JobStore(context: Context) {
    private val prefs = context.getSharedPreferences("job_line", Context.MODE_PRIVATE)

    /** Remember [msgId]; false when it was already there. */
    fun markSeen(msgId: String): Boolean {
        val seen = (parseArray(prefs.getString(K_SEEN, null))).map { (it as JsonPrimitive).content }
        if (msgId in seen) return false
        prefs.edit().putString(K_SEEN, JsonArray((seen + msgId).takeLast(300).map(::JsonPrimitive)).toString()).apply()
        return true
    }

    /** Taken, but not dialed (yet, or since its last try). */
    fun undialed(): List<String> = parseArray(prefs.getString(K_UNDIALED, null)).map { (it as JsonPrimitive).content }

    fun markUndialed(msgId: String): Unit = saveUndialed(undialed() - msgId + msgId)

    fun dialed(msgId: String): Unit = saveUndialed(undialed() - msgId)

    @SuppressLint("ApplySharedPref")   // must be on disk before the phone dials
    private fun saveUndialed(ids: List<String>) {
        prefs.edit().putString(K_UNDIALED, JsonArray(ids.takeLast(300).map(::JsonPrimitive)).toString()).commit()
    }

    fun saveResult(msgId: String, result: JsonObject) = edit { put(msgId, entry(result, delivered = false)) }

    fun result(msgId: String): JsonObject? = results()[msgId]?.let { (it as? JsonObject)?.obj("r") }

    fun undelivered(): List<Pair<String, JsonObject>> = results().mapNotNull { (id, e) ->
        val entry = e as? JsonObject ?: return@mapNotNull null
        if (entry.bool("d") == true) null else entry.obj("r")?.let { id to it }
    }

    fun markDelivered(msgId: String) = setDelivered(msgId, true)

    fun markUndelivered(msgId: String) = setDelivered(msgId, false)

    private fun setDelivered(msgId: String, delivered: Boolean) = edit {
        val r = (this[msgId] as? JsonObject)?.obj("r") ?: return@edit
        put(msgId, entry(r, delivered))
    }

    private fun entry(result: JsonObject, delivered: Boolean) = buildJsonObject {
        put("r", result)
        put("d", delivered)
        put("t", System.currentTimeMillis())
    }

    private fun results(): JsonObject = parseObject(prefs.getString(K_RESULTS, null)) ?: JsonObject(emptyMap())

    /** Keep the newest 100 results. */
    private fun edit(change: LinkedHashMap<String, kotlinx.serialization.json.JsonElement>.() -> Unit) {
        val map = LinkedHashMap(results())
        map.change()
        val kept = map.entries.sortedBy { ((it.value as? JsonObject)?.get("t") as? JsonPrimitive)?.content?.toLongOrNull() ?: 0 }
            .takeLast(100).associate { it.key to it.value }
        prefs.edit().putString(K_RESULTS, JsonObject(kept).toString()).apply()
    }

    private fun parseArray(text: String?): List<kotlinx.serialization.json.JsonElement> =
        text?.let { runCatching { kotlinx.serialization.json.Json.parseToJsonElement(it) as? JsonArray }.getOrNull() }.orEmpty()

    private companion object {
        const val K_SEEN = "seen"
        const val K_UNDIALED = "undialed"
        const val K_RESULTS = "results"
    }
}
