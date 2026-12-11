package software.toolshub.telecomserverapp.sms

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.SmsManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import software.toolshub.telecomserverapp.sim.SimReader
import java.util.UUID
import kotlin.coroutines.resume

/** sms.send: send a text from a SIM slot and wait for the network's answer. */
object SmsSender {

    fun canSend(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED

    /** null when sent, else the reason it wasn't. */
    suspend fun send(context: Context, slot: Int, to: String, text: String): String? {
        if (!canSend(context)) return "SMS permission is off in the app"
        if (to.isBlank() || text.isBlank()) return "No number or text"
        val sim = SimReader.read(context).firstOrNull { it.slot == slot } ?: return "SIM $slot is not in this phone"

        val manager = runCatching {
            if (Build.VERSION.SDK_INT >= 31) {
                context.getSystemService(SmsManager::class.java).createForSubscriptionId(sim.subscriptionId)
            } else {
                @Suppress("DEPRECATION")
                SmsManager.getSmsManagerForSubscriptionId(sim.subscriptionId)
            }
        }.getOrNull() ?: return "This phone can't send SMS"

        val parts = manager.divideMessage(text)
        val action = "${context.packageName}.SMS_SENT.${UUID.randomUUID()}"

        return withTimeoutOrNull(90_000) {
            suspendCancellableCoroutine { cont ->
                var left = parts.size
                var error: String? = null
                var registered = true
                lateinit var receiver: BroadcastReceiver
                fun done(result: String?) {
                    if (registered) {
                        registered = false
                        runCatching { context.unregisterReceiver(receiver) }
                    }
                    if (cont.isActive) cont.resume(result)
                }
                receiver = object : BroadcastReceiver() {
                    override fun onReceive(c: Context, i: Intent) {
                        if (resultCode != Activity.RESULT_OK && error == null) error = errorText(resultCode)
                        if (--left <= 0) done(error)
                    }
                }
                ContextCompat.registerReceiver(context, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
                cont.invokeOnCancellation { done(null) }

                val sent = ArrayList(parts.indices.map { index ->
                    PendingIntent.getBroadcast(
                        context, index,
                        Intent(action).setPackage(context.packageName),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT,
                    )
                })
                try {
                    manager.sendMultipartTextMessage(to, null, parts, sent, null)
                } catch (e: Exception) {
                    done(e.message ?: "Android refused to send")
                }
            }
        } ?: "No answer from the phone network"
    }

    private fun errorText(code: Int): String = when (code) {
        SmsManager.RESULT_ERROR_GENERIC_FAILURE -> "Generic failure (balance / network)"
        SmsManager.RESULT_ERROR_RADIO_OFF -> "Radio off (airplane mode?)"
        SmsManager.RESULT_ERROR_NULL_PDU -> "Bad message"
        SmsManager.RESULT_ERROR_NO_SERVICE -> "No network service"
        SmsManager.RESULT_ERROR_LIMIT_EXCEEDED -> "Android's SMS limit reached"
        SmsManager.RESULT_ERROR_SHORT_CODE_NOT_ALLOWED -> "Short code not allowed"
        else -> "SMS error $code"
    }
}
