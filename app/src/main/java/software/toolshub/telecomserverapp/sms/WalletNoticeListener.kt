package software.toolshub.telecomserverapp.sms

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import software.toolshub.telecomserverapp.TelecomApp
import software.toolshub.telecomserverapp.agent.AgentState
import kotlin.math.absoluteValue

/**
 * Something done on a wallet app (bKash, Nagad …) sends no SMS — only the app's
 * notification ("Send Money Tk 500 … successful"). This reads those notifications
 * and sends them to the server like an SMS, marked source "app" with the app's
 * package. Other apps' notifications are never read or sent.
 *
 * The server only takes a package the wallet lists (exact match), keeps it as that
 * wallet's SMS on the SIM with its account, and reads it with the same SMS rules.
 * Needs Settings → Notification access → Telecom Server.
 */
class WalletNoticeListener : NotificationListenerService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (!isWalletApp(sbn.packageName)) return
        val n = sbn.notification ?: return
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0 || sbn.isOngoing) return
        val store = TelecomApp.of(this).store
        if (!store.signedIn || !store.forwardSms) return

        val extras = n.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty().trim()
        val text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty().trim()
        if (text.isEmpty()) return
        // "Send Money" + "Tk 500 sent to 017…": keep the title when the text doesn't repeat it.
        val body = if (title.isNotEmpty() && !text.contains(title, ignoreCase = true)) "$title\n$text" else text

        val message = buildJsonObject {
            put("id", "app-${sbn.postTime}-${(sbn.packageName + body).hashCode().absoluteValue}")
            put("source", "app")
            put("package", sbn.packageName)
            put("from", sbn.packageName)
            put("body", body.take(5000))
            put("received_at", sbn.postTime)
        }
        AgentState.log("Wallet app notice: ${sbn.packageName}")   // never the text (money)

        scope.launch {
            SmsOutbox.add(this@WalletNoticeListener, listOf(message))
            withTimeoutOrNull(8_000) { SmsOutbox.flush(this@WalletNoticeListener) }
        }
    }

    companion object {
        /** Wallet apps (the server decides which count; this only keeps other apps out). */
        private val WALLET_WORDS = Regex("(?i)bkash|nagad|dbbl|rocket|upay|tap\\.|okwallet|mcash|surecash")

        fun isWalletApp(packageName: String): Boolean = WALLET_WORDS.containsMatchIn(packageName)

        fun isEnabled(context: Context): Boolean {
            val me = ComponentName(context, WalletNoticeListener::class.java).flattenToString()
            return Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
                ?.split(':')?.any { it == me } == true
        }
    }
}
