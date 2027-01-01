package com.example.usb

import android.content.Context

/**
 * Persists the user's WPS preference for v1.50.
 * WPS enrollment (PBC / PIN) is not active yet in v1.50.
 */
object WpsPreferences {
    const val PREFS_NAME = "usb_switcher_wps_prefs"
    const val KEY_WPS_ENABLED = "wps_enabled"

    fun isWpsEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_WPS_ENABLED, false)

    fun setWpsEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_WPS_ENABLED, enabled)
            .apply()
    }
}
