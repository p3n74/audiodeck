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
import kotlinx.coroutines.CancellationException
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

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
    private val linkedSocket = AtomicReference<WebSocket?>(null)
    private val lastInbound = AtomicLong(0L)
    private val linkGeneration = AtomicLong(0L)
    private val forgetBusy = AtomicBoolean(false)
    private val forgetWait = AtomicReference<CompletableDeferred<Unit>?>(null)
    private val outbound = LinkedHashMap<String, String>()
    private val outboundLock = Any()
    private var hostName = ""
    private var rttMs: Long? = null
    private var devices: List<OutputDevice> = emptyList()
    private var sessions: List<AppSession> = emptyList()
    private var inputs: List<InputDevice> = emptyList()
    private var captures: List<AppSession> = emptyList()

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
        DeckHub.setVolume = { id, volume, deviceId -> sendVolume(id, volume, deviceId) }
        DeckHub.setMute = { id, muted, deviceId -> sendMute(id, muted, deviceId) }
        DeckHub.setDevice = { id -> sendDevice(id) }
        DeckHub.setInput = { id -> sendInput(id) }
        DeckHub.setInputVolume = { id, volume -> sendInputVolume(id, volume) }
        DeckHub.setInputMute = { id, muted -> sendInputMute(id, muted) }
        DeckHub.setCaptureVolume = { id, volume -> sendCaptureVolume(id, volume) }
        DeckHub.setCaptureMute = { id, muted -> sendCaptureMute(id, muted) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startAsForeground("Looking for your PC")
        val running = loop
        if (running == null || !running.isActive) {
            loop = scope.launch { runLoop() }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        loop?.cancel()
        socket.getAndSet(null)?.cancel()
        linkedSocket.set(null)
        DeckHub.choose = {}
        DeckHub.forget = {}
        DeckHub.setVolume = { _, _, _ -> }
        DeckHub.setMute = { _, _, _ -> }
        DeckHub.setDevice = {}
        DeckHub.setInput = {}
        DeckHub.setInputVolume = { _, _ -> }
        DeckHub.setInputMute = { _, _ -> }
        DeckHub.setCaptureVolume = { _, _ -> }
        DeckHub.setCaptureMute = { _, _ -> }
        if (wakeLock.isHeld) wakeLock.release()
        if (wifiLock.isHeld) wifiLock.release()
        discovery.release()
        super.onDestroy()
    }

    private suspend fun runLoop() {
        while (scope.isActive) {
            try {
                if (forgetBusy.get()) {
                    delay(150)
                    continue
                }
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
                    val current = store.pair()
                    if (current == null || current.hostId != pair.hostId) continue
                    when (connect(host, current.token)) {
                        is LinkEnd.Denied -> {
                            store.clearPair()
                            dropOutbound()
                            drainPicks()
                        }
                        LinkEnd.Dropped -> if (store.pair() != null) delay(500)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                delay(500)
            }
        }
    }

    private suspend fun connect(host: FoundHost, token: String?): LinkEnd {
        if (forgetBusy.get()) return LinkEnd.Dropped
        val generation = linkGeneration.get()
        if (forgetBusy.get() || linkGeneration.get() != generation) return LinkEnd.Dropped
        val done = CompletableDeferred<LinkEnd>()
        val request = Request.Builder().url("ws://${host.ip}:${host.port}/link").build()
        lastInbound.set(System.currentTimeMillis())
        val opened = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (forgetBusy.get() || linkGeneration.get() != generation) {
                    webSocket.close(1000, "forget")
                    return
                }
                socket.set(webSocket)
                lastInbound.set(System.currentTimeMillis())
                val helloToken = if (token.isNullOrEmpty()) {
                    ""
                } else {
                    val saved = store.pair()
                    if (saved == null || forgetBusy.get() || linkGeneration.get() != generation) {
                        if (socket.get() == webSocket) socket.compareAndSet(webSocket, null)
                        webSocket.close(1000, "forget")
                        return
                    }
                    saved.token
                }
                if (forgetBusy.get() || linkGeneration.get() != generation) {
                    socket.compareAndSet(webSocket, null)
                    webSocket.close(1000, "forget")
                    return
                }
                val hello = JSONObject()
                    .put("v", 1)
                    .put("type", "hello")
                    .put("deviceId", store.deviceId())
                    .put("token", helloToken)
                    .put("hostId", host.id)
                try {
                    webSocket.send(hello.toString())
                } catch (_: Exception) {
                    webSocket.close(1000, "hello")
                    return
                }
                scope.launch { keepAlive(webSocket) }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                lastInbound.set(System.currentTimeMillis())
                handle(webSocket, text, host, generation)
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
                linkedSocket.compareAndSet(webSocket, null)
                if (socket.compareAndSet(webSocket, null) || socket.get() == null) {
                    if (!done.isCompleted) done.complete(end)
                }
            }

            private fun handle(webSocket: WebSocket, text: String, found: FoundHost, generation: Long) {
                val json = try {
                    JSONObject(text)
                } catch (_: Exception) {
                    return
                }
                val type = json.optString("type")
                if (type == "forget_ok") {
                    forgetWait.get()?.complete(Unit)
                    return
                }
                if (linkGeneration.get() != generation) return
                if (socket.get() != webSocket) return
                when (type) {
                    "hello_ok" -> {
                        val savedToken = json.optString("token")
                        val hostId = json.optString("hostId").ifBlank { found.id }
                        val accept = synchronized(outboundLock) {
                            if (forgetBusy.get() || linkGeneration.get() != generation || socket.get() != webSocket) {
                                false
                            } else {
                                if (savedToken.isNotBlank()) store.save(hostId, savedToken)
                                hostName = json.optString("name").ifBlank { found.name }
                                linkedSocket.set(webSocket)
                                true
                            }
                        }
                        if (!accept) return
                        publishMixer("Linked")
                        startAsForeground("Linked to $hostName")
                        flushOutbound()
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
                        try {
                            webSocket.send(pong.toString())
                        } catch (_: Exception) {
                            // Ping replies stay immediate and are not queued.
                        }
                    }
                    "pong" -> {
                        val sent = json.optLong("t")
                        if (sent <= 0L) return
                        val measured = (System.currentTimeMillis() - sent).coerceAtLeast(0L)
                        val previous = rttMs
                        rttMs = measured
                        if (linkedSocket.get() == webSocket &&
                            (previous == null || abs(measured - previous) >= RTT_PUBLISH_DELTA_MS)
                        ) {
                            publishMixer("Linked")
                        }
                    }
                    "state" -> {
                        val nextDevices = readDevices(json)
                        val nextSessions = readSessions(json, "sessions")
                        val nextInputs = readInputs(json)
                        val nextCaptures = readSessions(json, "captures")
                        val changed = nextDevices != devices ||
                            nextSessions != sessions ||
                            nextInputs != inputs ||
                            nextCaptures != captures
                        devices = nextDevices
                        sessions = nextSessions
                        inputs = nextInputs
                        captures = nextCaptures
                        if (changed) publishMixer("Linked")
                    }
                }
            }
        })
        return try {
            done.await()
        } finally {
            opened.cancel()
            if (socket.get() == opened) socket.set(null)
            linkedSocket.compareAndSet(opened, null)
            if (store.pair() != null && linkGeneration.get() == generation) {
                publishMixer("Reconnecting")
            }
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
            try {
                webSocket.send(ping.toString())
            } catch (_: Exception) {
                return
            }
        }
    }

    private fun forget() {
        if (!forgetBusy.compareAndSet(false, true)) return
        scope.launch {
            val waiter = CompletableDeferred<Unit>()
            var ws: WebSocket? = null
            try {
                linkGeneration.incrementAndGet()
                ws = synchronized(outboundLock) {
                    linkedSocket.set(null)
                    socket.get()
                }
                forgetWait.set(waiter)
                val sent = try {
                    ws != null && ws.send(JSONObject().put("v", 1).put("type", "forget").toString())
                } catch (_: Exception) {
                    false
                }
                if (sent) withTimeoutOrNull(700) { waiter.await() }
            } finally {
                forgetWait.compareAndSet(waiter, null)
                val live = synchronized(outboundLock) {
                    linkGeneration.incrementAndGet()
                    store.clearPair()
                    hostName = ""
                    devices = emptyList()
                    sessions = emptyList()
                    inputs = emptyList()
                    captures = emptyList()
                    rttMs = null
                    outbound.clear()
                    linkedSocket.set(null)
                    socket.getAndSet(null)
                }
                try {
                    ws?.close(1000, "forget")
                } catch (_: Exception) {
                    // The local pair is already cleared.
                }
                if (live != null && live !== ws) {
                    try {
                        live.close(1000, "forget")
                    } catch (_: Exception) {
                        // The local pair is already cleared.
                    }
                }
                drainPicks()
                publishScanning()
                forgetBusy.set(false)
            }
        }
    }

    private fun sendVolume(id: String, volume: Int, deviceId: String) {
        enqueue(
            "set_volume|$id|$deviceId",
            JSONObject()
                .put("v", 1)
                .put("type", "set_volume")
                .put("sessionId", id)
                .put("volume", volume.coerceIn(0, 100))
                .put("deviceId", deviceId),
        )
    }

    private fun sendMute(id: String, muted: Boolean, deviceId: String) {
        enqueue(
            "set_mute|$id|$deviceId",
            JSONObject()
                .put("v", 1)
                .put("type", "set_mute")
                .put("sessionId", id)
                .put("muted", muted)
                .put("deviceId", deviceId),
        )
    }

    private fun sendDevice(id: String) {
        enqueue(
            "set_device",
            JSONObject()
                .put("v", 1)
                .put("type", "set_device")
                .put("deviceId", id),
        )
        devices = devices.map { it.copy(isDefault = it.id == id) }
        publishMixer("Linked")
    }

    private fun sendInput(id: String) {
        enqueue(
            "set_input",
            JSONObject()
                .put("v", 1)
                .put("type", "set_input")
                .put("deviceId", id),
        )
        inputs = inputs.map { it.copy(isDefault = it.id == id) }
        publishMixer("Linked")
    }

    private fun sendInputVolume(id: String, volume: Int) {
        enqueue(
            "set_input_volume|$id",
            JSONObject()
                .put("v", 1)
                .put("type", "set_input_volume")
                .put("deviceId", id)
                .put("volume", volume.coerceIn(0, 100)),
        )
    }

    private fun sendInputMute(id: String, muted: Boolean) {
        enqueue(
            "set_input_mute|$id",
            JSONObject()
                .put("v", 1)
                .put("type", "set_input_mute")
                .put("deviceId", id)
                .put("muted", muted),
        )
    }

    private fun sendCaptureVolume(id: String, volume: Int) {
        enqueue(
            "set_capture_volume|$id",
            JSONObject()
                .put("v", 1)
                .put("type", "set_capture_volume")
                .put("sessionId", id)
                .put("volume", volume.coerceIn(0, 100)),
        )
    }

    private fun sendCaptureMute(id: String, muted: Boolean) {
        enqueue(
            "set_capture_mute|$id",
            JSONObject()
                .put("v", 1)
                .put("type", "set_capture_mute")
                .put("sessionId", id)
                .put("muted", muted),
        )
    }

    private fun enqueue(key: String, frame: JSONObject) {
        val text = frame.toString()
        val linked = synchronized(outboundLock) {
            if (forgetBusy.get()) return
            outbound[key] = text
            linkedSocket.get()
        }
        if (linked != null) flushOutbound()
    }

    private fun flushOutbound() {
        repeat(8) {
            val batch = synchronized(outboundLock) {
                if (linkedSocket.get() == null || outbound.isEmpty()) return
                outbound.map { it.key to it.value }
            }
            for ((key, text) in batch) {
                val ws = linkedSocket.get()
                val ok = try {
                    ws != null && ws.send(text)
                } catch (_: Exception) {
                    false
                }
                if (!ok) return
                synchronized(outboundLock) {
                    if (outbound[key] == text) outbound.remove(key)
                }
            }
        }
    }

    private fun dropOutbound() {
        synchronized(outboundLock) { outbound.clear() }
        linkedSocket.set(null)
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
            inputs = inputs,
            captures = captures,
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

    private fun readInputs(json: JSONObject): List<InputDevice> {
        val array = json.optJSONArray("inputs") ?: return emptyList()
        return buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val id = item.optString("id")
                if (id.isBlank()) continue
                add(
                    InputDevice(
                        id = id,
                        name = item.optString("name").ifBlank { "Microphone" },
                        isDefault = item.optBoolean("isDefault"),
                        volume = item.optInt("volume").coerceIn(0, 100),
                        muted = item.optBoolean("muted"),
                    ),
                )
            }
        }
    }

    private fun readSessions(json: JSONObject, key: String): List<AppSession> {
        val array = json.optJSONArray(key) ?: return emptyList()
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
        private const val RTT_PUBLISH_DELTA_MS = 20L
    }
}
