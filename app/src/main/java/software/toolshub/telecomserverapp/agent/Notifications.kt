package software.toolshub.telecomserverapp.agent

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import software.toolshub.telecomserverapp.R
import software.toolshub.telecomserverapp.ui.MainActivity

/** The always-on notification of the agent service ("Online · …"). */
object Notifications {

    const val AGENT_ID = 1
    private const val ALERT_ID = 2
    private const val CHANNEL = "agent"
    private const val ALERTS = "alerts"

    fun createChannel(context: Context) {
        val channel = NotificationChannel(CHANNEL, "Server connection", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Shows that this phone is connected to the server"
            setShowBadge(false)
        }
        val alerts = NotificationChannel(ALERTS, "Problems", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "When jobs can't run (USSD access off, permission missing …)"
        }
        context.getSystemService(NotificationManager::class.java).createNotificationChannels(listOf(channel, alerts))
    }

    /** A loud one: something stops jobs. Opens the app (its setup list). */
    fun alert(context: Context, text: String) {
        if (!allowed(context)) return
        val notification = NotificationCompat.Builder(context, ALERTS)
            .setSmallIcon(R.drawable.ic_stat_agent)
            .setContentTitle("Telecom Server needs attention")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(openApp(context))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        context.getSystemService(NotificationManager::class.java).notify(ALERT_ID, notification)
    }

    private fun allowed(context: Context): Boolean = Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun openApp(context: Context): PendingIntent = PendingIntent.getActivity(
        context, 0,
        Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    fun agent(context: Context, text: String): Notification {
        val open = openApp(context)
        return NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_agent)
            .setContentTitle("Telecom Server")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    fun update(context: Context, text: String) {
        if (allowed(context)) {
            context.getSystemService(NotificationManager::class.java).notify(AGENT_ID, agent(context, text))
        }
    }
}
