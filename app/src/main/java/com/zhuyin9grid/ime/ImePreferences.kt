package com.zhuyin9grid.ime

import android.content.Context
import android.content.SharedPreferences

enum class KeyboardHeightMode(val prefValue: String, val keyHeightDp: Int) {
    COMPACT("compact", 48),
    NORMAL("normal", 56),
    TALL("tall", 64);

    companion object {
        fun fromPrefValue(value: String?): KeyboardHeightMode =
            entries.firstOrNull { it.prefValue == value } ?: NORMAL
    }
}

class ImePreferences(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val userFreqPrefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(USER_FREQ_PREFS_NAME, Context.MODE_PRIVATE)

    var hapticEnabled: Boolean
        get() = prefs.getBoolean(KEY_HAPTIC_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_HAPTIC_ENABLED, value).apply()

    var keyboardHeightMode: KeyboardHeightMode
        get() = KeyboardHeightMode.fromPrefValue(prefs.getString(KEY_HEIGHT_MODE, KeyboardHeightMode.NORMAL.prefValue))
        set(value) = prefs.edit().putString(KEY_HEIGHT_MODE, value.prefValue).apply()

    fun createUserFrequencyStore(): UserFrequencyStore = object : UserFrequencyStore {
        override fun getBoostCount(key: String): Int = userFreqPrefs.getInt(key, 0)

        override fun incrementBoostCount(key: String): Int {
            val next = userFreqPrefs.getInt(key, 0) + 1
            userFreqPrefs.edit().putInt(key, next).apply()
            return next
        }
    }

    companion object {
        private const val PREFS_NAME = "zhuyin9grid_ime_prefs"
        private const val USER_FREQ_PREFS_NAME = "zhuyin9grid_user_freq"
        private const val KEY_HAPTIC_ENABLED = "haptic_enabled"
        private const val KEY_HEIGHT_MODE = "keyboard_height_mode"
    }
}
