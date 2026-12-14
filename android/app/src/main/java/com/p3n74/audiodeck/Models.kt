package com.p3n74.audiodeck

import kotlinx.coroutines.flow.MutableStateFlow

data class FoundHost(
    val id: String,
    val name: String,
    val ip: String,
    val port: Int,
)

data class OutputDevice(
    val id: String,
    val name: String,
    val isDefault: Boolean,
)

data class AppSession(
    val id: String,
    val name: String,
    val volume: Int,
    val muted: Boolean,
)

data class InputDevice(
    val id: String,
    val name: String,
    val isDefault: Boolean,
    val volume: Int,
    val muted: Boolean,
)

sealed interface DeckUi {
    data object Scanning : DeckUi

    data class Choose(
        val hosts: List<FoundHost>,
        val note: String,
    ) : DeckUi

    data class Mixer(
        val hostName: String,
        val status: String,
        val rttMs: Long?,
        val devices: List<OutputDevice>,
        val sessions: List<AppSession>,
        val inputs: List<InputDevice>,
        val captures: List<AppSession>,
    ) : DeckUi
}

object DeckHub {
    val ui = MutableStateFlow<DeckUi>(DeckUi.Scanning)

    @Volatile var choose: (FoundHost) -> Unit = {}
    @Volatile var forget: () -> Unit = {}
    @Volatile var setVolume: (String, Int, String) -> Unit = { _, _, _ -> }
    @Volatile var setMute: (String, Boolean, String) -> Unit = { _, _, _ -> }
    @Volatile var setDevice: (String) -> Unit = {}
    @Volatile var setInput: (String) -> Unit = {}
    @Volatile var setInputVolume: (String, Int) -> Unit = { _, _ -> }
    @Volatile var setInputMute: (String, Boolean) -> Unit = { _, _ -> }
    @Volatile var setCaptureVolume: (String, Int) -> Unit = { _, _ -> }
    @Volatile var setCaptureMute: (String, Boolean) -> Unit = { _, _ -> }
}
