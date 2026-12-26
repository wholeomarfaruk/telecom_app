package software.toolshub.telecomserverapp.agent

import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import software.toolshub.telecomserverapp.TelecomApp
import software.toolshub.telecomserverapp.net.ApiResult
import software.toolshub.telecomserverapp.sms.SmsOutbox
import software.toolshub.telecomserverapp.share.ProofOutbox
import software.toolshub.telecomserverapp.sms.SmsSender
import software.toolshub.telecomserverapp.ussd.UssdJob
import software.toolshub.telecomserverapp.util.bool
import software.toolshub.telecomserverapp.util.int
import software.toolshub.telecomserverapp.util.obj
import software.toolshub.telecomserverapp.util.parseObject
import software.toolshub.telecomserverapp.util.str

/**
 * The phone's line to the server, kept open in the background (foreground service):
 *
 *  GET /phone/status → socket url + channel → connect → POST broadcasting/auth →
 *  subscribe private-phone.{id} → answer every message with app-received.
 *
 * Reconnects with backoff (1 s … 30 s), a new auth each time (the socket id changes).
 * Heartbeat every minute. USSD jobs go to the [JobLine] (one at a time); sms.send
 * goes out through [SmsSender]; received SMS wait in [SmsOutbox] until sent.
 */
class AgentService : LifecycleService() {

    private val app by lazy { TelecomApp.of(this) }

    private var socket: PusherSocket? = null
    private var channel: String? = null
    private var authUrl: String? = null
    private var reconnectJob: Job? = null
    private var backoffSeconds = 1L

    /** Bumped on every connect: callbacks from an older socket are ignored. */
    private var generation = 0

    private lateinit var jobs: JobLine

    /** app-sms-status has no HTTP route: kept until the socket is back. */
    private val smsStatuses = mutableListOf<JsonObject>()

    override fun onCreate() {
        super.onCreate()
        startInForeground()

        lifecycleScope.launch {
            combine(AgentState.socket, AgentState.paused) { status, paused ->
                status.label + if (paused) " · jobs paused" else ""
            }.collect { Notifications.update(this@AgentService, it) }
        }
        jobs = JobLine(
            context = this,
            scope = lifecycleScope,
            api = app.api,
            sendStatus = { status -> sendEvent("app-job-status", status) { app.api.jobStatus(status) } },
            askStaff = { question -> sendEvent("app-need-input", question) { app.api.jobInput(question) } },
            alert = { Notifications.alert(this, it) },
        ).also { it.start() }

        lifecycleScope.launch {
            while (isActive) {
                heartbeat()
                SmsOutbox.flush(this@AgentService)
                ProofOutbox.flush(this@AgentService)   // shared receipts that waited for the server
                delay(60_000)
            }
        }
        // SMS that couldn't go: again every 15 s, not only with the heartbeat.
        lifecycleScope.launch {
            SmsOutbox.refresh(this@AgentService)
            while (isActive) {
                delay(15_000)
                if (SmsOutbox.waiting.value > 0) SmsOutbox.flush(this@AgentService)
            }
        }
        connect()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        // Every startForegroundService() needs a startForeground(), even when already running.
        startInForeground()
        when (intent?.action) {
            ACTION_STOP -> stopSelf()
            ACTION_RECONNECT -> {
                backoffSeconds = 1
                connect()
            }
            ACTION_TEST -> intent?.getStringExtra(EXTRA_CODE)?.let { code ->
                jobs.test(code, intent?.getIntExtra(EXTRA_SLOT, 1) ?: 1)
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        generation++
        reconnectJob?.cancel()
        socket?.close()
        socket = null
        AgentState.setSocket(SocketStatus.STOPPED)
        super.onDestroy()
    }

    private fun startInForeground() {
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        val text = AgentState.socket.value.takeIf { it != SocketStatus.STOPPED }?.label ?: "Connecting…"
        ServiceCompat.startForeground(this, Notifications.AGENT_ID, Notifications.agent(this, text), type)
    }

    // ── Connect ───────────────────────────────────────────────────────

    private fun connect() {
        val gen = ++generation
        reconnectJob?.cancel()
        socket?.close()
        socket = null
        AgentState.setSocket(SocketStatus.CONNECTING)

        lifecycleScope.launch {
            val r = app.api.status()
            if (gen != generation) return@launch   // a newer connect() took over meanwhile
            when (r) {
                is ApiResult.Ok -> {
                    AgentState.paused.value = r.body.obj("phone")?.bool("jobs_paused") ?: false
                    val info = r.body.obj("socket")
                    val url = info?.str("url")
                    val ch = info?.str("channel")
                    val auth = info?.str("auth_url")
                    if (url == null || ch == null || auth == null) {
                        AgentState.setSocket(SocketStatus.OFFLINE, "Phone not approved yet")
                        retryLater(gen, 30)
                        return@launch
                    }
                    channel = ch
                    authUrl = auth
                    AgentState.log("Connecting to $url".substringBefore("/app/") + " …")
                    socket = PusherSocket(app.api.http, url, Listener(gen)).also { it.connect() }
                }
                is ApiResult.Fail -> {
                    if (r.signedOut) return@launch signOut(r.message)
                    AgentState.setSocket(SocketStatus.OFFLINE, r.message)
                    retryLater(gen)
                }
            }
        }
    }

    private fun retryLater(gen: Int, seconds: Long = backoffSeconds) {
        if (gen != generation) return
        reconnectJob?.cancel()
        reconnectJob = lifecycleScope.launch {
            delay(seconds * 1000)
            if (gen == generation) connect()
        }
        backoffSeconds = (backoffSeconds * 2).coerceAtMost(30)
    }

    /**
     * Give up on this socket and connect again later. The generation moves on
     * first, so the old socket's own "closed" callback can't schedule a second,
     * sooner retry.
     */
    private fun dropAndRetry(gen: Int, note: String, seconds: Long = backoffSeconds) {
        if (gen != generation) return
        val next = ++generation
        socket?.close()
        socket = null
        AgentState.setSocket(SocketStatus.OFFLINE, note)
        AgentState.log("Offline: $note")
        retryLater(next, seconds)
    }

    private inner class Listener(private val gen: Int) : PusherSocket.Listener {

        override fun onConnected(socketId: String) {
            lifecycleScope.launch {
                if (gen != generation) return@launch
                val ch = channel ?: return@launch
                val url = authUrl ?: return@launch
                val r = app.api.socketAuth(url, socketId, ch)
                if (gen != generation) return@launch
                when (r) {
                    is ApiResult.Ok -> {
                        val auth = r.body.str("auth")
                        if (auth == null || socket?.subscribe(ch, auth) != true) {
                            dropAndRetry(gen, "Channel auth failed")
                            return@launch
                        }
                        // No answer to the subscribe: don't sit on "Connecting…" forever.
                        delay(SUBSCRIBE_TIMEOUT_MS)
                        if (gen == generation && AgentState.socket.value != SocketStatus.CONNECTED) {
                            dropAndRetry(gen, "The server did not confirm the channel")
                        }
                    }
                    is ApiResult.Fail -> {
                        if (r.signedOut) return@launch signOut(r.message)
                        // phone_pending / phone_disabled …: not allowed on the channel now.
                        dropAndRetry(gen, r.message, 30)
                    }
                }
            }
        }

        override fun onSubscribed(channel: String) {
            lifecycleScope.launch {
                if (gen != generation) return@launch
                backoffSeconds = 1
                AgentState.setSocket(SocketStatus.CONNECTED)
                AgentState.log("Online on $channel")
                // Whatever waited for the line: job results, SMS statuses, received SMS.
                jobs.onOnline()
                smsStatuses.toList().forEach { status ->
                    if (socket?.send("app-sms-status", this@AgentService.channel, status) == true) smsStatuses.remove(status)
                }
                SmsOutbox.flush(this@AgentService)
            }
        }

        override fun onSubscribeFailed(message: String) {
            lifecycleScope.launch { dropAndRetry(gen, "Channel refused: $message", 30) }
        }

        override fun onEvent(event: String, channel: String?, data: String) {
            lifecycleScope.launch {
                if (gen != generation) return@launch
                val message = parseObject(data) ?: return@launch
                val msgId = message.str("msg_id") ?: return@launch
                handleMessage(message.str("type") ?: event, msgId, message.obj("data") ?: JsonObject(emptyMap()))
            }
        }

        override fun onError(message: String) {
            lifecycleScope.launch {
                if (gen != generation) return@launch
                AgentState.log("Server: $message")
                // An error before the channel is ours (e.g. 4009 unauthorized): start over.
                if (AgentState.socket.value != SocketStatus.CONNECTED) dropAndRetry(gen, message, 30)
            }
        }

        override fun onClosed(reason: String) {
            lifecycleScope.launch {
                if (gen != generation) return@launch
                AgentState.setSocket(SocketStatus.OFFLINE, reason)
                AgentState.log("Disconnected: $reason")
                retryLater(gen)
            }
        }
    }

    // ── Messages ──────────────────────────────────────────────────────

    /** Every message is answered with app-received first; then by type. */
    private fun handleMessage(type: String, msgId: String, data: JsonObject) {
        sendEvent("app-received", buildJsonObject { put("msg_id", msgId) }) { app.api.received(msgId) }
        AgentState.log("← $type")   // never the data: a job carries the wallet PIN

        when (type) {
            "ping" -> Unit

            "phone.pause" -> {
                val paused = data.bool("paused") ?: false
                AgentState.paused.value = paused
                AgentState.log(if (paused) "Jobs paused by ${data.str("by") ?: "admin"}" else "Jobs resumed by ${data.str("by") ?: "admin"}")
            }

            // Into the line; a re-sent msg_id is acked above but never run twice.
            "job.assign" -> {
                val job = UssdJob.from(msgId, data)
                if (job == null) {
                    val result = buildJsonObject {
                        put("msg_id", msgId)
                        put("status", "failed")
                        put("reason", "The job had no SIM slot or USSD steps")
                    }
                    sendEvent("app-job-result", result) { app.api.jobResult(result) }
                } else if (!jobs.enqueue(job)) {
                    AgentState.log("Job sent again by the server: already taken, not run twice")
                }
            }

            "job.status" -> data.str("job_msg_id")?.let { job ->
                val state = jobs.statusOf(job)
                sendEvent("app-job-status", state) { app.api.jobStatus(state) }
            }

            // Staff chose an option of the list the USSD waits at.
            "job.input" -> {
                val taken = jobs.answer(data.str("job_msg_id").orEmpty(), data.str("input_id").orEmpty(), data.str("value"))
                AgentState.log(if (taken) "Staff answered the list" else "Staff's answer came, but nothing waits for it")
            }

            "sms.send" -> if (jobs.firstTime(msgId)) sendSms(msgId, data)

            else -> AgentState.log("Unknown message type: $type")
        }
    }

    private fun sendSms(msgId: String, data: JsonObject) {
        lifecycleScope.launch {
            val slot = data.int("slot") ?: 1
            val error = SmsSender.send(this@AgentService, slot, data.str("to").orEmpty(), data.str("text").orEmpty())
            AgentState.log(if (error == null) "SMS sent from SIM $slot" else "SMS not sent: $error")
            val status = buildJsonObject {
                put("msg_id", msgId)
                put("status", if (error == null) "sent" else "failed")
                error?.let { put("error", it.take(250)) }
            }
            if (socket?.send("app-sms-status", channel, status) != true) smsStatuses.add(status)
        }
    }

    /** Over the socket; when it can't take the frame, the same thing over HTTP. */
    private fun sendEvent(event: String, data: JsonObject, httpFallback: (suspend () -> ApiResult)? = null) {
        val sent = socket?.send(event, channel, data) == true
        if (!sent && httpFallback != null) {
            lifecycleScope.launch {
                val r = httpFallback()
                if (r is ApiResult.Fail) AgentState.log("$event not delivered: ${r.message}")
            }
        }
    }

    // ── Heartbeat ─────────────────────────────────────────────────────

    private suspend fun heartbeat() {
        val battery = getSystemService(BatteryManager::class.java)
        val level = battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 }
        val r = app.api.heartbeat(level, battery?.isCharging, networkType())
        if (r is ApiResult.Fail && r.signedOut) signOut(r.message)
    }

    private fun networkType(): String {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return "unknown"
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return "none"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "other"
        }
    }

    private fun signOut(message: String) {
        app.store.signOut()
        AgentState.signedOut.value = message
        AgentState.log("Signed out: $message")
        stopSelf()
    }

    companion object {
        const val ACTION_STOP = "stop"
        const val ACTION_RECONNECT = "reconnect"
        const val ACTION_TEST = "test"
        private const val EXTRA_CODE = "code"
        private const val EXTRA_SLOT = "slot"
        private const val SUBSCRIBE_TIMEOUT_MS = 20_000L

        fun start(context: Context) = launch(context, null)

        fun reconnect(context: Context) = launch(context, ACTION_RECONNECT)

        /** Dial [code] on SIM [slot] in the job line and show the answer (AgentState.testResult). */
        fun test(context: Context, code: String, slot: Int) = launch(context, ACTION_TEST) {
            putExtra(EXTRA_CODE, code)
            putExtra(EXTRA_SLOT, slot)
        }

        /**
         * Android 12+ refuses to start a foreground service while the app is in the
         * background (e.g. the approval arrived while the screen was off). The screen
         * starts it again when the app comes back (MainViewModel.onResume).
         */
        private fun launch(context: Context, action: String?, extras: Intent.() -> Unit = {}): Boolean = try {
            ContextCompat.startForegroundService(context, Intent(context, AgentService::class.java).setAction(action).apply(extras))
            true
        } catch (e: IllegalStateException) {
            AgentState.log("Can't start in the background; open the app")
            false
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, AgentService::class.java))
        }
    }
}
