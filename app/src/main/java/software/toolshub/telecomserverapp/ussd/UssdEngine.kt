package software.toolshub.telecomserverapp.ussd

import android.annotation.SuppressLint
import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import android.telecom.TelecomManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

/**
 * Runs one USSD job: dial → for each screen check the issue rules, then the step's
 * "expect", type the step's value → read the result.
 *
 * The money rule: until the final step (the PIN) is sent, nothing has happened on the
 * wallet, so any problem is "failed" and staff may simply send again. After it, an
 * unclear end is "waiting": the server waits for the wallet's SMS or staff check.
 *
 * A USSD that goes silent is given up after the job's step / final wait and cancelled,
 * so the line goes on. Before the PIN the job runs once more later; after the PIN never
 * (the money may have gone). A late answer is kept away from the next job ([clearLine]).
 *
 * An "ask_user" rule holds the USSD open and asks staff through [ask]; their choice
 * comes back through [answer].
 *
 * An "offers" step is an operator's offer list over one or more pages: an offer check
 * reads them all and stops there; a recharge with a picked offer turns the pages until
 * it finds that offer's text, and types its number.
 *
 * Never logs a typed value: the PIN goes only into the dialog.
 */
class UssdEngine(
    private val context: Context,
    private val ask: (JsonObject) -> Unit = {},
    private val log: (String) -> Unit,
) {

    private class Outcome(val result: UssdResult) : Exception()

    /** Staff's answer; [value] null = choose nothing. */
    private class Answer(val value: String?)

    private class Question(val jobMsgId: String, val inputId: String, val answer: CompletableDeferred<Answer>)

    @Volatile
    private var question: Question? = null

    /** "job.input" from the server. False when nothing waits for it (late, or a re-send). */
    fun answer(jobMsgId: String, inputId: String, value: String?): Boolean {
        val open = question?.takeIf { it.jobMsgId == jobMsgId && it.inputId == inputId } ?: return false
        return open.answer.complete(Answer(value?.trim()?.takeIf { it.isNotEmpty() }))
    }

    suspend fun run(job: UssdJob): UssdResult {
        val service = UssdAccessibilityService.current
            ?: return failed(null, "USSD access is off on the phone (Settings → Accessibility → Telecom Server)")
        if (job.requiresPin && job.pin == null) return failed(null, "The job came without the PIN")
        job.badPatterns.firstOrNull()?.let {
            return failed(null, "This regex doesn't work on Android, fix it in the script / rules: $it")
        }

        val steps = job.steps.toMutableList()
        if (steps.firstOrNull()?.action != "dial") {
            val code = job.ussdCode?.takeIf { it.isNotBlank() } ?: return failed(null, "The script has no USSD code to dial")
            steps.add(0, UssdStep("dial", code, null, false))
        }
        // The step after which the wallet may have acted: the one marked final, else the last.
        val finalIndex = steps.indexOfLast { it.final }.takeIf { it >= 0 } ?: steps.lastIndex

        val wake = wakeScreen()
        // Nothing of another session may be on the screen: it would be read as this job's answer.
        val blocked = when {
            !waitForCallEnd() -> "The phone is in a call"
            !clearLine(service, quietMs = 0, maxMs = CLEAR_MAX_MS) -> "Another USSD window is open and can't be closed"
            else -> null
        }
        if (blocked != null) {
            runCatching { wake?.release() }
            return if (job.attempts < MAX_RETRIES) UssdResult.retryLater(null, blocked, 30) else failed(null, "Not dialed: $blocked")
        }

        val session = Session(service, job, steps, finalIndex)
        val late = mutableListOf<UssdScreen>()
        service.listening = true
        val answer = try {
            // Time spent asking staff doesn't count (Session.deadline), so leave room for it here.
            val asking = if (job.askSeconds > 0) MAX_ASKS * (job.askSeconds + ANSWER_GRACE_S) else 0
            withTimeout((job.timeoutSeconds + asking) * 1000L) { session.run() }
        } catch (e: Outcome) {
            e.result
        } catch (e: TimeoutCancellationException) {
            session.unsure("No USSD answer in ${job.timeoutSeconds} s")
        } catch (e: DialError) {
            failed(null, e.message ?: "Dial failed")
        } catch (e: CancellationException) {
            throw e   // the service is stopping
        } catch (e: Exception) {
            session.unsure("App error: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            service.listening = false
            withContext(NonCancellable) {
                // Leave no USSD session open on the phone. After a silent one wait longer:
                // its answer may still come, and must not land in the next job.
                runCatching {
                    delay(300)
                    val quiet = if (session.silent) LATE_QUIET_MS else 500L
                    if (!clearLine(service, quiet, CLEAR_MAX_MS, late, session.last?.text)) log("The USSD window can't be closed")
                }
            }
            runCatching { wake?.release() }
        }
        val result = if (job.offers?.collect == true) session.collected(answer) else session.withLate(answer, late)
        // Every screen of the session goes to the server's timeline (the PIN never does).
        return if (session.trail.isEmpty()) result else result.copy(screens = session.trail.toList())
    }

    /**
     * Close every USSD dialog and see none for [quietMs]. What they said goes to [seen].
     * [lastText]: the session's own last screen, for phones whose dialogs have other parts.
     * False when one is still up after [maxMs].
     */
    private suspend fun clearLine(service: UssdAccessibilityService, quietMs: Long, maxMs: Long, seen: MutableList<UssdScreen>? = null, lastText: String? = null): Boolean {
        val end = SystemClock.elapsedRealtime() + maxMs
        var quietSince = SystemClock.elapsedRealtime()
        while (true) {
            val now = SystemClock.elapsedRealtime()
            if (service.dialogUp() || (lastText != null && service.readScreen()?.text == lastText)) {
                service.readScreen()?.let { screen -> if (seen != null && seen.none { it.text == screen.text }) seen.add(screen) }
                if (now >= end) return false
                service.closeDialog()
                delay(600)
                quietSince = SystemClock.elapsedRealtime()
            } else {
                if (now - quietSince >= quietMs || now >= end) return true
                delay(250)
            }
        }
    }

    /** A call and a USSD don't go together. True when there is none (any more). */
    private suspend fun waitForCallEnd(): Boolean {
        repeat(CALL_WAIT_S) {
            if (!inCall()) return true
            if (it == 0) log("In a call: waiting for it to end")
            delay(1_000)
        }
        return !inCall()
    }

    @SuppressLint("MissingPermission")
    private fun inCall(): Boolean = runCatching {
        context.getSystemService(TelecomManager::class.java)?.isInManagedCall == true
    }.getOrDefault(false)

    private inner class Session(
        val service: UssdAccessibilityService,
        val job: UssdJob,
        val steps: List<UssdStep>,
        val finalIndex: Int,
    ) {
        var finalSent = false

        /** The job's own time limit; asking staff moves it. */
        private var deadline = SystemClock.elapsedRealtime() + job.timeoutSeconds * 1000L
        private var asks = 0

        /** It stopped answering: cancelled by us, its answer may still come. */
        var silent = false
            private set
        private var askReplyUsed = false
        private var pagesTurned = 0

        /** The pages of the offer list seen so far. */
        private val pages = mutableListOf<String>()
        private var pageKeyShown = false

        /**
         * An offer was typed and its answer isn't known: the operator may have sold it at once.
         * Counted like the PIN until the screen the step expects comes.
         */
        private var offerTyped = false
        var last: UssdScreen? = null

        /**
         * The "expect" of the last step sent: the screen that follows it must match.
         * A rule's reply keeps it, so an optional screen (e.g. "Enter Reference")
         * can come in between.
         */
        var expected: Regex? = null

        /** The whole USSD conversation: each screen, and what was dialed / sent ("→ (PIN)" for the PIN). */
        val trail = mutableListOf<String>()

        private fun note(line: String) {
            if (trail.size >= MAX_TRAIL) return
            val pin = job.pin?.takeIf { it.length >= 4 }
            trail.add((if (pin != null) line.replace(pin, "****") else line).take(500))
        }

        /** After the PIN: waiting (the money may have gone). Before: failed (it can't have). */
        fun unsure(why: String, screen: UssdScreen? = last): UssdResult =
            if (finalSent) UssdResult(UssdResult.WAITING, screen?.text, "$why — after the PIN: check the wallet SMS")
            else failed(screen?.text, "$why — before the PIN, nothing was sent")

        /**
         * The USSD went silent. Before the PIN nothing was sent: once more, at the end of
         * the line (the other jobs run meanwhile). After it: never again by itself.
         */
        private fun stuck(seconds: Long): UssdResult {
            silent = true
            val why = "The USSD stopped answering ($seconds s)"
            return if (!finalSent && job.attempts < MAX_RETRIES) UssdResult.retryLater(last?.text, why, 5) else unsure(why)
        }

        /** What still came while we were closing a silent session: after the PIN it may be the real answer. */
        fun withLate(answer: UssdResult, late: List<UssdScreen>): UssdResult {
            if (!silent) return answer
            val new = late.filter { it.text != last?.text }
            new.forEach { note("(late) ${it.text}") }
            if (!finalSent || answer.status != UssdResult.WAITING) return answer
            // Only a clear success. Never "failed": our own cancel brings screens like
            // "Connection problem or invalid MMI code", and the money may have gone.
            val said = new.lastOrNull { SUCCESS_WORDS.containsMatchIn(it.text) && !FAIL_WORDS.containsMatchIn(it.text) } ?: return answer
            return result(said)
        }

        private fun stop(result: UssdResult): Nothing = throw Outcome(result)

        /** An offer check ends well when any page was read, however the USSD ended. */
        fun collected(answer: UssdResult): UssdResult = when {
            pages.isEmpty() && answer.status == UssdResult.RETRY_LATER -> answer
            pages.isEmpty() -> UssdResult(UssdResult.FAILED, answer.response, answer.reason)
            else -> UssdResult(
                UssdResult.SUCCESSFUL, null,
                if (answer.status == UssdResult.SUCCESSFUL) answer.reason else answer.reason ?: "The USSD ended early",
                pages = pages.toList(),
            )
        }

        suspend fun run(): UssdResult {
            dial()
            var i = 1
            var screens = 0
            while (true) {
                while (i < steps.size && steps[i].action == "wait") {
                    delay(((steps[i].value?.toDoubleOrNull() ?: 2.0) * 1000).toLong().coerceIn(500, 30_000))
                    i++
                }

                val screen = nextScreen()
                if (++screens > MAX_SCREENS) stop(unsure("Too many USSD screens", screen))
                log("Screen ${screens}: ${screen.text.replace('\n', ' ').take(90)}")
                note(screen.text)

                // 1. Issue rules first, on every screen. A reply keeps the same step.
                // At the offer list its own step chooses, not an "ask_user" rule.
                val atOffers = i < steps.size && steps[i].action == "offers"
                val rule = job.rules.firstOrNull { !(atOffers && it.action == "ask_user") && it.match.containsMatchIn(screen.text) }
                if (rule != null) {
                    var handled = true
                    when (rule.action) {
                        "abort" -> stop(
                            // After the PIN a screen that also says "successful" is not a clear failure.
                            if (finalSent && SUCCESS_WORDS.containsMatchIn(screen.text) && !FAIL_WORDS.containsMatchIn(screen.text)) {
                                unsure("A stop rule matched a success screen: ${firstLine(screen.text)}", screen)
                            } else {
                                failed(screen.text, firstLine(screen.text))
                            },
                        )
                        "wait" -> stop(
                            // value "always": a "repeat" notice ("Possible duplicate request", "… within
                            // 3 minutes …"): the same one most likely went already — waiting even
                            // before the PIN, never failed. Otherwise: after the PIN waiting, before failed.
                            if (rule.value?.trim().equals("always", ignoreCase = true)) {
                                UssdResult(UssdResult.WAITING, screen.text, "${firstLine(screen.text)} — the same one may have gone already: waiting for the wallet SMS")
                            } else {
                                unsure(firstLine(screen.text), screen)
                            },
                        )
                        "ask_user" -> send(staffOption(screen), screen, secret = false)
                        "reply" -> {
                            val secret = rule.value.orEmpty().contains("PIN", true)
                            send(renderValue(rule.value.orEmpty(), job.pin), screen, secret, final = secret)
                        }
                        "reply_option" -> {
                            val option = optionNumber(screen.text, rule.value.orEmpty())
                                ?: stop(unsure("Menu option \"${rule.value}\" not on the screen", screen))
                            send(option, screen, secret = false)
                        }
                        "retry" -> {
                            // Never after the PIN (money may have gone): unsure → waiting for the SMS.
                            // Before the PIN a last failed try is "failed, nothing was sent".
                            if (finalSent || job.attempts >= MAX_RETRIES) stop(unsure("USSD asked to try again: ${firstLine(screen.text)}", screen))
                            // Not here: the job line puts it at the end and the phone runs its other
                            // jobs meanwhile. value = seconds before this one may run again ("5"), default 3, 1–60.
                            val waitSeconds = (rule.value?.trim()?.toIntOrNull() ?: 3).coerceIn(1, 60)
                            stop(UssdResult.retryLater(screen.text, firstLine(screen.text), waitSeconds))
                        }
                        else -> handled = false
                    }
                    if (handled) continue
                }

                // 2. A phone/network error dialog (no input box).
                if (!screen.hasInput && USSD_ERROR.containsMatchIn(screen.text)) stop(unsure(firstLine(screen.text), screen))

                // 3. Is this the screen the last step expected?
                expected?.let { want ->
                    if (!want.containsMatchIn(screen.text)) stop(unsure("Unexpected USSD screen: ${firstLine(screen.text)}", screen))
                    if (offerTyped && screen.hasInput && !SUCCESS_WORDS.containsMatchIn(screen.text)) {
                        // It asks on (the PIN): the offer alone bought nothing.
                        offerTyped = false
                        finalSent = false
                    }
                }

                // 4. All steps sent: this screen is the result.
                if (i >= steps.size) stop(result(screen))

                // 5. The next step, typed into this screen.
                val step = steps[i]
                if (step.action == "offers") {
                    if (offerList(step, screen, last = i >= finalIndex)) {
                        expected = step.expect
                        i++
                    } else {
                        expected = null   // the next page
                    }
                    continue
                }
                if (step.action != "reply") stop(unsure("Step ${i + 1} (${step.action}) can't run inside a USSD session", screen))
                if (!screen.hasInput) stop(unsure("The USSD menu ended early: ${firstLine(screen.text)}", screen))

                val secret = step.value.orEmpty().contains("PIN", true)
                // The step marked final, and always the PIN: after it nothing runs again by itself.
                send(renderValue(step.value.orEmpty(), job.pin), screen, secret, final = secret || i >= finalIndex)
                expected = step.expect
                i++
            }
        }

        private fun dial() {
            last = null
            service.drain()
            // A one-shot code may carry the PIN ("*555*017…*50*{{PIN}}#"): filled only for the dialer,
            // shown as (PIN) everywhere else.
            val code = steps[0].value.orEmpty()
            val shown = PIN_SLOT.replace(code, "(PIN)")
            log("Dialing $shown on SIM ${job.slot}")
            note("Dial $shown")
            SimDialer.dial(context, renderValue(code, job.pin), job.slot)
            expected = steps[0].expect
            // A one-shot code ("*247*…#"), or one that carries the PIN, acts on dial.
            if (finalIndex == 0 || PIN_SLOT.containsMatchIn(code)) finalSent = true
        }

        /**
         * One page of an offer list. True when an offer was typed (the step is done),
         * false when the next page was asked for. An offer check ends here.
         */
        private suspend fun offerList(step: UssdStep, screen: UssdScreen, last: Boolean): Boolean {
            val found = UssdOffers.offers(screen.text)
            val shown = UssdOffers.nextKey(screen.text)
            if (shown != null) pageKeyShown = true
            // The key from the script when the screens never say one; a page without it, after pages with it, is the last.
            val key = shown ?: step.value?.trim()?.takeIf { it.isNotEmpty() && !pageKeyShown }

            val want = job.offers
            if (want == null) {
                val option = staffOption(screen)
                val turn = option == key
                typeOffer(option, screen, step, last, turn)
                return !turn
            }

            val again = screen.text in pages
            if (!want.collect) {
                UssdOffers.find(screen.text, want.text, want.value)?.let { number ->
                    if (!screen.hasInput) stop(unsure("The offer list can't be answered", screen))
                    log("The offer is number $number")
                    typeOffer(number, screen, step, last, turn = false)
                    return true
                }
            }
            if (found.isNotEmpty() && !again) pages.add(screen.text)

            val end = found.isEmpty() || again || key == null || !screen.hasInput
            if (end || pages.size >= want.maxPages) {
                stop(
                    when {
                        !want.collect -> unsure("The offer is not in the operator's list now", screen)
                        pages.isEmpty() -> UssdResult(UssdResult.FAILED, screen.text, "No offer list came")
                        else -> UssdResult(UssdResult.SUCCESSFUL, null, if (end) null else "only the first ${pages.size} pages were read")
                    },
                )
            }
            typeOffer(key.orEmpty(), screen, step, last, turn = true)
            return false
        }

        private suspend fun typeOffer(value: String, screen: UssdScreen, step: UssdStep, last: Boolean, turn: Boolean) {
            val before = finalSent
            send(value, screen, secret = false, final = !turn)
            if (!turn) offerTyped = !before && !last && step.expect != null
        }

        /**
         * The option for a list that needs a person: the one staff chose at Send again, else
         * ask the server and hold the USSD open until they answer, the time is up, or the
         * operator closes it.
         */
        private suspend fun staffOption(screen: UssdScreen): String {
            if (job.askSeconds <= 0 || !screen.hasInput) stop(noOption("Needs staff input: ${firstLine(screen.text)}", screen))

            val chosen = job.askReply
            if (chosen != null && !askReplyUsed) {
                val option = if (chosen.label == null) chosen.value else sameOption(screen.text, chosen.label, chosen.value)
                val next = UssdOffers.nextKey(screen.text)
                if (option == null && next != null && pagesTurned < MAX_PAGES) {
                    pagesTurned++   // it may be on the next page
                    return next
                }
                askReplyUsed = true
                if (option != null) {
                    note("Option chosen before by staff")
                    return option
                }
                log("The chosen option is not in this list: asking staff")
            }

            if (++asks > MAX_ASKS) stop(noOption("Needs staff input: ${firstLine(screen.text)}", screen))
            val open = Question(job.msgId, UUID.randomUUID().toString(), CompletableDeferred())
            question = open
            val message = buildJsonObject {
                put("msg_id", job.msgId)
                put("input_id", open.inputId)
                put("screen", screen.text.take(2000))
                put("seconds", job.askSeconds)
            }
            log("Asking staff which option (${job.askSeconds} s)")
            val started = SystemClock.elapsedRealtime()
            var nextAsk = 0L
            var gone = 0
            try {
                while (true) {
                    val spent = SystemClock.elapsedRealtime() - started
                    if (spent >= (job.askSeconds + ANSWER_GRACE_S) * 1000L) stop(noOption("No answer from staff in time", screen))
                    if (spent >= nextAsk) {
                        ask(message)   // again with the same input_id: the first may have been lost
                        nextAsk = spent + ASK_AGAIN_MS
                    }
                    val answer = withTimeoutOrNull(1_000) { open.answer.await() }
                    if (answer != null) {
                        return answer.value ?: stop(noOption("Staff chose nothing", screen))
                    }
                    // The operator ends an idle session by itself. A few looks: a redraw can hide it for a moment.
                    gone = if (service.readScreen()?.text == screen.text) 0 else gone + 1
                    if (gone >= 3) stop(noOption("The list closed before staff answered", screen))
                }
            } finally {
                question = null
                deadline += SystemClock.elapsedRealtime() - started
            }
        }

        private fun noOption(why: String, screen: UssdScreen): UssdResult = unsure(why, screen).copy(asked = true)

        /** Type and press Send. Typed values are never logged (PIN). */
        private suspend fun send(value: String, screen: UssdScreen, secret: Boolean, final: Boolean = false) {
            if (!service.type(value)) stop(unsure("Couldn't type into the USSD dialog", screen))
            delay(250)
            // Before the press: if the phone says "not pressed" but it was, the money may have gone.
            if (final) finalSent = true
            if (!service.pressSend()) stop(unsure("Couldn't press Send on the USSD dialog", screen))
            log(if (secret) "→ (PIN sent)" else "→ sent ${value.length} characters")
            note(if (secret) "→ (PIN)" else "→ $value")
        }

        /** The next dialog that is new: another window, or new text in the same one. */
        private suspend fun nextScreen(): UssdScreen {
            val started = SystemClock.elapsedRealtime()
            val limit = minOf((if (finalSent) job.finalWaitSeconds else job.stepWaitSeconds) * 1000L, deadline - started)
            while (true) {
                // Counted from the last answer: the same screen drawn again doesn't start it over.
                val left = started + limit - SystemClock.elapsedRealtime()
                val screen = (if (left > 0) withTimeoutOrNull(left) { service.screens.receive() } else null)
                    ?: service.readScreen()?.takeIf { it.isNew() && (it.isDialog || !inCall()) }
                    ?: stop(stuck((SystemClock.elapsedRealtime() - started) / 1000))
                // A call coming in shows over it: not an answer.
                if (!screen.isDialog && inCall()) continue
                if (screen.isNew()) {
                    last = screen
                    return screen
                }
            }
        }

        private fun UssdScreen.isNew(): Boolean {
            val before = last ?: return true
            return windowId != before.windowId || text != before.text
        }

        private fun result(screen: UssdScreen): UssdResult {
            val text = screen.text
            val trx = TRX_ID.find(text)?.groupValues?.get(1)
            val balance = money(BALANCE, text)
            val fee = money(FEE, text)
            return when {
                FAIL_WORDS.containsMatchIn(text) -> failed(text, firstLine(text))
                SUCCESS_WORDS.containsMatchIn(text) -> UssdResult(UssdResult.SUCCESSFUL, text, null, trx, balance, fee)
                // Sent, but the wallet didn't say "successful": let the SMS / staff confirm.
                else -> UssdResult(UssdResult.WAITING, text, "No clear success on the USSD — waiting for the wallet SMS", trx, balance, fee)
            }
        }
    }

    private fun failed(response: String?, reason: String) = UssdResult(UssdResult.FAILED, response, reason)

    /** Turn the screen on for the dialog (the phone may be idle). */
    @Suppress("DEPRECATION")
    private fun wakeScreen(): PowerManager.WakeLock? = runCatching {
        context.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "telecom:ussd")
            .apply { acquire(10 * 60 * 1000L) }
    }.getOrNull()

    companion object {
        private const val CLEAR_MAX_MS = 12_000L
        private const val LATE_QUIET_MS = 4_000L   // no window for this long after a silent session
        private const val CALL_WAIT_S = 60
        private const val MAX_SCREENS = 25
        private const val MAX_ASKS = 6             // lists (or pages of one) staff are asked about in one job
        private const val MAX_PAGES = 12
        private const val ANSWER_GRACE_S = 5       // an answer given in the last second is still on its way
        private const val ASK_AGAIN_MS = 10_000L
        const val MAX_TRAIL = 30     // screens + replies kept for the server's timeline
        const val MAX_RETRIES = 1   // "retry" rule: a job goes back in the line once; then failed, staff check and Send again. Never after the PIN

        val USSD_ERROR = Regex("(?i)connection problem|invalid mmi|unknown application|ussd.{0,20}(error|fail|cancel)|network (busy|error|not available)|service (not available|unavailable)|try again later|no response")
        val FAIL_WORDS = Regex("(?i)unsuccessful|not successful|failed|failure|declined|insufficient|incorrect|wrong pin|invalid|rejected|ব্যর্থ")
        val SUCCESS_WORDS = Regex("(?i)success|completed|সফল")
        // Android's regex engine (ICU) needs the braces escaped.
        private val PIN_SLOT = Regex("""\{\{\s*PIN\s*\}\}""", RegexOption.IGNORE_CASE)
        private val TRX_ID = Regex("(?i)trx\\.?\\s*id\\s*[:\\-]?\\s*([A-Z0-9]{6,20})")
        private val BALANCE = Regex("(?i)balance[^0-9]{0,20}([0-9][0-9,]*(?:\\.[0-9]{1,2})?)")
        // "Fee Tk 5.00", "Charge: Tk 5" (same words the server's SMS reader uses).
        private val FEE = Regex("(?i)\\b(?:fee|charge)\\s*:?\\s*(?:tk|bdt|৳)?\\.?\\s*([0-9][0-9,]*(?:\\.[0-9]{1,2})?)")

        private fun money(pattern: Regex, text: String): Double? =
            pattern.find(text)?.groupValues?.get(1)?.replace(",", "")?.toDoubleOrNull()

        fun firstLine(text: String): String = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty().take(200)

        /** The number of the line with exactly this text ([before] = its number last time, preferred). */
        fun sameOption(screen: String, label: String, before: String): String? {
            fun plain(text: String) = text.trim().replace(Regex("\\s+"), " ").lowercase()
            val same = Regex("""(?m)^[ \t]*(\d{1,2})[ \t]*[.):-][ \t]*(\S.*)$""").findAll(screen)
                .filter { plain(it.groupValues[2]) == plain(label) }
                .map { it.groupValues[1] }.toList()
            return if (before in same) before else same.firstOrNull()
        }

        /** "3. Send Money" → "3" for the label "send money" (text or regex). */
        fun optionNumber(screen: String, label: String): String? {
            if (label.isBlank()) return null
            val wanted = UssdJob.regexOrNull("(?i)$label")
            return Regex("""(?m)^\s*(\d{1,2})\s*[.):-]\s*(.+)$""").findAll(screen)
                .firstOrNull { m -> wanted?.containsMatchIn(m.groupValues[2]) ?: m.groupValues[2].contains(label, true) }
                ?.groupValues?.get(1)
        }
    }
}
