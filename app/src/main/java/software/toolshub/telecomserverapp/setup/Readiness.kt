package software.toolshub.telecomserverapp.setup

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import software.toolshub.telecomserverapp.ussd.UssdAccessibilityService

/** One thing the phone must allow for jobs / SMS, and whether it does. */
data class Check(
    val key: Key,
    val title: String,
    val detail: String,
    val ok: Boolean,
    /** Required: without it USSD jobs fail. Otherwise recommended. */
    val required: Boolean,
)

enum class Key { USSD_ACCESS, PHONE, SMS, WALLET_NOTICES, NOTIFICATIONS, BATTERY, SCREEN_LOCK }

/**
 * What a service phone needs, in the order to fix it:
 *  - USSD access (Accessibility): reads and answers the USSD dialogs;
 *  - Phone: dial *247# from the right SIM, see the SIM slots;
 *  - SMS: forward received SMS, send SMS for the server;
 *  - notifications, battery (stay connected), no screen lock (dialogs over the lock screen).
 */
object Readiness {

    val PHONE_PERMISSIONS = arrayOf(
        Manifest.permission.CALL_PHONE,
        Manifest.permission.READ_PHONE_STATE,
        Manifest.permission.READ_PHONE_NUMBERS,
    )
    val SMS_PERMISSIONS = arrayOf(Manifest.permission.RECEIVE_SMS, Manifest.permission.SEND_SMS)

    fun checks(context: Context): List<Check> = buildList {
        add(Check(
            Key.USSD_ACCESS, "USSD access",
            "Lets the app read the USSD menu and type the answers. Settings → Accessibility → Telecom Server → On.",
            UssdAccessibilityService.isEnabled(context), required = true,
        ))
        add(Check(
            Key.PHONE, "Phone calls & SIMs",
            "Dials the USSD code from the right SIM.",
            PHONE_PERMISSIONS.take(2).all { granted(context, it) }, required = true,
        ))
        add(Check(
            Key.SMS, "SMS",
            "Sends the wallet's SMS to the server (it confirms payments) and sends SMS for the shop.",
            SMS_PERMISSIONS.all { granted(context, it) }, required = false,
        ))
        add(Check(
            Key.WALLET_NOTICES, "Wallet app notifications",
            "Things done on the bKash / Nagad app send no SMS. This reads only the wallet apps' notifications and sends them to the server. Settings → Notification access → Telecom Server.",
            software.toolshub.telecomserverapp.sms.WalletNoticeListener.isEnabled(context), required = false,
        ))
        if (Build.VERSION.SDK_INT >= 33) {
            add(Check(
                Key.NOTIFICATIONS, "Notifications",
                "Shows that the phone is online and warns when something is off.",
                granted(context, Manifest.permission.POST_NOTIFICATIONS), required = false,
            ))
        }
        add(Check(
            Key.BATTERY, "No battery limit",
            "Keeps the server connection open when the screen is off.",
            context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) == true,
            required = false,
        ))
        add(Check(
            Key.SCREEN_LOCK, "Screen lock: None or Swipe",
            "With a PIN / pattern lock the USSD menu may stay hidden behind the lock screen.",
            context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure != true,
            required = false,
        ))
    }

    fun granted(context: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    // ── Where to fix each one ─────────────────────────────────────────

    fun accessibilitySettings() = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)

    /** App info: permissions, and on Android 13+ "⋮ → Allow restricted settings" for an APK not from Play. */
    fun appInfo(context: Context) =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))

    @android.annotation.SuppressLint("BatteryLife")
    fun batterySettings(context: Context) =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.fromParts("package", context.packageName, null))

    fun securitySettings() = Intent(Settings.ACTION_SECURITY_SETTINGS)

    fun notificationAccessSettings() = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
}
