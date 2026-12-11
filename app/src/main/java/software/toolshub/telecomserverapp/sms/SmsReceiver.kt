package software.toolshub.telecomserverapp.sms

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import software.toolshub.telecomserverapp.TelecomApp
import software.toolshub.telecomserverapp.agent.AgentState
import software.toolshub.telecomserverapp.sim.SimReader
import kotlin.math.absoluteValue

/**
 * Every SMS the phone receives goes to the server (bKash / Nagad confirmations,
 * operator messages …). Works even when the app is closed: Android starts the app
 * for it. Saved first, then sent; what can't go now goes later (SmsOutbox).
 */
class SmsReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val store = TelecomApp.of(context).store
        if (!store.signedIn || !store.forwardSms) return

        val parts = runCatching { Telephony.Sms.Intents.getMessagesFromIntent(intent) }.getOrNull()
            ?.filterNotNull().orEmpty()
        if (parts.isEmpty()) return

        val slot = slotOf(context, intent)
        val to = slot?.let { s -> SimReader.read(context).firstOrNull { it.slot == s }?.number }

        // A long SMS arrives in parts: one message per sender.
        val messages: List<JsonObject> = parts.groupBy { it.originatingAddress.orEmpty() }.map { (from, pieces) ->
            val body = pieces.joinToString("") { it.messageBody.orEmpty() }
            val at = pieces.first().timestampMillis
            buildJsonObject {
                put("id", "sms-$at-${(from + body).hashCode().absoluteValue}")
                slot?.let { put("slot", it) }
                to?.let { put("to", it) }
                put("from", from)   // exactly as Android gives it: the server's fake-SMS guard compares it
                put("body", body)
                pieces.first().serviceCenterAddress?.let { put("smsc", it) }
                put("received_at", at)
            }
        }
        // The sender only, never the text (money, OTPs).
        messages.forEach { AgentState.log("SMS from ${it["from"].toString().trim('"')}") }

        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                SmsOutbox.add(context, messages)
                withTimeoutOrNull(8_000) { SmsOutbox.flush(context) }
            } finally {
                pending.finish()
            }
        }
    }

    /** SIM slot (1, 2 …) the SMS came in on. */
    private fun slotOf(context: Context, intent: Intent): Int? {
        val subId = intent.getIntExtra("android.telephony.extra.SUBSCRIPTION_INDEX", intent.getIntExtra("subscription", -1))
        if (subId >= 0) {
            SimReader.read(context).firstOrNull { it.subscriptionId == subId }?.let { return it.slot }
        }
        val index = intent.getIntExtra("android.telephony.extra.SLOT_INDEX", intent.getIntExtra("slot", -1))
        if (index >= 0) return index + 1
        return SimReader.read(context).singleOrNull()?.slot
    }
}
