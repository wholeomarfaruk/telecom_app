package software.toolshub.telecomserverapp.data

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.security.SecureRandom
import java.util.UUID

/**
 * Settings kept on the phone, encrypted with the Android Keystore:
 *  - the device identity (id + secret), made once per install; the server knows
 *    this install by them, so they are never shown or logged;
 *  - the server address (from the QR or typed) and the API token.
 */
class Store(context: Context) {

    private val prefs: SharedPreferences = open(context)

    /**
     * Random UUID, made once. Sent with every sign-in. Read here, at start, so two
     * threads can never each make a different one.
     */
    val deviceId: String = prefs.getString(K_DEVICE_ID, null)
        ?: UUID.randomUUID().toString().also { prefs.edit().putString(K_DEVICE_ID, it).commit() }

    /** 48 random characters, made once. Proves it is the same install. */
    val deviceSecret: String = prefs.getString(K_DEVICE_SECRET, null)
        ?: randomSecret().also { prefs.edit().putString(K_DEVICE_SECRET, it).commit() }

    /** e.g. http://192.168.0.104:8000 (the API is at {server}/api). */
    var server: String?
        get() = prefs.getString(K_SERVER, null)
        set(value) = prefs.edit().putString(K_SERVER, value?.trim()?.trimEnd('/')).apply()

    var token: String?
        get() = prefs.getString(K_TOKEN, null)
        set(value) = prefs.edit().putString(K_TOKEN, value).apply()

    var userName: String?
        get() = prefs.getString(K_USER, null)
        set(value) = prefs.edit().putString(K_USER, value).apply()

    /** Send every received SMS to the server (on by default; the admin's own phone may turn it off). */
    var forwardSms: Boolean
        get() = prefs.getBoolean(K_FORWARD_SMS, true)
        set(value) = prefs.edit().putBoolean(K_FORWARD_SMS, value).apply()

    val signedIn: Boolean
        get() = token != null && server != null

    /** Forget the sign-in; the device identity and server stay. */
    fun signOut() {
        prefs.edit().remove(K_TOKEN).remove(K_USER).apply()
    }

    private fun randomSecret(): String {
        val bytes = ByteArray(36).also { SecureRandom().nextBytes(it) }
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)   // 48 chars
    }

    private companion object {
        const val FILE = "telecom_secure"
        const val K_DEVICE_ID = "device_id"
        const val K_DEVICE_SECRET = "device_secret"
        const val K_SERVER = "server"
        const val K_TOKEN = "token"
        const val K_USER = "user_name"
        const val K_FORWARD_SMS = "forward_sms"

        fun open(context: Context): SharedPreferences = try {
            create(context)
        } catch (e: Exception) {
            // Keystore key lost (rare, e.g. after a restore): start over; the admin approves this install again.
            context.deleteSharedPreferences(FILE)
            create(context)
        }

        fun create(context: Context): SharedPreferences {
            val key = MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
            return EncryptedSharedPreferences.create(
                context,
                FILE,
                key,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        }
    }
}
