package software.toolshub.telecomserverapp.agent

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import software.toolshub.telecomserverapp.util.parseObject
import software.toolshub.telecomserverapp.util.str

/**
 * A small Pusher-protocol client (Laravel Reverb or Pusher Channels) on an
 * OkHttp WebSocket. One instance = one connection; reconnecting makes a new one.
 */
class PusherSocket(
    private val http: OkHttpClient,
    private val url: String,
    private val listener: Listener,
) {
    interface Listener {
        /** Connected: now get the channel auth for this socket id and subscribe. */
        fun onConnected(socketId: String)
        fun onSubscribed(channel: String)
        /** The server refused the channel (bad / stale auth): reconnect with a new auth. */
        fun onSubscribeFailed(message: String)
        /** A server message on our channel; data is the Pusher "data" string. */
        fun onEvent(event: String, channel: String?, data: String)
        fun onError(message: String)
        fun onClosed(reason: String)
    }

    @Volatile
    private var ws: WebSocket? = null

    fun connect() {
        ws = http.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) = handle(text)

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                listener.onClosed("Closed ($code)")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                listener.onClosed(t.message ?: t.javaClass.simpleName)
            }
        })
    }

    fun subscribe(channel: String, auth: String): Boolean =
        send("pusher:subscribe", null, buildJsonObject {
            put("auth", auth)
            put("channel", channel)
        })

    /**
     * {"event": …, "channel": …, "data": {…}} — data as an object, as the server wants.
     * Our "app-…" events go out as "client-app-…": Pusher Channels only takes
     * client events with that prefix, and the server accepts both names.
     */
    fun send(event: String, channel: String?, data: JsonObject): Boolean {
        val frame = buildJsonObject {
            put("event", if (event.startsWith("app-")) "client-$event" else event)
            channel?.let { put("channel", it) }
            put("data", data)
        }
        return ws?.send(frame.toString()) ?: false
    }

    fun close() {
        ws?.close(1000, "bye")
        ws = null
    }

    /** Callbacks come on OkHttp's thread; the listener moves them where it needs them. */

    private fun handle(text: String) {
        val frame = parseObject(text) ?: return
        val event = frame.str("event") ?: return
        // Pusher sends "data" as a JSON string; be lenient if it is an object.
        val data = when (val element = frame["data"]) {
            null -> ""
            is JsonPrimitive -> element.contentOrNull ?: ""
            else -> element.toString()
        }

        when (event) {
            "pusher:connection_established" ->
                parseObject(data)?.str("socket_id")?.let(listener::onConnected)
            "pusher:ping" ->
                send("pusher:pong", null, JsonObject(emptyMap()))
            "pusher_internal:subscription_succeeded" ->
                listener.onSubscribed(frame.str("channel") ?: "")
            "pusher:subscription_error" ->
                listener.onSubscribeFailed(parseObject(data)?.str("error") ?: "Subscription refused")
            "pusher:error" ->
                listener.onError(parseObject(data)?.str("message") ?: data)
            else ->
                listener.onEvent(event, frame.str("channel"), data)
        }
    }
}
