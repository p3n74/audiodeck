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
    ) : DeckUi
}

object DeckHub {
    val ui = MutableStateFlow<DeckUi>(DeckUi.Scanning)

    @Volatile var choose: (FoundHost) -> Unit = {}
    @Volatile var forget: () -> Unit = {}
    @Volatile var setVolume: (String, Int) -> Unit = { _, _ -> }
    @Volatile var setMute: (String, Boolean) -> Unit = { _, _ -> }
    @Volatile var setDevice: (String) -> Unit = {}
}
