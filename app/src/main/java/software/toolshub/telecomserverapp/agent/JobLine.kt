package software.toolshub.telecomserverapp.agent

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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

/**
 * The phone's job line: USSD jobs run one at a time, in order.
 *
 *  - a msg_id runs once, ever (kept on disk): a re-sent job.assign is acked, not run;
 *  - the server hears "queued (#n)" / "running" (app-job-status);
 *  - every result is kept on disk until the server confirms it (POST /phone/job-result),
 *    so a result made while offline still arrives;
 *  - jobs themselves (with the PIN) live in memory only: after an app restart the
 *    server's job.status gets "unknown" and staff check it.
 *
 * Runs on the service's main thread.
 */
class JobLine(
    private val context: Context,
    private val scope: CoroutineScope,
    private val api: Api,
    private val sendStatus: (JsonObject) -> Unit,
    private val alert: (String) -> Unit,
) {
    private val store = JobStore(context)
    private val engine = UssdEngine(context) { AgentState.log(it) }
    private val line = Channel<UssdJob>(Channel.UNLIMITED)
    private val waiting = mutableListOf<UssdJob>()
    private var running: UssdJob? = null

    fun start() {
        scope.launch {
            for (job in line) {
                waiting.remove(job)
                run(job)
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

    /** Socket back: send what is waiting. */
    fun onOnline() {
        scope.launch { deliverResults() }
    }

    private suspend fun run(job: UssdJob) {
        running = job
        publish()
        if (!job.isTest) status(job.msgId, "running")
        AgentState.log("▶ ${job.label}")
        if (!UssdAccessibilityService.isEnabled(context)) {
            alert("USSD access is off: jobs fail until you turn it on.")
        }

        val result = engine.run(job)

        running = null
        publish()
        AgentState.log("■ ${job.label}: ${result.status}${result.reason?.let { " — $it" } ?: ""}")
        if (job.isTest) {
            AgentState.testResult.value = "${result.status.uppercase()}\n${result.response ?: result.reason.orEmpty()}"
            return
        }
        store.saveResult(job.msgId, result.toJson(job.msgId, job.transaction))
        status(job.msgId, "done")
        deliverResults()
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
    }

    private fun publish() {
        AgentState.job.value = running?.label
        AgentState.queued.value = waiting.size
    }
}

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
        const val K_RESULTS = "results"
    }
}
