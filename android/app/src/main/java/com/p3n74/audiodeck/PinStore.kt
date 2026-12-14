package com.p3n74.audiodeck

import android.content.Context

class PinStore(context: Context, private val key: String = OUTPUTS) {
    private val prefs = context.getSharedPreferences("audiodeck.pins", Context.MODE_PRIVATE)

    fun load(): List<String> {
        return prefs.getString(key, null)
            .orEmpty()
            .split('\n')
            .filter { it.isNotBlank() }
    }

    fun save(ids: List<String>) {
        prefs.edit().putString(key, ids.joinToString("\n")).apply()
    }

    companion object {
        private const val OUTPUTS = "ids"
        const val INPUTS = "input-ids"
    }
}
