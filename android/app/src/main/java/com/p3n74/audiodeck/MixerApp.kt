package com.p3n74.audiodeck

import android.os.SystemClock
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.coroutines.coroutineContext
import kotlin.math.abs
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

private val Black = Color(0xFF000000)
private val Panel = Color(0xFF111111)
private val Line = Color(0xFF2A2A2A)
private val Red = Color(0xFFE10600)
private val White = Color(0xFFF4F4F4)
private val Mist = Color(0xFF8A8A8A)
private val RowShape = RoundedCornerShape(12.dp)

private fun <T> switchPinned(
    pinned: List<T>,
    currentId: String?,
    delta: Float,
    idOf: (T) -> String,
    apply: (String) -> Unit,
) {
    if (pinned.isEmpty()) return
    val index = pinned.indexOfFirst { idOf(it) == currentId }
    val target = when {
        delta < 0f -> pinned[if (index < 0) 0 else (index + 1) % pinned.size]
        delta > 0f -> pinned[if (index < 0) pinned.lastIndex else (index - 1 + pinned.size) % pinned.size]
        else -> return
    }
    val id = idOf(target)
    if (id != currentId) apply(id)
}

@Composable
private fun Modifier.twoFingerSwipe(
    key: Any?,
    onMove: (Float) -> Unit = {},
    onSwipe: (Float) -> Unit,
): Modifier {
    val latest = rememberUpdatedState(onSwipe)
    val latestMove = rememberUpdatedState(onMove)
    return pointerInput(key) {
        val slop = viewConfiguration.touchSlop
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            var totalX = 0f
            var pastSlop = false
            var sawTwo = false
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val pressed = event.changes.filter { it.pressed }
                if (pressed.size >= 2) {
                    sawTwo = true
                    val delta = pressed.sumOf { it.positionChange().x.toDouble() }.toFloat() / pressed.size
                    totalX += delta
                    val vertical = pressed.sumOf { abs(it.positionChange().y).toDouble() }.toFloat()
                if (!pastSlop && abs(totalX) > slop && abs(totalX) > vertical) pastSlop = true
                if (pastSlop) {
                    latestMove.value(totalX)
                    event.changes.forEach { if (it.pressed) it.consume() }
                }
            }
            if (pressed.isEmpty()) {
                if (sawTwo && pastSlop) latest.value(totalX)
                return@awaitEachGesture
            }
            }
        }
    }
}

@Composable
fun MixerApp() {
    val ui by DeckHub.ui.collectAsState()
    MaterialTheme(colorScheme = darkColorScheme(background = Black, surface = Panel, primary = Red, onPrimary = White, onSurface = White)) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Black)
                .windowInsetsPadding(WindowInsets.systemBars)
                .padding(horizontal = 28.dp, vertical = 18.dp),
        ) {
            when (val screen = ui) {
                DeckUi.Scanning -> Scanning()
                is DeckUi.Choose -> ChoosePc(screen)
                is DeckUi.Mixer -> Mixer(screen)
            }
        }
    }
}

@Composable
private fun Scanning() {
    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center) {
        Text("AUDIODECK", color = Red, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(8.dp))
        Text("Looking for your PC", color = White, fontSize = 36.sp, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(8.dp))
        Text("Scanning this network.", color = Mist, fontSize = 18.sp)
    }
}

@Composable
private fun ChoosePc(screen: DeckUi.Choose) {
    Column(modifier = Modifier.fillMaxSize()) {
        Text("Choose your PC", color = White, fontSize = 32.sp, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(6.dp))
        Text(
            text = screen.note.ifBlank { "Tap the computer that should stay linked." },
            color = if (screen.note.isBlank()) Mist else Red,
            fontSize = 16.sp,
        )
        Spacer(Modifier.height(18.dp))
        if (screen.hosts.isEmpty()) {
            Text("Nothing answered yet. Still scanning.", color = Mist, fontSize = 18.sp)
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(screen.hosts, key = { it.id }) { host ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Panel, RowShape)
                            .border(1.dp, Line, RowShape)
                            .clickable { DeckHub.choose(host) }
                            .padding(horizontal = 20.dp, vertical = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(host.name, color = White, fontSize = 22.sp)
                            Text(host.ip, color = Mist, fontSize = 14.sp)
                        }
                        Text("Link", color = Red, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@Composable
private fun Mixer(screen: DeckUi.Mixer) {
    var pickingDevice by remember { mutableStateOf(false) }
    var pickingInput by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val pinStore = remember { PinStore(context) }
    val inputPinStore = remember { PinStore(context, PinStore.INPUTS) }
    var pinnedIds by remember { mutableStateOf(pinStore.load()) }
    var pinnedInputIds by remember { mutableStateOf(inputPinStore.load()) }
    val levels = remember { mutableStateMapOf<String, Float>() }
    val mutes = remember { mutableStateMapOf<String, Boolean>() }
    val captureLevels = remember { mutableStateMapOf<String, Float>() }
    val captureMutes = remember { mutableStateMapOf<String, Boolean>() }
    val micLevels = remember { mutableStateMapOf<String, Float>() }
    val micMutes = remember { mutableStateMapOf<String, Boolean>() }
    val pageMemory = remember { RowMemory() }
    val captureMemory = remember { RowMemory() }
    val micMemory = remember { RowMemory() }
    var ownedPage by remember { mutableStateOf<String?>(null) }
    var ownedInput by remember { mutableStateOf<String?>(null) }
    if (ownedPage != null && screen.devices.none { it.id == ownedPage }) ownedPage = null
    if (ownedInput != null && screen.inputs.none { it.id == ownedInput }) ownedInput = null
    val remoteOutput = screen.devices.firstOrNull { it.isDefault } ?: screen.devices.firstOrNull()
    val remoteInput = screen.inputs.firstOrNull { it.isDefault } ?: screen.inputs.firstOrNull()
    val shown = ownedPage?.let { id -> screen.devices.firstOrNull { it.id == id } } ?: remoteOutput
    val shownInput = ownedInput?.let { id -> screen.inputs.firstOrNull { it.id == id } } ?: remoteInput
    val pinned = pinnedIds.mapNotNull { id -> screen.devices.firstOrNull { it.id == id } }
    val pinnedInputs = pinnedInputIds.mapNotNull { id -> screen.inputs.firstOrNull { it.id == id } }
    val liveSessionIds = rememberUpdatedState(screen.sessions.map { it.id }.toSet())
    val liveCaptureIds = rememberUpdatedState(screen.captures.map { it.id }.toSet())
    val liveInputIds = rememberUpdatedState(screen.inputs.map { it.id }.toSet())
    LaunchedEffect(screen.sessions, pinnedIds, shown?.id) {
        val ids = (pinned.map { it.id } + listOfNotNull(shown?.id)).distinct()
        syncPageRows(ids, screen.sessions, levels, mutes, pageMemory, SystemClock.elapsedRealtime())
        dropWhenExpired(
            pageMemory,
            stillMissing = { key -> key.substringAfter('|') !in liveSessionIds.value },
        ) { key ->
            levels.remove(key)
            mutes.remove(key)
        }
    }
    LaunchedEffect(screen.captures) {
        syncRows(screen.captures, captureLevels, captureMutes, captureMemory, SystemClock.elapsedRealtime())
        dropWhenExpired(captureMemory, stillMissing = { it !in liveCaptureIds.value }) { key ->
            captureLevels.remove(key)
            captureMutes.remove(key)
        }
    }
    LaunchedEffect(screen.inputs) {
        syncInputs(screen.inputs, micLevels, micMutes, micMemory, SystemClock.elapsedRealtime())
        dropWhenExpired(micMemory, stillMissing = { it !in liveInputIds.value }) { key ->
            micLevels.remove(key)
            micMutes.remove(key)
        }
    }
    val scope = rememberCoroutineScope()
    val sends = remember { mutableMapOf<String, Job>() }
    val sendLater = { key: String, block: () -> Unit ->
        sends[key]?.cancel()
        sends[key] = scope.launch {
            delay(120)
            block()
        }
    }
    val queuePage = { id: String ->
        ownedPage = id
        sendLater("output-page") {
            val page = ownedPage
            if (page != null) {
                DeckHub.setDevice(page)
                restoreOutputPage(page, levels, mutes)
            }
        }
    }
    val queueInput = { id: String ->
        ownedInput = id
        sendLater("input-page") {
            val page = ownedInput
            if (page != null) restoreInputPage(page, micLevels, micMutes)
        }
    }
    val pages = if (pinned.size >= 2) pinned else listOfNotNull(shown)
    var shift by remember { mutableFloatStateOf(0f) }
    var pageWidth by remember { mutableFloatStateOf(1f) }
    var nameWidth by remember { mutableFloatStateOf(1f) }
    var flipping by remember { mutableStateOf(false) }
    val pageIndex = pages.indexOfFirst { it.id == shown?.id }
    val incoming = if (pages.size > 1 && shift != 0f) {
        val direction = if (shift < 0f) 1 else -1
        val index = if (pageIndex < 0) {
            if (direction > 0) 0 else pages.lastIndex
        } else {
            (pageIndex + direction + pages.size) % pages.size
        }
        pages[index]
    } else {
        null
    }
    val follow = { total: Float ->
        if (!flipping) shift = total.coerceIn(-pageWidth, pageWidth)
    }
    val release = release@{ total: Float ->
        if (flipping) return@release
        if (pages.size < 2) {
            shift = 0f
            return@release
        }
        flipping = true
        scope.launch {
            val width = pageWidth
            val anim = Animatable(shift)
            val commit = abs(total) > width * 0.22f
            val target = when {
                !commit -> null
                pageIndex < 0 && total < 0f -> pages.first()
                pageIndex < 0 -> pages.last()
                total < 0f -> pages[(pageIndex + 1) % pages.size]
                else -> pages[(pageIndex - 1 + pages.size) % pages.size]
            }
            val dest = when {
                target == null -> 0f
                total < 0f -> -width
                else -> width
            }
            anim.animateTo(dest, tween(240, easing = FastOutSlowInEasing)) { shift = value }
            if (target != null) queuePage(target.id)
            shift = 0f
            flipping = false
        }
    }
    val nameShift = if (pageWidth == 0f) 0f else shift / pageWidth * nameWidth
    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val rtt = screen.rttMs?.let { "$it ms" } ?: ""
            Text(
                text = listOf(screen.status, screen.hostName, rtt).filter { it.isNotBlank() }.joinToString("  ·  "),
                color = Mist,
                fontSize = 14.sp,
            )
            TextButton(onClick = { DeckHub.forget() }) {
                Text("Forget", color = Red)
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .background(Panel, RowShape)
                .border(1.dp, Line, RowShape)
                .padding(horizontal = 14.dp, vertical = 8.dp),
        ) {
        ReconnectLine(screen.status)
        MicrophoneStrip(
            input = shownInput,
            pinned = pinnedInputs,
            level = shownInput?.let { micLevels[it.id] ?: it.volume.toFloat() } ?: 0f,
            muted = shownInput?.let { micMutes[it.id] ?: it.muted } ?: false,
            onOpen = { if (screen.inputs.isNotEmpty()) pickingInput = true },
            onSwipe = { delta ->
                if (abs(delta) < 72f) return@MicrophoneStrip
                switchPinned(pinnedInputs, shownInput?.id, delta, { it.id }, queueInput)
            },
            onLevel = { next ->
                val id = shownInput?.id ?: return@MicrophoneStrip
                micLevels[id] = next
                sendLater("mic-vol:$id") {
                    micLevels[id]?.let { DeckHub.setInputVolume(id, it.toInt()) }
                }
            },
            onMute = {
                val id = shownInput?.id ?: return@MicrophoneStrip
                val next = !(micMutes[id] ?: false)
                micMutes[id] = next
                sendLater("mic-mute:$id") {
                    micMutes[id]?.let { DeckHub.setInputMute(id, it) }
                }
            },
        )
            if (screen.captures.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text("On the mic", color = Mist, fontSize = 13.sp)
                Spacer(Modifier.height(6.dp))
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(screen.captures, key = { "mic:${it.id}" }) { session ->
                        MicCaptureRow(
                            session = session,
                            level = captureLevels[session.id] ?: session.volume.toFloat(),
                            muted = captureMutes[session.id] ?: session.muted,
                            onLevel = { next ->
                                captureLevels[session.id] = next
                                sendLater("cap-vol:${session.id}") {
                                    captureLevels[session.id]?.let { DeckHub.setCaptureVolume(session.id, it.toInt()) }
                                }
                            },
                            onMute = { muted ->
                                captureMutes[session.id] = muted
                                sendLater("cap-mute:${session.id}") {
                                    captureMutes[session.id]?.let { DeckHub.setCaptureMute(session.id, it) }
                                }
                            },
                        )
                    }
                }
            }
        }
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .background(Panel, RowShape)
                .border(1.dp, Line, RowShape)
                .padding(horizontal = 14.dp, vertical = 8.dp),
        ) {
            ReconnectLine(screen.status)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clipToBounds()
                    .onSizeChanged { nameWidth = it.width.toFloat().coerceAtLeast(1f) }
                    .clickable(enabled = screen.devices.isNotEmpty()) { pickingDevice = true }
                    .twoFingerSwipe(pinnedIds, onMove = follow, onSwipe = release),
            ) {
                OutputTitle(shown?.name ?: "No playback device", Modifier.graphicsLayer { translationX = nameShift })
                val other = incoming
                if (other != null) {
                    val incomingX = if (shift < 0f) nameShift + nameWidth else nameShift - nameWidth
                    OutputTitle(other.name, Modifier.graphicsLayer { translationX = incomingX })
                }
            }
            Spacer(Modifier.height(8.dp))
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clipToBounds()
                    .onSizeChanged { pageWidth = it.width.toFloat().coerceAtLeast(1f) }
                    .twoFingerSwipe(pinnedIds, onMove = follow, onSwipe = release),
            ) {
                val deviceId = shown?.id
                if (incoming != null) {
                    val incomingX = if (shift < 0f) shift + pageWidth else shift - pageWidth
                    AppPage(
                        deviceId = incoming.id,
                        sessions = screen.sessions,
                        levels = levels,
                        mutes = mutes,
                        onLevel = { session, next ->
                            val key = pageKey(incoming.id, session.id)
                            levels[key] = next
                            sendLater("vol:$key") {
                                levels[key]?.let { DeckHub.setVolume(session.id, it.toInt(), incoming.id) }
                            }
                        },
                        onMute = { session, muted ->
                            val key = pageKey(incoming.id, session.id)
                            mutes[key] = muted
                            sendLater("mute:$key") {
                                mutes[key]?.let { DeckHub.setMute(session.id, it, incoming.id) }
                            }
                        },
                        modifier = Modifier.graphicsLayer { translationX = incomingX },
                    )
                }
                AppPage(
                    deviceId = deviceId,
                    sessions = screen.sessions,
                    levels = levels,
                    mutes = mutes,
                    onLevel = { session, next ->
                        val id = deviceId ?: return@AppPage
                        val key = pageKey(id, session.id)
                        levels[key] = next
                        sendLater("vol:$key") {
                            levels[key]?.let { DeckHub.setVolume(session.id, it.toInt(), id) }
                        }
                    },
                    onMute = { session, muted ->
                        val id = deviceId ?: return@AppPage
                        val key = pageKey(id, session.id)
                        mutes[key] = muted
                        sendLater("mute:$key") {
                            mutes[key]?.let { DeckHub.setMute(session.id, it, id) }
                        }
                    },
                    modifier = Modifier.graphicsLayer { translationX = shift },
                )
            }
            if (pinned.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                PageCue(pinned = pinned, currentId = shown?.id)
            }
        }
        }
    }
    if (pickingDevice) {
        AlertDialog(
            onDismissRequest = { pickingDevice = false },
            containerColor = Panel,
            title = { Text("Playback device", color = White) },
            text = {
                LazyColumn(
                    modifier = Modifier.heightIn(max = 420.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    items(screen.devices, key = { it.id }) { device ->
                        val pinned = device.id in pinnedIds
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = device.name,
                                color = if (device.id == shown?.id) Red else White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .weight(1f)
                                    .clickable {
                                        queuePage(device.id)
                                        pickingDevice = false
                                    }
                                    .padding(vertical = 10.dp),
                            )
                            Text(
                                text = if (pinned) "Pinned" else "Pin",
                                color = if (pinned) Red else Mist,
                                fontWeight = if (pinned) FontWeight.SemiBold else FontWeight.Normal,
                                modifier = Modifier
                                    .clickable {
                                        val next = if (pinned) {
                                            pinnedIds.filterNot { it == device.id }
                                        } else {
                                            pinnedIds + device.id
                                        }
                                        pinnedIds = next
                                        pinStore.save(next)
                                    }
                                    .padding(start = 16.dp, top = 10.dp, bottom = 10.dp),
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { pickingDevice = false }) {
                    Text("Close", color = Mist)
                }
            },
        )
    }
    if (pickingInput) {
        AlertDialog(
            onDismissRequest = { pickingInput = false },
            containerColor = Panel,
            title = { Text("Microphone", color = White) },
            text = {
                LazyColumn(
                    modifier = Modifier.heightIn(max = 420.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    items(screen.inputs, key = { it.id }) { device ->
                        val pinned = device.id in pinnedInputIds
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = device.name,
                                color = if (device.id == shownInput?.id) Red else White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .weight(1f)
                                    .clickable {
                                        queueInput(device.id)
                                        pickingInput = false
                                    }
                                    .padding(vertical = 10.dp),
                            )
                            Text(
                                text = if (pinned) "Pinned" else "Pin",
                                color = if (pinned) Red else Mist,
                                fontWeight = if (pinned) FontWeight.SemiBold else FontWeight.Normal,
                                modifier = Modifier
                                    .clickable {
                                        val next = if (pinned) {
                                            pinnedInputIds.filterNot { it == device.id }
                                        } else {
                                            pinnedInputIds + device.id
                                        }
                                        pinnedInputIds = next
                                        inputPinStore.save(next)
                                    }
                                    .padding(start = 16.dp, top = 10.dp, bottom = 10.dp),
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { pickingInput = false }) {
                    Text("Close", color = Mist)
                }
            },
        )
    }
}

private fun pageKey(deviceId: String, sessionId: String) = "$deviceId|$sessionId"

private fun restoreOutputPage(
    deviceId: String,
    levels: Map<String, Float>,
    mutes: Map<String, Boolean>,
) {
    val keys = (levels.keys + mutes.keys).filter { it.substringBefore('|') == deviceId }
    for (key in keys) {
        val sessionId = key.substringAfter('|')
        levels[key]?.let { DeckHub.setVolume(sessionId, it.toInt(), deviceId) }
        mutes[key]?.let { DeckHub.setMute(sessionId, it, deviceId) }
    }
}

private fun restoreInputPage(
    deviceId: String,
    levels: Map<String, Float>,
    mutes: Map<String, Boolean>,
) {
    DeckHub.setInput(deviceId)
    levels[deviceId]?.let { DeckHub.setInputVolume(deviceId, it.toInt()) }
    mutes[deviceId]?.let { DeckHub.setInputMute(deviceId, it) }
}

private fun syncPageRows(
    deviceIds: List<String>,
    sessions: List<AppSession>,
    levels: MutableMap<String, Float>,
    mutes: MutableMap<String, Boolean>,
    memory: RowMemory,
    now: Long,
) {
    val live = sessions.map { it.id }.toSet()
    retainMissing(
        keys = (levels.keys + mutes.keys).toList(),
        live = { key -> key.substringAfter('|') in live },
        memory = memory,
        now = now,
    ) { key ->
        levels.remove(key)
        mutes.remove(key)
    }
    for (device in deviceIds) {
        for (session in sessions) {
            val key = pageKey(device, session.id)
            if (key !in levels) levels[key] = session.volume.toFloat()
            if (key !in mutes) mutes[key] = session.muted
        }
    }
}

@Composable
private fun OutputTitle(name: String, modifier: Modifier = Modifier) {
    Column(modifier = modifier.fillMaxWidth()) {
        Text("Output", color = Mist, fontSize = 13.sp)
        Text(
            text = name,
            color = White,
            fontSize = 26.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun AppPage(
    deviceId: String?,
    sessions: List<AppSession>,
    levels: Map<String, Float>,
    mutes: Map<String, Boolean>,
    onLevel: (AppSession, Float) -> Unit,
    onMute: (AppSession, Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item(key = "app-label") {
            Text(
                text = if (sessions.isEmpty()) {
                    "Nothing is playing. Apps show up here when they make sound."
                } else {
                    "Apps"
                },
                color = Mist,
                fontSize = if (sessions.isEmpty()) 18.sp else 13.sp,
            )
        }
        items(sessions, key = { "play:${deviceId}:${it.id}" }) { session ->
            val key = deviceId?.let { pageKey(it, session.id) }
            val level = key?.let { levels[it] } ?: session.volume.toFloat()
            val muted = key?.let { mutes[it] } ?: session.muted
            SessionRow(
                name = session.name,
                level = level,
                muted = muted,
                onLevel = { onLevel(session, it) },
                onMute = { onMute(session, !muted) },
            )
        }
    }
}

private fun syncRows(
    sessions: List<AppSession>,
    levels: MutableMap<String, Float>,
    mutes: MutableMap<String, Boolean>,
    memory: RowMemory,
    now: Long,
) {
    val live = sessions.map { it.id }.toSet()
    retainMissing(
        keys = (levels.keys + mutes.keys).toList(),
        live = { it in live },
        memory = memory,
        now = now,
    ) { key ->
        levels.remove(key)
        mutes.remove(key)
    }
    for (session in sessions) {
        if (session.id !in levels) levels[session.id] = session.volume.toFloat()
        if (session.id !in mutes) mutes[session.id] = session.muted
    }
}

private fun syncInputs(
    inputs: List<InputDevice>,
    levels: MutableMap<String, Float>,
    mutes: MutableMap<String, Boolean>,
    memory: RowMemory,
    now: Long,
) {
    val live = inputs.map { it.id }.toSet()
    retainMissing(
        keys = (levels.keys + mutes.keys).toList(),
        live = { it in live },
        memory = memory,
        now = now,
    ) { key ->
        levels.remove(key)
        mutes.remove(key)
    }
    for (input in inputs) {
        if (input.id !in levels) levels[input.id] = input.volume.toFloat()
        if (input.id !in mutes) mutes[input.id] = input.muted
    }
}

private fun retainMissing(
    keys: List<String>,
    live: (String) -> Boolean,
    memory: RowMemory,
    now: Long,
    drop: (String) -> Unit,
) {
    for (key in keys) {
        if (live(key)) {
            memory.notePresent(key)
        } else if (memory.noteMissing(key, now)) {
            memory.forget(key)
            drop(key)
        }
    }
}

private suspend fun dropWhenExpired(
    memory: RowMemory,
    stillMissing: (String) -> Boolean,
    drop: (String) -> Unit,
) {
    while (true) {
        val wait = memory.nextWait(SystemClock.elapsedRealtime()) ?: return
        delay(wait.coerceAtLeast(16L))
        coroutineContext.ensureActive()
        val now = SystemClock.elapsedRealtime()
        for (key in memory.dueKeys(now)) {
            if (stillMissing(key)) {
                memory.forget(key)
                drop(key)
            } else {
                memory.notePresent(key)
            }
        }
    }
}

private class RowMemory {
    private val misses = HashMap<String, Int>()
    private val missingSince = HashMap<String, Long>()

    fun notePresent(key: String) {
        forget(key)
    }

    fun noteMissing(key: String, now: Long): Boolean {
        val count = (misses[key] ?: 0) + 1
        misses[key] = count
        val since = missingSince.getOrPut(key) { now }
        return count >= MISS_UPDATES || now - since >= MISS_WINDOW_MS
    }

    fun dueKeys(now: Long): List<String> {
        return missingSince.filter { (_, since) -> now - since >= MISS_WINDOW_MS }.keys.toList()
    }

    fun nextWait(now: Long): Long? {
        val earliest = missingSince.values.minOrNull() ?: return null
        return (MISS_WINDOW_MS - (now - earliest)).coerceAtLeast(0L)
    }

    fun forget(key: String) {
        misses.remove(key)
        missingSince.remove(key)
    }

    private companion object {
        const val MISS_UPDATES = 3
        const val MISS_WINDOW_MS = 5_000L
    }
}

@Composable
private fun MicrophoneStrip(
    input: InputDevice?,
    pinned: List<InputDevice>,
    level: Float,
    muted: Boolean,
    onOpen: () -> Unit,
    onSwipe: (Float) -> Unit,
    onLevel: (Float) -> Unit,
    onMute: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .twoFingerSwipe(pinned.map { it.id } to input?.id, onSwipe = onSwipe),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clickable(onClick = onOpen),
            ) {
                Text("Microphone", color = Mist, fontSize = 13.sp)
                Text(
                    text = input?.name ?: "No microphone",
                    color = White,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (input != null) {
                Text(
                    text = level.toInt().toString(),
                    color = White,
                    fontSize = 14.sp,
                    textAlign = TextAlign.End,
                    modifier = Modifier.width(40.dp),
                )
                Spacer(Modifier.width(8.dp))
                Button(
                    onClick = onMute,
                    shape = RowShape,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (muted) Red else Line,
                        contentColor = White,
                    ),
                ) {
                    Text(if (muted) "Muted" else "Mute")
                }
            }
        }
        if (input != null) {
            Slider(
                value = level,
                onValueChange = onLevel,
                valueRange = 0f..100f,
                modifier = Modifier.fillMaxWidth(),
                colors = SliderDefaults.colors(
                    thumbColor = Red,
                    activeTrackColor = Red,
                    inactiveTrackColor = Line,
                ),
            )
        }
        if (pinned.isNotEmpty()) {
            val index = pinned.indexOfFirst { it.id == input?.id }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                pinned.forEachIndexed { dot, _ ->
                    val active = dot == index
                    Box(
                        modifier = Modifier
                            .padding(horizontal = 4.dp)
                            .size(if (active) 8.dp else 6.dp)
                            .background(if (active) Mist else Color(0xFF3A3A3A), CircleShape),
                    )
                }
            }
        }
    }
}

@Composable
private fun PageCue(pinned: List<OutputDevice>, currentId: String?) {
    val index = pinned.indexOfFirst { it.id == currentId }
    val label = if (index >= 0) pinned[index].name else "Not pinned"
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            pinned.forEachIndexed { dot, _ ->
                val active = dot == index
                Box(
                    modifier = Modifier
                        .size(if (active) 8.dp else 6.dp)
                        .background(if (active) Mist else Color(0xFF3A3A3A), CircleShape),
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = label,
            color = Color(0xFF5C5C5C),
            fontSize = 13.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SessionRow(
    name: String,
    level: Float,
    muted: Boolean,
    onLevel: (Float) -> Unit,
    onMute: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Black, RowShape)
            .border(1.dp, Line, RowShape)
            .padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = name,
                color = White,
                fontSize = 16.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = level.toInt().toString(),
                color = White,
                fontSize = 14.sp,
                textAlign = TextAlign.End,
                modifier = Modifier.width(40.dp),
            )
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = onMute,
                shape = RowShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (muted) Red else Line,
                    contentColor = White,
                ),
            ) {
                Text(if (muted) "Muted" else "Mute")
            }
        }
        Slider(
            value = level,
            onValueChange = onLevel,
            valueRange = 0f..100f,
            modifier = Modifier.fillMaxWidth(),
            colors = SliderDefaults.colors(
                thumbColor = Red,
                activeTrackColor = Red,
                inactiveTrackColor = Line,
            ),
        )
    }
}

@Composable
private fun MicCaptureRow(
    session: AppSession,
    level: Float,
    muted: Boolean,
    onLevel: (Float) -> Unit,
    onMute: (Boolean) -> Unit,
) {
    SessionRow(
        name = session.name,
        level = level,
        muted = muted,
        onLevel = onLevel,
        onMute = { onMute(!muted) },
    )
}

@Composable
private fun ReconnectLine(status: String) {
    if (status != "Reconnecting") return
    Text(
        text = "Reconnecting",
        color = White,
        fontSize = 18.sp,
        fontWeight = FontWeight.Bold,
        modifier = Modifier
            .fillMaxWidth()
            .background(Red, RowShape)
            .padding(horizontal = 12.dp, vertical = 8.dp),
    )
    Spacer(Modifier.height(8.dp))
}
