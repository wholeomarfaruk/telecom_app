package software.toolshub.telecomserverapp.ui

import kotlinx.serialization.json.JsonObject
import software.toolshub.telecomserverapp.util.arr
import software.toolshub.telecomserverapp.util.bool
import software.toolshub.telecomserverapp.util.int
import software.toolshub.telecomserverapp.util.obj
import software.toolshub.telecomserverapp.util.str

data class SimRow(
    val slot: Int,
    val registered: String?,
    val reported: String?,
    val matchLabel: String?,
    val usable: Boolean,
)

/** The phone as the server sees it (GET /phone/status, POST /phone/register). */
data class PhoneInfo(
    val id: Int,
    val nickname: String,
    val status: String,        // pending | approved | rejected | disabled
    val note: String?,
    val paused: Boolean,
    val pausedBy: String?,     // admin | phone
    val sims: List<SimRow>,
) {
    val approved: Boolean get() = status == "approved"

    companion object {
        /** null when the phone is not registered yet. */
        fun from(body: JsonObject): PhoneInfo? {
            val phone = body.obj("phone") ?: return null
            val sims = body.arr("sims").orEmpty().mapNotNull { it as? JsonObject }.map { sim ->
                SimRow(
                    slot = sim.int("slot") ?: 0,
                    registered = sim.str("registered_number"),
                    reported = sim.str("reported_number"),
                    matchLabel = sim.str("match_label"),
                    usable = sim.bool("usable") ?: false,
                )
            }
            return PhoneInfo(
                id = phone.int("id") ?: 0,
                nickname = phone.str("nickname").orEmpty(),
                status = phone.str("status") ?: "pending",
                note = phone.str("status_note"),
                paused = phone.bool("jobs_paused") ?: false,
                pausedBy = phone.str("jobs_paused_by"),
                sims = sims,
            )
        }
    }
}
