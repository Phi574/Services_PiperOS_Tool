package com.piperostool.services

import android.content.Context
import androidx.core.content.edit

internal object RuntimeLog {
    private const val PREFS = "services_runtime_log"
    private const val KEY_EVENTS = "events"

    @Synchronized
    fun add(context: Context, event: String) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val lines = prefs.getString(KEY_EVENTS, "").orEmpty().lineSequence().filter(String::isNotBlank).toMutableList()
        val stamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
        lines += "$stamp  $event"
        prefs.edit { putString(KEY_EVENTS, lines.takeLast(60).joinToString("\n")) }
    }

    fun read(context: Context): String = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        .getString(KEY_EVENTS, "Chưa có tiến trình được ghi nhận.").orEmpty()
}
