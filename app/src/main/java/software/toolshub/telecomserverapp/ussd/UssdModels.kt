package software.toolshub.telecomserverapp.ussd

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import software.toolshub.telecomserverapp.util.arr
import software.toolshub.telecomserverapp.util.bool
import software.toolshub.telecomserverapp.util.int
import software.toolshub.telecomserverapp.util.str

/** One script step from the server: dial | reply | wait. */
data class UssdStep(
    val action: String,
    val value: String?,
    val expect: Regex?,
    val final: Boolean,
)

/** An issue rule: on a screen matching [match], do [action] (reply | reply_option | ask_user | abort | retry | wait). */
data class UssdRule(
    val match: Regex,
    val action: String,
    val value: String?,
)

/**
 * A job.assign. Held in memory only: [pin] is never written to disk or logged.
 * [label] is what the screen and the log show ("bKash send_money · TX…").
 */
class UssdJob(
    val msgId: String,
    val transaction: String?,
    val slot: Int,
    val ussdCode: String?,
    val steps: List<UssdStep>,
    val rules: List<UssdRule>,
    val timeoutSeconds: Int,
    val requiresPin: Boolean,
    val pin: String?,
    val label: String,
    /** Server patterns Android's regex engine refused: the job must not run without them. */
    val badPatterns: List<String> = emptyList(),
) {
    override fun toString(): String = "UssdJob($label)"   // never the PIN

    /** How many times a "retry" rule put it back in the line (the job line counts). */
    var attempts: Int = 0

    companion object {
        /** null when the message can't be a job (no slot / no steps). */
        fun from(msgId: String, data: JsonObject): UssdJob? {
            val slot = data.int("slot") ?: return null
            val bad = mutableListOf<String>()
            fun compile(pattern: String?): Regex? = pattern?.takeIf { it.isNotBlank() }?.let { p ->
                regexOrNull(p).also { if (it == null) bad += p }
            }
            val steps = data.arr("steps").orEmpty().mapNotNull { (it as? JsonObject)?.toStep(::compile) }
            val rules = data.arr("rules").orEmpty().mapNotNull { (it as? JsonObject)?.toRule(::compile) }
            val ussd = data.str("ussd_code")
            if (steps.isEmpty() && ussd.isNullOrBlank()) return null
            return UssdJob(
                msgId = msgId,
                transaction = data.str("transaction"),
                slot = slot,
                ussdCode = ussd,
                steps = steps,
                rules = rules,
                timeoutSeconds = (data.int("timeout_seconds") ?: 120).coerceIn(30, 600),
                requiresPin = data.bool("requires_pin") ?: false,
                pin = data.str("pin")?.takeIf { it.isNotEmpty() },
                label = listOfNotNull(data.str("wallet"), data.str("action"), data.str("transaction")).joinToString(" · "),
                badPatterns = bad,
            )
        }

        /** A test from the app's own screen: dial [code] and read the first answer. */
        fun test(code: String, slot: Int) = UssdJob(
            msgId = "test-${System.currentTimeMillis()}", transaction = null, slot = slot, ussdCode = code,
            steps = listOf(UssdStep("dial", code, null, false)), rules = emptyList(),
            timeoutSeconds = 60, requiresPin = false, pin = null, label = "Test $code",
        )

        private fun JsonObject.toStep(compile: (String?) -> Regex?): UssdStep? {
            val action = str("action") ?: return null
            return UssdStep(action, plain("value"), compile(str("expect")), bool("final") ?: false)
        }

        private fun JsonObject.toRule(compile: (String?) -> Regex?): UssdRule? {
            val match = compile(str("match")) ?: return null
            return UssdRule(match, str("action") ?: return null, plain("value"))
        }

        /** "value" may come as a number ("1"), keep it as text. */
        private fun JsonObject.plain(key: String): String? = (this[key] as? JsonPrimitive)?.let { p ->
            p.contentOrNull ?: p.booleanOrNull?.toString() ?: p.doubleOrNull?.toString()
        }

        /** Patterns are Java-style ("(?i)pin"); a broken one is skipped, never crashes a job. */
        fun regexOrNull(pattern: String?): Regex? =
            pattern?.takeIf { it.isNotBlank() }?.let { runCatching { Regex(it) }.getOrNull() }
    }
}

/** What a job ended with; this is what app-job-result carries (no PIN anywhere). */
data class UssdResult(
    val status: String,          // successful | failed | waiting
    val response: String?,       // the last USSD screen
    val reason: String?,
    val trxId: String? = null,
    val balance: Double? = null,
    /** What the wallet took, as the screen says ("Fee Tk 5.00"). */
    val fee: Double? = null,
    /** RETRY_LATER only: seconds before the job line runs it again. */
    val retryAfterSeconds: Int = 0,
    /** Every screen of the session and what was sent ("→ (PIN)"), for the server's timeline. */
    val screens: List<String> = emptyList(),
) {
    fun toJson(msgId: String, transaction: String?): JsonObject = buildJsonObject {
        put("msg_id", msgId)
        transaction?.let { put("transaction", it) }
        put("status", status)
        response?.let { put("response", it.take(2000)) }
        reason?.let { put("reason", it.take(250)) }
        trxId?.let { put("trx_id", it.take(40)) }
        balance?.let { put("balance", it) }
        fee?.let { put("fee", it) }
        if (screens.isNotEmpty()) put("screens", buildJsonArray { screens.take(30).forEach { add(it.take(500)) } })
    }

    companion object {
        const val SUCCESSFUL = "successful"
        const val FAILED = "failed"
        const val WAITING = "waiting"
        /** Never sent to the server: the job line puts the job back (a "retry" rule, before the PIN). */
        const val RETRY_LATER = "retry_later"

        fun retryLater(screen: String?, why: String, seconds: Int) = UssdResult(RETRY_LATER, screen, why, retryAfterSeconds = seconds)
    }
}

/** Android's regex engine (ICU) needs every brace escaped, unlike desktop Java. */
private val PLACEHOLDER = Regex("""\{\{\s*([A-Za-z_]+)\s*(?:\|([^\}]*))?\}\}""")

/** {{PIN}} → the PIN; {{name|default}} → default; any other {{name}} → "". The server fills the rest. */
fun renderValue(value: String, pin: String?): String =
    PLACEHOLDER.replace(value) { m ->
        when {
            m.groupValues[1].equals("PIN", ignoreCase = true) -> pin.orEmpty()
            else -> m.groupValues[2]
        }
    }
