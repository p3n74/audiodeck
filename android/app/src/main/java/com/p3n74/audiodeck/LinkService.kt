package com.p3n74.audiodeck

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class LinkService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val picks = Channel<FoundHost>(Channel.CONFLATED)
    private val http = OkHttpClient.Builder()
        .pingInterval(0, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private lateinit var store: PairStore
    private lateinit var discovery: Discovery
    private lateinit var wakeLock: PowerManager.WakeLock
    private lateinit var wifiLock: WifiManager.WifiLock
    private var loop: Job? = null
    private val socket = AtomicReference<WebSocket?>(null)
    private val lastInbound = AtomicLong(0L)
    private var hostName = ""
    private var rttMs: Long? = null
    private var devices: List<OutputDevice> = emptyList()
    private var sessions: List<AppSession> = emptyList()

    override fun onCreate() {
        super.onCreate()
        store = PairStore.open(this)
        discovery = Discovery(this)
        discovery.acquire()
        val power = getSystemService(PowerManager::class.java)
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "audiodeck:link")
        wakeLock.setReferenceCounted(false)
        wakeLock.acquire()
        val wifi = getSystemService(WifiManager::class.java)
        wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "audiodeck:wifi")
        wifiLock.setReferenceCounted(false)
        wifiLock.acquire()
        DeckHub.choose = { host -> picks.trySend(host) }
        DeckHub.forget = { forget() }
        DeckHub.setVolume = { id, volume -> sendVolume(id, volume) }
        DeckHub.setMute = { id, muted -> sendMute(id, muted) }
        DeckHub.setDevice = { id -> sendDevice(id) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startAsForeground("Looking for your PC")
        if (loop == null) {
            loop = scope.launch { runLoop() }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        loop?.cancel()
        socket.getAndSet(null)?.cancel()
        DeckHub.choose = {}
        DeckHub.forget = {}
        DeckHub.setVolume = { _, _ -> }
        DeckHub.setMute = { _, _ -> }
        DeckHub.setDevice = {}
        if (wakeLock.isHeld) wakeLock.release()
        if (wifiLock.isHeld) wifiLock.release()
        discovery.release()
        super.onDestroy()
    }

    private suspend fun runLoop() {
        while (scope.isActive) {
            val pair = store.pair()
            if (pair == null) {
                publishScanning()
                val hosts = discovery.scan()
                DeckHub.ui.value = DeckUi.Choose(hosts, "")
                val picked = withTimeoutOrNull(4_000) { picks.receive() } ?: continue
                when (val end = connect(picked, token = null)) {
                    is LinkEnd.Denied -> {
                        drainPicks()
                        DeckHub.ui.value = DeckUi.Choose(
                            discovery.scan(),
                            "This PC is paired to another tablet. Delete %AppData%\\AudioDeck\\pair.json on the PC, then tap it again.",
                        )
                        withTimeoutOrNull(30_000) { picks.receive() }?.let { retry ->
                            connect(retry, token = null)
                        }
                    }
                    LinkEnd.Dropped -> Unit
                }
            } else {
                publishMixer("Reconnecting")
                val host = discovery.find(pair.hostId)
                if (host == null) {
                    delay(1_000)
                    continue
                }
                when (connect(host, pair.token)) {
                    is LinkEnd.Denied -> {
                        store.clearPair()
                        drainPicks()
                    }
                    LinkEnd.Dropped -> delay(500)
                }
            }
        }
    }

    private suspend fun connect(host: FoundHost, token: String?): LinkEnd {
        val done = CompletableDeferred<LinkEnd>()
        val request = Request.Builder().url("ws://${host.ip}:${host.port}/link").build()
        lastInbound.set(System.currentTimeMillis())
        val opened = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                socket.set(webSocket)
                lastInbound.set(System.currentTimeMillis())
                val hello = JSONObject()
                    .put("v", 1)
                    .put("type", "hello")
                    .put("deviceId", store.deviceId())
                    .put("token", token.orEmpty())
                    .put("hostId", host.id)
                webSocket.send(hello.toString())
                scope.launch { keepAlive(webSocket) }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                lastInbound.set(System.currentTimeMillis())
                handle(webSocket, text, host)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                finish(webSocket, LinkEnd.Dropped)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                finish(webSocket, LinkEnd.Dropped)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                finish(webSocket, LinkEnd.Dropped)
            }

            private fun finish(webSocket: WebSocket, end: LinkEnd) {
                if (socket.compareAndSet(webSocket, null) || socket.get() == null) {
                    if (!done.isCompleted) done.complete(end)
                }
            }

            private fun handle(webSocket: WebSocket, text: String, found: FoundHost) {
                val json = try {
                    JSONObject(text)
                } catch (_: Exception) {
                    return
                }
                when (json.optString("type")) {
                    "hello_ok" -> {
                        val savedToken = json.optString("token")
                        val hostId = json.optString("hostId").ifBlank { found.id }
                        if (savedToken.isNotBlank()) store.save(hostId, savedToken)
                        hostName = json.optString("name").ifBlank { found.name }
                        publishMixer("Linked")
                        startAsForeground("Linked to $hostName")
                    }
                    "hello_denied" -> {
                        if (!done.isCompleted) done.complete(LinkEnd.Denied(json.optString("reason")))
                        webSocket.close(1000, "denied")
                    }
                    "ping" -> {
                        val pong = JSONObject()
                            .put("v", 1)
                            .put("type", "pong")
                            .put("t", json.optLong("t"))
                        webSocket.send(pong.toString())
                    }
                    "pong" -> {
                        val sent = json.optLong("t")
                        if (sent > 0L) rttMs = (System.currentTimeMillis() - sent).coerceAtLeast(0L)
                        publishMixer("Linked")
                    }
                    "state" -> {
                        devices = readDevices(json)
                        sessions = readSessions(json)
                        publishMixer("Linked")
                    }
                }
            }
        })
        socket.set(opened)
        return try {
            done.await()
        } finally {
            opened.cancel()
            if (socket.get() == opened) socket.set(null)
            if (store.pair() != null) publishMixer("Reconnecting")
        }
    }

    private suspend fun keepAlive(webSocket: WebSocket) {
        var tick = 0
        while (socket.get() == webSocket) {
            delay(1_000)
            if (socket.get() != webSocket) return
            if (System.currentTimeMillis() - lastInbound.get() > 6_000) {
                webSocket.close(1000, "timeout")
                return
            }
            tick += 1
            if (tick % 2 != 0) continue
            val ping = JSONObject()
                .put("v", 1)
                .put("type", "ping")
                .put("t", System.currentTimeMillis())
            webSocket.send(ping.toString())
        }
    }

    private fun forget() {
        val frame = JSONObject().put("v", 1).put("type", "forget")
        socket.get()?.send(frame.toString())
        store.clearPair()
        hostName = ""
        devices = emptyList()
        sessions = emptyList()
        rttMs = null
        socket.getAndSet(null)?.close(1000, "forget")
        drainPicks()
    }

    private fun sendVolume(id: String, volume: Int) {
        val frame = JSONObject()
            .put("v", 1)
            .put("type", "set_volume")
            .put("sessionId", id)
            .put("volume", volume.coerceIn(0, 100))
        socket.get()?.send(frame.toString())
    }

    private fun sendMute(id: String, muted: Boolean) {
        val frame = JSONObject()
            .put("v", 1)
            .put("type", "set_mute")
            .put("sessionId", id)
            .put("muted", muted)
        socket.get()?.send(frame.toString())
    }

    private fun sendDevice(id: String) {
        val frame = JSONObject()
            .put("v", 1)
            .put("type", "set_device")
            .put("deviceId", id)
        socket.get()?.send(frame.toString())
        devices = devices.map { it.copy(isDefault = it.id == id) }
        publishMixer("Linked")
    }

    private fun publishScanning() {
        DeckHub.ui.value = DeckUi.Scanning
    }

    private fun publishMixer(status: String) {
        if (store.pair() == null && status != "Linked") {
            return
        }
        DeckHub.ui.value = DeckUi.Mixer(
            hostName = hostName.ifBlank { "PC" },
            status = status,
            rttMs = rttMs,
            devices = devices,
            sessions = sessions,
        )
    }

    private fun drainPicks() {
        while (picks.tryReceive().isSuccess) {
            // drop a tap that belonged to the previous list
        }
    }

    private fun startAsForeground(text: String) {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(CHANNEL, "Link", NotificationManager.IMPORTANCE_LOW)
        manager.createNotificationChannel(channel)
        val pending = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(this, CHANNEL)
            .setContentTitle("AudioDeck")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentIntent(pending)
            .setOngoing(true)
            .build()
        startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
    }

    private fun readDevices(json: JSONObject): List<OutputDevice> {
        val array = json.optJSONArray("devices") ?: return emptyList()
        return buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val id = item.optString("id")
                if (id.isBlank()) continue
                add(OutputDevice(id, item.optString("name").ifBlank { "Output" }, item.optBoolean("isDefault")))
            }
        }
    }

    private fun readSessions(json: JSONObject): List<AppSession> {
        val array = json.optJSONArray("sessions") ?: return emptyList()
        return buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val id = item.optString("id")
                if (id.isBlank()) continue
                add(
                    AppSession(
                        id = id,
                        name = item.optString("name").ifBlank { "App" },
                        volume = item.optInt("volume").coerceIn(0, 100),
                        muted = item.optBoolean("muted"),
                    ),
                )
            }
        }
    }

    private sealed interface LinkEnd {
        data object Dropped : LinkEnd
        data class Denied(val reason: String) : LinkEnd
    }

    companion object {
        private const val CHANNEL = "audiodeck-link"
        private const val NOTIFICATION_ID = 7
    }
}
