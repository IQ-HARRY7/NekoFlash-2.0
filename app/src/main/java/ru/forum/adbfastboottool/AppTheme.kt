package ru.forum.adbfastboottool

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.edit

internal object AppTheme {
    const val PREFS_NAME = "settings"
    const val PREF_LIGHT_MODE_ENABLED = "ui_light_mode_enabled"

    fun isLightModeEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(PREF_LIGHT_MODE_ENABLED, false)

    fun applySaved(context: Context) {
        val mode = if (isLightModeEnabled(context)) {
            AppCompatDelegate.MODE_NIGHT_NO
        } else {
            AppCompatDelegate.MODE_NIGHT_YES
        }
        if (AppCompatDelegate.getDefaultNightMode() != mode) {
            AppCompatDelegate.setDefaultNightMode(mode)
        }
    }

    fun setLightMode(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit {
            putBoolean(PREF_LIGHT_MODE_ENABLED, enabled)
        }
        applySaved(context)
    }
}
