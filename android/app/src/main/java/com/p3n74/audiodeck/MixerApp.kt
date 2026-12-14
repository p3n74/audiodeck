package com.p3n74.audiodeck

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val Ink = Color(0xFF12140F)
private val Panel = Color(0xFF1C1F18)
private val Line = Color(0xFF34382E)
private val Amber = Color(0xFFE2B15A)
private val Cream = Color(0xFFF3EDE2)
private val Mist = Color(0xFFA39B8C)

@Composable
fun MixerApp() {
    val ui by DeckHub.ui.collectAsState()
    MaterialTheme(colorScheme = darkColorScheme(background = Ink, surface = Panel, primary = Amber, onPrimary = Ink, onSurface = Cream)) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Ink)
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
        Text("AudioDeck", color = Amber, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(8.dp))
        Text("Looking for your PC", color = Cream, fontSize = 36.sp, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(8.dp))
        Text("Scanning this network.", color = Mist, fontSize = 18.sp)
    }
}

@Composable
private fun ChoosePc(screen: DeckUi.Choose) {
    Column(modifier = Modifier.fillMaxSize()) {
        Text("Choose your PC", color = Cream, fontSize = 32.sp, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(6.dp))
        Text(
            text = screen.note.ifBlank { "Tap the computer that should stay linked." },
            color = if (screen.note.isBlank()) Mist else Amber,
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
                            .background(Panel, RoundedCornerShape(16.dp))
                            .clickable { DeckHub.choose(host) }
                            .padding(horizontal = 20.dp, vertical = 18.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(host.name, color = Cream, fontSize = 22.sp)
                            Text(host.ip, color = Mist, fontSize = 14.sp)
                        }
                        Text("Link", color = Amber, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@Composable
private fun Mixer(screen: DeckUi.Mixer) {
    var pickingDevice by remember { mutableStateOf(false) }
    var draggingId by remember { mutableStateOf<String?>(null) }
    var dragLevel by remember { mutableStateOf(0f) }
    val current = screen.devices.firstOrNull { it.isDefault } ?: screen.devices.firstOrNull()
    Column(modifier = Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Output", color = Mist, fontSize = 13.sp)
                Text(
                    text = current?.name ?: "No playback device",
                    color = Cream,
                    fontSize = 28.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.clickable(enabled = screen.devices.isNotEmpty()) { pickingDevice = true },
                )
            }
            Column(horizontalAlignment = Alignment.End) {
                val rtt = screen.rttMs?.let { "$it ms" } ?: ""
                Text(
                    text = listOf(screen.status, screen.hostName, rtt).filter { it.isNotBlank() }.joinToString("  ·  "),
                    color = Mist,
                    fontSize = 14.sp,
                )
                TextButton(onClick = { DeckHub.forget() }) {
                    Text("Forget", color = Amber)
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        if (screen.sessions.isEmpty()) {
            Text("Nothing is playing. Apps show up here when they make sound.", color = Mist, fontSize = 18.sp)
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(screen.sessions, key = { it.id }) { session ->
                    val shown = if (draggingId == session.id) dragLevel else session.volume.toFloat()
                    SessionRow(
                        session = session,
                        level = shown,
                        onLevel = { next ->
                            draggingId = session.id
                            dragLevel = next
                            DeckHub.setVolume(session.id, next.toInt())
                        },
                        onRelease = { draggingId = null },
                        onMute = { DeckHub.setMute(session.id, !session.muted) },
                    )
                }
            }
        }
    }
    if (pickingDevice) {
        AlertDialog(
            onDismissRequest = { pickingDevice = false },
            containerColor = Panel,
            title = { Text("Playback device", color = Cream) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    screen.devices.forEach { device ->
                        TextButton(
                            onClick = {
                                DeckHub.setDevice(device.id)
                                pickingDevice = false
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = if (device.isDefault) "${device.name}  ·  current" else device.name,
                                color = if (device.isDefault) Amber else Cream,
                                modifier = Modifier.fillMaxWidth(),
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
}

@Composable
private fun SessionRow(
    session: AppSession,
    level: Float,
    onLevel: (Float) -> Unit,
    onRelease: () -> Unit,
    onMute: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(Panel, RoundedCornerShape(16.dp))
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = session.name,
            color = Cream,
            fontSize = 18.sp,
            modifier = Modifier.width(160.dp),
        )
        Slider(
            value = level,
            onValueChange = onLevel,
            onValueChangeFinished = onRelease,
            valueRange = 0f..100f,
            modifier = Modifier.weight(1f),
            colors = SliderDefaults.colors(
                thumbColor = Amber,
                activeTrackColor = Amber,
                inactiveTrackColor = Line,
            ),
        )
        Text(
            text = level.toInt().toString(),
            color = Mist,
            fontSize = 14.sp,
            modifier = Modifier.width(36.dp),
        )
        Spacer(Modifier.width(8.dp))
        Button(
            onClick = onMute,
            colors = ButtonDefaults.buttonColors(
                containerColor = if (session.muted) Amber else Line,
                contentColor = if (session.muted) Ink else Cream,
            ),
        ) {
            Text(if (session.muted) "Muted" else "Mute")
        }
    }
}
