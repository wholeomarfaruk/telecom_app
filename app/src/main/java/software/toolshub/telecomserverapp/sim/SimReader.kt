package software.toolshub.telecomserverapp.sim

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.SubscriptionManager
import androidx.core.content.ContextCompat

/** A SIM in the phone: slot 1, 2 …; the number when Android knows it (often it doesn't). */
data class SimSlot(
    val slot: Int,
    val subscriptionId: Int,
    val number: String?,
    val carrier: String?,
)

object SimReader {

    val permissions: Array<String> = arrayOf(
        Manifest.permission.READ_PHONE_STATE,
        Manifest.permission.READ_PHONE_NUMBERS,
    )

    fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED

    /** Active SIMs by slot. Empty without READ_PHONE_STATE. */
    @SuppressLint("MissingPermission", "HardwareIds")
    fun read(context: Context): List<SimSlot> {
        if (!hasPermission(context)) return emptyList()
        val manager = context.getSystemService(SubscriptionManager::class.java) ?: return emptyList()

        val subscriptions = try {
            manager.activeSubscriptionInfoList.orEmpty()
        } catch (e: SecurityException) {
            emptyList()
        }

        return subscriptions.map { info ->
            val number = try {
                if (Build.VERSION.SDK_INT >= 33) manager.getPhoneNumber(info.subscriptionId)
                else @Suppress("DEPRECATION") info.number
            } catch (e: SecurityException) {
                null
            }
            SimSlot(
                slot = info.simSlotIndex + 1,
                subscriptionId = info.subscriptionId,
                number = number?.takeIf { it.isNotBlank() },
                carrier = info.carrierName?.toString(),
            )
        }.sortedBy { it.slot }
    }
}
