package ru.forum.adbfastboottool

import android.app.UiModeManager
import android.content.Context
import android.os.Build
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.edit

internal object AppTheme {
    const val PREFS_NAME = "settings"
    const val MODE_FOLLOW_SYSTEM = "system"
    const val MODE_DARK = "dark"
    const val MODE_WHITE = "white"

    private const val PREF_THEME_MODE = "ui_theme_mode"
    private const val PREF_LEGACY_LIGHT_MODE_ENABLED = "ui_light_mode_enabled"

    fun selectedMode(context: Context): String {
        val preferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        preferences.getString(PREF_THEME_MODE, null)?.let { stored ->
            if (stored == MODE_FOLLOW_SYSTEM || stored == MODE_DARK || stored == MODE_WHITE) {
                return stored
            }
        }

        val migrated = if (preferences.contains(PREF_LEGACY_LIGHT_MODE_ENABLED)) {
            if (preferences.getBoolean(PREF_LEGACY_LIGHT_MODE_ENABLED, false)) MODE_WHITE else MODE_DARK
        } else {
            MODE_FOLLOW_SYSTEM
        }
        if (preferences.contains(PREF_LEGACY_LIGHT_MODE_ENABLED)) {
            preferences.edit {
                putString(PREF_THEME_MODE, migrated)
                remove(PREF_LEGACY_LIGHT_MODE_ENABLED)
            }
        }
        return migrated
    }

    fun applySaved(context: Context) {
        val selected = selectedMode(context)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val uiModeManager = context.getSystemService(UiModeManager::class.java)
            if (uiModeManager != null) {
                uiModeManager.setApplicationNightMode(when (selected) {
                    MODE_DARK -> UiModeManager.MODE_NIGHT_YES
                    MODE_WHITE -> UiModeManager.MODE_NIGHT_NO
                    else -> UiModeManager.MODE_NIGHT_AUTO
                })
                if (AppCompatDelegate.getDefaultNightMode() != AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM) {
                    AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
                }
                return
            }
        }

        val mode = when (selected) {
            MODE_DARK -> AppCompatDelegate.MODE_NIGHT_YES
            MODE_WHITE -> AppCompatDelegate.MODE_NIGHT_NO
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        }
        if (AppCompatDelegate.getDefaultNightMode() != mode) {
            AppCompatDelegate.setDefaultNightMode(mode)
        }
    }

    fun setMode(context: Context, mode: String) {
        if (mode != MODE_FOLLOW_SYSTEM && mode != MODE_DARK && mode != MODE_WHITE) return
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit {
            putString(PREF_THEME_MODE, mode)
            remove(PREF_LEGACY_LIGHT_MODE_ENABLED)
        }
        applySaved(context)
    }
}
