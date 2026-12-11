package software.toolshub.telecomserverapp.ussd

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import software.toolshub.telecomserverapp.sim.SimReader

/** Dials a USSD code from a chosen SIM slot, without the "Call with which SIM?" question. */
object SimDialer {

    fun canCall(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED

    /** Throws [DialError] with a reason staff can read. */
    @SuppressLint("MissingPermission")
    fun dial(context: Context, code: String, slot: Int) {
        if (!canCall(context)) throw DialError("Phone call permission is off in the app")
        if (!SimReader.hasPermission(context)) throw DialError("Phone (SIM) permission is off in the app")
        val sim = SimReader.read(context).firstOrNull { it.slot == slot }
            ?: throw DialError("SIM $slot is not in this phone")

        val telecom = context.getSystemService(TelecomManager::class.java) ?: throw DialError("This phone can't dial")
        val handle = accountFor(context, telecom, sim.subscriptionId)
        val sims = SimReader.read(context).size
        if (handle == null && sims > 1) throw DialError("Can't pick SIM $slot for the call on this phone")

        val extras = Bundle().apply {
            handle?.let { putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, it) }
            // Brand dialers that read their own extras for the SIM (0-based slot).
            SLOT_EXTRAS.forEach { putInt(it, slot - 1) }
        }
        try {
            // Uri.fromParts encodes '#' correctly ("*247#").
            telecom.placeCall(Uri.fromParts("tel", code, null), extras)
        } catch (e: SecurityException) {
            throw DialError("Android refused the call: ${e.message ?: "permission"}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun accountFor(context: Context, telecom: TelecomManager, subscriptionId: Int): PhoneAccountHandle? {
        val accounts = try {
            telecom.callCapablePhoneAccounts.orEmpty()
        } catch (e: SecurityException) {
            emptyList()
        }
        if (accounts.isEmpty()) return null

        if (Build.VERSION.SDK_INT >= 30) {
            val tm = context.getSystemService(TelephonyManager::class.java)
            accounts.firstOrNull { runCatching { tm?.getSubscriptionId(it) }.getOrNull() == subscriptionId }?.let { return it }
        }
        // Older Android: the account id is the subscription id or the SIM's ICCID.
        val iccId = runCatching {
            context.getSystemService(SubscriptionManager::class.java)?.getActiveSubscriptionInfo(subscriptionId)?.iccId
        }.getOrNull()
        return accounts.firstOrNull { it.id == subscriptionId.toString() }
            ?: iccId?.takeIf { it.isNotBlank() }?.let { icc -> accounts.firstOrNull { it.id.startsWith(icc) || icc.startsWith(it.id) } }
            ?: accounts.singleOrNull()
    }

    private val SLOT_EXTRAS = listOf(
        "com.android.phone.extra.slot", "slot", "simSlot", "sim_slot", "slotId", "slot_id",
        "simId", "simnum", "phone", "subscription", "Subscription", "extra_asus_dial_use_dualsim",
    )
}

class DialError(message: String) : Exception(message)
