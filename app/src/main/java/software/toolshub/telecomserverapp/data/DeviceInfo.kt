package software.toolshub.telecomserverapp.data

import android.os.Build
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import software.toolshub.telecomserverapp.BuildConfig

/** The "device" object sent with login and QR pairing. */
object DeviceInfo {
    fun json(store: Store): JsonObject = buildJsonObject {
        put("id", store.deviceId)
        put("secret", store.deviceSecret)
        put("brand", Build.BRAND.take(60))
        put("model", Build.MODEL.take(60))
        put("os_version", Build.VERSION.RELEASE.take(30))
        put("sdk", Build.VERSION.SDK_INT)
        put("app_version", BuildConfig.VERSION_NAME)
    }

    /** "realme RMX3511": a default nickname for the phone. */
    fun defaultNickname(): String = "${Build.BRAND} ${Build.MODEL}".trim().take(60)
}
