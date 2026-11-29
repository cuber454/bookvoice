package com.cuber.bookvoice

import android.content.Context

internal object ReadingPowerPrefs {
    const val KEY_SILENT_KEEPALIVE = "silent_keepalive"
    const val KEY_SILENT_LEVEL = "silent_level"
    const val SILENT_LEVEL_DEFAULT = 1
    const val KEY_PAUSE_ON_SCREEN = "pause_on_screen"
    const val KEY_PAUSE_FACE_DOWN = "pause_face_down"

    fun silentKeepAlive(c: Context): Boolean = prefs(c).getBoolean(KEY_SILENT_KEEPALIVE, false)

    fun silentLevel(c: Context): Int = prefs(c).getInt(KEY_SILENT_LEVEL, SILENT_LEVEL_DEFAULT)

    fun pauseOnScreen(c: Context): Boolean = prefs(c).getBoolean(KEY_PAUSE_ON_SCREEN, false)

    fun pauseFaceDown(c: Context): Boolean = prefs(c).getBoolean(KEY_PAUSE_FACE_DOWN, false)

    private fun prefs(c: Context) = c.getSharedPreferences("reader", Context.MODE_PRIVATE)
}
