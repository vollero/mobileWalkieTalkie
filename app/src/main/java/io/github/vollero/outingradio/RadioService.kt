package io.github.vollero.outingradio

import android.app.*
import android.content.Intent
import android.os.IBinder
import okhttp3.*
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject

class RadioService : Service() {
    private var devices: HeadsetAudio? = null
    private var ws: WebSocket? = null
    private var connected = false
    private var reconnectDelay = 1000L
    private var channel = ""
    private val reconnect = Runnable { if (devices != null && ws == null) connect() }
    private val gate = VoiceGate({ ws?.send(it) }, { bytes ->
        ws?.let { if (it.queueSize() < 24_000) it.send(bytes.toByteString()) }
    }, { devices?.beep() })
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("outing", "Active outing", NotificationManager.IMPORTANCE_LOW))
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            "leave" -> { stopRadio(); Outing.leave(); stopSelf() }
            "mute" -> if (Outing.active) {
                Outing.muted = !Outing.muted
                if (Outing.muted) { ws?.send("release"); gate.reset() }
                show(channel)
            }
            "listen" -> if (devices == null && Outing.ticket != null) {
                startForeground(1, notification("Selecting headset…"))
                Outing.active = true
                show("Selecting headset…")
                devices = HeadsetAudio(this, { samples, time ->
                    if (connected && !Outing.muted) gate.frame(samples, time)
                }, ::pause, ::connect)
                runCatching { devices?.start() }.onFailure { pause("Audio permission or route unavailable. Resume when ready.") }
            }
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }
    private fun notification(message: String): Notification {
        fun action(label: String, verb: String): Notification.Action {
            val pi = PendingIntent.getService(this, 0, Intent(this, RadioService::class.java).setAction(verb), PendingIntent.FLAG_IMMUTABLE)
            return Notification.Action.Builder(null, label, pi).build()
        }
        return Notification.Builder(this,"outing").setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Outing Radio").setContentText(message).setOngoing(true)
            .setContentIntent(PendingIntent.getActivity(this,0,Intent(this, MainActivity::class.java),PendingIntent.FLAG_IMMUTABLE))
            .addAction(action(if (Outing.muted) "Unmute" else "Mute","mute"))
            .addAction(action(if (Outing.ticket?.host == true) "End outing" else "Leave","leave")).build()
    }
    private fun show(message: String) {
        channel = message
        Outing.update(if (Outing.muted) "Mic muted · $message" else message)
        getSystemService(NotificationManager::class.java).notify(1,notification(Outing.status))
    }
    private fun connect() {
        val ticket = Outing.ticket ?: return
        show("Connecting…")
        ws = Outing.http.newWebSocket(ticket.request("/stream").build(), object : WebSocketListener() {
            fun dispatch(socket: WebSocket, task: () -> Unit) {
                Outing.main.post { if (ws === socket) task() }
            }
            override fun onOpen(webSocket: WebSocket, response: Response) = dispatch(webSocket) {
                connected = true; reconnectDelay = 1000; show("Listening")
            }
            override fun onMessage(webSocket: WebSocket, text: String) = dispatch(webSocket) {
                val event = runCatching { JSONObject(text) }.getOrNull() ?: return@dispatch
                when (event.optString("type")) {
                    "grant" -> gate.grant()
                    "busy" -> gate.denied()
                    "revoked" -> gate.block()
                    "status" -> {
                        val name = event.optString("speaker")
                        val status = when (name) { "" -> "Listening"; ticket.name -> "You are speaking"; else -> "$name is speaking" }
                        show("$status · ${event.optInt("online")} online")
                    }
                }
            }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = dispatch(webSocket) {
                if (bytes.size == FRAME_BYTES) devices?.play(bytes.toByteArray())
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = dispatch(webSocket) {
                if (response?.code == 401) {
                    Outing.ticket = null; pause("Outing ended or membership expired.")
                } else lost()
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = dispatch(webSocket) {
                webSocket.close(code,null); lost()
            }
        })
    }
    private fun lost() {
        ws?.cancel(); ws = null; connected = false; gate.reset()
        show("Connection lost · reconnecting")
        Outing.main.postDelayed(reconnect, reconnectDelay)
        reconnectDelay = (reconnectDelay * 2).coerceAtMost(8000)
    }
    private fun stopRadio() {
        Outing.main.removeCallbacks(reconnect)
        connected = false
        ws?.cancel(); ws = null; gate.reset()
        devices?.stop(); devices = null
        Outing.active = false
        stopForeground(STOP_FOREGROUND_REMOVE)
    }
    private fun pause(message: String) {
        stopRadio()
        Outing.update(message)
        stopSelf()
    }
    override fun onDestroy() { stopRadio(); super.onDestroy() }
}
