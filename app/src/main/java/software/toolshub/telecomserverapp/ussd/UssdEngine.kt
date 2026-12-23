package software.toolshub.telecomserverapp.ussd

import android.content.Context
import android.os.PowerManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Runs one USSD job: dial → for each screen check the issue rules, then the step's
 * "expect", type the step's value → read the result.
 *
 * The money rule: until the final step (the PIN) is sent, nothing has happened on the
 * wallet, so any problem is "failed" and staff may simply send again. After it, an
 * unclear end is "waiting": the server waits for the wallet's SMS or staff check.
 *
 * Never logs a typed value: the PIN goes only into the dialog.
 */
class UssdEngine(private val context: Context, private val log: (String) -> Unit) {

    private class Outcome(val result: UssdResult) : Exception()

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

        val session = Session(service, job, steps, finalIndex)
        val wake = wakeScreen()
        service.listening = true
        val result = try {
            withTimeout(job.timeoutSeconds * 1000L) { session.run() }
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
                // Leave no USSD session open on the phone.
                delay(300)
                if (service.readScreen() != null) service.closeDialog()
            }
            runCatching { wake?.release() }
        }
        // Every screen of the session goes to the server's timeline (the PIN never does).
        return if (session.trail.isEmpty()) result else result.copy(screens = session.trail.toList())
    }

    private inner class Session(
        val service: UssdAccessibilityService,
        val job: UssdJob,
        val steps: List<UssdStep>,
        val finalIndex: Int,
    ) {
        var finalSent = false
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

        private fun stop(result: UssdResult): Nothing = throw Outcome(result)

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
                val rule = job.rules.firstOrNull { it.match.containsMatchIn(screen.text) }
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
                        "ask_user" -> stop(unsure("Needs staff input: ${firstLine(screen.text)}", screen))
                        "reply" -> {
                            val secret = rule.value.orEmpty().contains("PIN", true)
                            send(renderValue(rule.value.orEmpty(), job.pin), screen, secret)
                            if (secret) finalSent = true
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
                }

                // 4. All steps sent: this screen is the result.
                if (i >= steps.size) stop(result(screen))

                // 5. The next step, typed into this screen.
                val step = steps[i]
                if (step.action != "reply") stop(unsure("Step ${i + 1} (${step.action}) can't run inside a USSD session", screen))
                if (!screen.hasInput) stop(unsure("The USSD menu ended early: ${firstLine(screen.text)}", screen))

                send(renderValue(step.value.orEmpty(), job.pin), screen, secret = step.value.orEmpty().contains("PIN", true))
                if (i >= finalIndex) finalSent = true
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
            if (finalIndex == 0) finalSent = true   // a one-shot code ("*247*…#") acts on dial
        }

        /** Type and press Send. Typed values are never logged (PIN). */
        private suspend fun send(value: String, screen: UssdScreen, secret: Boolean) {
            if (!service.type(value)) stop(unsure("Couldn't type into the USSD dialog", screen))
            delay(250)
            if (!service.pressSend()) stop(unsure("Couldn't press Send on the USSD dialog", screen))
            log(if (secret) "→ (PIN sent)" else "→ sent ${value.length} characters")
            note(if (secret) "→ (PIN)" else "→ $value")
        }

        /** The next dialog that is new: another window, or new text in the same one. */
        private suspend fun nextScreen(): UssdScreen {
            while (true) {
                val screen = withTimeoutOrNull(SCREEN_WAIT_MS) { service.screens.receive() }
                    ?: service.readScreen()?.takeIf { it.isNew() }
                    ?: stop(unsure("No USSD answer"))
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
        private const val SCREEN_WAIT_MS = 45_000L
        private const val MAX_SCREENS = 25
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
