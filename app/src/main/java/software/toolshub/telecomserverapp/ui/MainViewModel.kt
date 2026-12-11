package software.toolshub.telecomserverapp.ui

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import software.toolshub.telecomserverapp.TelecomApp
import software.toolshub.telecomserverapp.agent.AgentService
import software.toolshub.telecomserverapp.agent.AgentState
import software.toolshub.telecomserverapp.data.DeviceInfo
import software.toolshub.telecomserverapp.net.ApiResult
import software.toolshub.telecomserverapp.setup.Check
import software.toolshub.telecomserverapp.setup.Readiness
import software.toolshub.telecomserverapp.sim.SimReader
import software.toolshub.telecomserverapp.sim.SimSlot
import software.toolshub.telecomserverapp.util.bool
import software.toolshub.telecomserverapp.util.int
import software.toolshub.telecomserverapp.util.obj
import software.toolshub.telecomserverapp.util.parseObject
import software.toolshub.telecomserverapp.util.str

sealed interface Screen {
    data object Loading : Screen
    data object SignIn : Screen
    data class Waiting(val title: String, val detail: String, val retry: (() -> Unit)? = null) : Screen
    data object Register : Screen
    data object PhonePending : Screen
    data object Home : Screen
}

/**
 * Sign in (QR or email) → register the phone (name + SIM numbers) → wait for the
 * admin → home (the agent service keeps the server connection).
 */
class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val app = TelecomApp.of(application)
    private val store get() = app.store
    private val api get() = app.api

    var screen by mutableStateOf<Screen>(Screen.Loading)
        private set
    var message by mutableStateOf<String?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var phone by mutableStateOf<PhoneInfo?>(null)
        private set
    var sims by mutableStateOf<List<SimSlot>>(emptyList())
        private set

    /** What the phone still has to allow (USSD access, permissions …); re-read on every resume. */
    var checks by mutableStateOf<List<Check>>(emptyList())
        private set
    var forwardSms by mutableStateOf(true)
        private set

    val userName: String? get() = store.userName
    val server: String? get() = store.server

    /** Pairing / approval polling; one at a time. */
    private var waitJob: Job? = null

    init {
        forwardSms = store.forwardSms
        refreshChecks()
        if (store.signedIn) refresh() else screen = Screen.SignIn

        viewModelScope.launch {
            AgentState.signedOut.collect { reason ->
                if (reason != null) {
                    AgentState.signedOut.value = null
                    toSignIn(reason)
                }
            }
        }
    }

    // ── Sign in ───────────────────────────────────────────────────────

    /** The QR from Admin → Phones → Pair phone: {"type":"telecom-pair","server":…,"code":…}. */
    fun onQrScanned(contents: String) {
        val qr = parseObject(contents)
        val server = qr?.str("server")
        val code = qr?.str("code")
        if (qr?.str("type") != "telecom-pair" || server.isNullOrBlank() || code.isNullOrBlank()) {
            message = "This is not a pairing QR. Open Admin → Phones → Pair phone (QR)."
            return
        }
        store.server = server
        pair(server, code)
    }

    private fun pair(server: String, code: String) {
        waitJob?.cancel()
        message = null
        waitJob = viewModelScope.launch {
            while (isActive) {
                when (val r = api.pair(server, code)) {
                    is ApiResult.Ok -> {
                        if (r.status != 202) {
                            signedIn(r.body)
                            return@launch
                        }
                        screen = Screen.Waiting(
                            "Waiting for the admin",
                            "Approve \"${DeviceInfo.defaultNickname()}\" on Admin → Phones. This screen moves on by itself.",
                        )
                        delay((r.body.int("retry_after") ?: 3).coerceIn(2, 30) * 1000L)
                    }
                    is ApiResult.Fail -> {
                        if (r.code != "network") {
                            toSignIn(r.message, keepServer = true)
                            return@launch
                        }
                        screen = Screen.Waiting("Can't reach the server", r.message)
                        delay(5_000)
                    }
                }
            }
        }
    }

    fun login(serverInput: String, email: String, password: String) {
        val server = normalizeServer(serverInput)
        if (server == null) {
            message = "Enter the server address, e.g. http://192.168.0.104:8000"
            return
        }
        store.server = server
        waitJob?.cancel()
        waitJob = viewModelScope.launch {
            message = null
            while (isActive) {
                busy = true
                val r = api.login(server, email.trim(), password)
                busy = false
                when {
                    r is ApiResult.Ok -> {
                        signedIn(r.body)
                        return@launch
                    }
                    r is ApiResult.Fail && r.code == "device_pending" -> {
                        // A new install: the admin approves it on Devices → Access Requests.
                        // Asks again every 15 s while this screen is open.
                        screen = Screen.Waiting("Waiting for the admin", r.message, retry = { login(serverInput, email, password) })
                        delay(15_000)
                    }
                    else -> {
                        message = (r as ApiResult.Fail).message
                        screen = Screen.SignIn
                        return@launch
                    }
                }
            }
        }
    }

    private fun signedIn(body: JsonObject) {
        val token = body.str("token")
        if (token == null) {
            toSignIn("The server sent no token", keepServer = true)
            return
        }
        store.token = token
        store.userName = body.obj("user")?.str("name")
        refresh()
    }

    fun cancelWaiting() {
        waitJob?.cancel()
        screen = Screen.SignIn
    }

    // ── Phone ─────────────────────────────────────────────────────────

    fun refresh() {
        waitJob?.cancel()
        viewModelScope.launch {
            busy = true
            val r = api.status()
            busy = false
            when (r) {
                is ApiResult.Ok -> applyStatus(r.body)
                is ApiResult.Fail -> when {
                    r.signedOut -> toSignIn(r.message, keepServer = true)
                    screen == Screen.Loading || screen is Screen.Waiting ->
                        screen = Screen.Waiting("Can't reach the server", r.message, retry = ::refresh)
                    screen == Screen.PhonePending -> {
                        message = r.message
                        checkAgainLater()   // keep waiting for the approval
                    }
                    else -> message = r.message
                }
            }
        }
    }

    private fun applyStatus(body: JsonObject) {
        val info = PhoneInfo.from(body)
        phone = info
        message = null
        when {
            info == null -> {
                screen = Screen.Register
                loadSims()
            }
            info.approved -> {
                refreshChecks()
                AgentState.paused.value = info.paused
                screen = Screen.Home
                AgentService.start(getApplication())
            }
            else -> {
                screen = Screen.PhonePending
                checkAgainLater()
            }
        }
    }

    private fun checkAgainLater() {
        waitJob?.cancel()
        waitJob = viewModelScope.launch {
            delay(10_000)
            refresh()
        }
    }

    /** The app is on screen again: make sure the agent service runs (Android may have refused it in the background). */
    fun onResume() {
        refreshChecks()
        if (screen == Screen.Home && store.signedIn) AgentService.start(getApplication())
    }

    fun refreshChecks() {
        checks = Readiness.checks(getApplication())
    }

    fun changeForwardSms(on: Boolean) {
        store.forwardSms = on
        forwardSms = on
    }

    /** Dial [code] on SIM [slot] through the job line and show the first answer. */
    fun testUssd(code: String, slot: Int) {
        val clean = code.trim()
        if (!Regex("^[*#][0-9*#]{1,30}#$").matches(clean)) {
            message = "Type a USSD code like *247# or *566#"
            return
        }
        message = null
        AgentService.test(getApplication(), clean, slot)
    }

    fun loadSims() {
        sims = SimReader.read(getApplication())
    }

    fun register(nickname: String, numbers: Map<Int, String>) {
        viewModelScope.launch {
            busy = true
            message = null
            val r = api.register(nickname.trim().ifEmpty { DeviceInfo.defaultNickname() }, sims, numbers)
            busy = false
            when (r) {
                is ApiResult.Ok -> applyStatus(r.body)
                is ApiResult.Fail -> if (r.signedOut) toSignIn(r.message, keepServer = true) else message = r.message
            }
        }
    }

    /** "Pause jobs": the server sends this phone no new jobs. */
    fun setPaused(paused: Boolean) {
        viewModelScope.launch {
            when (val r = api.pause(paused)) {
                is ApiResult.Ok -> {
                    AgentState.paused.value = r.body.bool("jobs_paused") ?: paused
                    AgentState.log(if (paused) "Jobs paused from this phone" else "Jobs resumed from this phone")
                }
                is ApiResult.Fail -> message = r.message
            }
        }
    }

    fun reconnect() {
        AgentService.reconnect(getApplication())
    }

    fun logout() {
        viewModelScope.launch {
            AgentService.stop(getApplication())
            api.logout()
            toSignIn(null, keepServer = true)
        }
    }

    private fun toSignIn(reason: String?, keepServer: Boolean = true) {
        waitJob?.cancel()
        AgentService.stop(getApplication())
        store.signOut()
        if (!keepServer) store.server = null
        phone = null
        message = reason
        screen = Screen.SignIn
    }

    private fun normalizeServer(input: String): String? {
        val value = input.trim().trimEnd('/')
        if (value.isEmpty() || value == "http:" || value == "https:" || value == "http://" || value == "https://") return null
        return if (value.startsWith("http://") || value.startsWith("https://")) value else "http://$value"
    }
}
