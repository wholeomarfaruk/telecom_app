package software.toolshub.telecomserverapp.agent

import kotlinx.coroutines.flow.MutableStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class SocketStatus(val label: String) {
    STOPPED("Stopped"),
    CONNECTING("Connecting…"),
    CONNECTED("Online"),
    OFFLINE("Offline"),
}

/** What the agent service is doing, for the screen and the notification. */
object AgentState {
    val socket = MutableStateFlow(SocketStatus.STOPPED)
    val socketNote = MutableStateFlow<String?>(null)
    val paused = MutableStateFlow(false)
    val log = MutableStateFlow<List<String>>(emptyList())

    /** The USSD job running now ("bkash · send_money · TX…"), and how many wait behind it. */
    val job = MutableStateFlow<String?>(null)
    val queued = MutableStateFlow(0)

    /** The answer of the last "Test USSD" from the app's screen. */
    val testResult = MutableStateFlow<String?>(null)

    /** Set when the server signed this phone out (token deleted, device revoked …). */
    val signedOut = MutableStateFlow<String?>(null)

    private val time = SimpleDateFormat("HH:mm:ss", Locale.US)

    fun setSocket(status: SocketStatus, note: String? = null) {
        socket.value = status
        socketNote.value = note
    }

    /** Last 50 lines, newest first. Never put a PIN or token here. Any thread. */
    @Synchronized
    fun log(line: String) {
        log.value = (listOf("${time.format(Date())}  $line") + log.value).take(50)
    }
}
