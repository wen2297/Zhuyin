package com.zhuyin9grid.ime

import android.content.Context
import android.content.SharedPreferences

enum class KeyboardHeightMode(val prefValue: String, val keyHeightDp: Int) {
    COMPACT("compact", 48),
    NORMAL("normal", 54),
    TALL("tall", 62);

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

    var layoutPreset: ZhuyinLayoutPreset
        get() = ZhuyinLayoutPreset.fromPrefValue(
            prefs.getString(KEY_LAYOUT_PRESET, ZhuyinLayoutPreset.DEFAULT.prefValue)
        )
        set(value) = prefs.edit().putString(KEY_LAYOUT_PRESET, value.prefValue).apply()

    var themePreset: KeyboardThemePreset
        get() = KeyboardThemePreset.fromPrefValue(
            prefs.getString(KEY_THEME_PRESET, KeyboardThemePreset.DEFAULT.prefValue)
        )
        set(value) = prefs.edit().putString(KEY_THEME_PRESET, value.prefValue).apply()

    var keyCapStyle: KeyCapStyle
        get() = KeyCapStyle.fromPrefValue(
            prefs.getString(KEY_KEYCAP_STYLE, KeyCapStyle.DEFAULT.prefValue)
        )
        set(value) = prefs.edit().putString(KEY_KEYCAP_STYLE, value.prefValue).apply()

    var showFiveToneBar: Boolean
        get() = prefs.getBoolean(KEY_SHOW_FIVE_TONE_BAR, false)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_FIVE_TONE_BAR, value).apply()

    var autoSegment: Boolean
        get() = prefs.getBoolean(KEY_AUTO_SEGMENT, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_SEGMENT, value).apply()

    var hapticEnabled: Boolean
        get() = prefs.getBoolean(KEY_HAPTIC_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_HAPTIC_ENABLED, value).apply()

    var keyboardHeightMode: KeyboardHeightMode
        get() = KeyboardHeightMode.fromPrefValue(
            prefs.getString(KEY_HEIGHT_MODE, KeyboardHeightMode.NORMAL.prefValue)
        )
        set(value) = prefs.edit().putString(KEY_HEIGHT_MODE, value.prefValue).apply()

    var extraBottomPaddingDp: Int
        get() = prefs.getInt(KEY_EXTRA_BOTTOM_PADDING_DP, 0).coerceIn(0, MAX_EXTRA_BOTTOM_PADDING_DP)
        set(value) = prefs.edit()
            .putInt(KEY_EXTRA_BOTTOM_PADDING_DP, value.coerceIn(0, MAX_EXTRA_BOTTOM_PADDING_DP))
            .apply()

    fun getRecentEmojis(): List<String> {
        val raw = prefs.getString(KEY_RECENT_EMOJIS, "") ?: ""
        if (raw.isEmpty()) return emptyList()
        return raw.split('\u001F').filter { it.isNotEmpty() }
    }

    fun recordRecentEmoji(emoji: String) {
        val current = getRecentEmojis().toMutableList()
        current.remove(emoji)
        current.add(0, emoji)
        if (current.size > MAX_RECENT_EMOJIS) {
            current.subList(MAX_RECENT_EMOJIS, current.size).clear()
        }
        prefs.edit().putString(KEY_RECENT_EMOJIS, current.joinToString("\u001F")).apply()
    }

    fun createUserFrequencyStore(): UserFrequencyStore = object : UserFrequencyStore {
        private val unigramCache = HashMap<String, Int>()
        private val bigramCache = HashMap<String, Int>()

        init {
            for ((key, value) in userFreqPrefs.all) {
                val count = value as? Int ?: continue
                if (count <= 0) continue
                when {
                    key.startsWith("U|") -> unigramCache[key] = count
                    key.startsWith("B|") -> bigramCache[key] = count
                }
            }
        }

        override val hasUnigrams: Boolean get() = unigramCache.isNotEmpty()
        override val hasBigrams: Boolean get() = bigramCache.isNotEmpty()

        override fun getUnigramCount(word: String, zhuyin: String): Int =
            if (unigramCache.isEmpty()) 0 else (unigramCache["U|$word|$zhuyin"] ?: 0)

        override fun incrementUnigramCount(word: String, zhuyin: String): Int {
            val key = "U|$word|$zhuyin"
            val next = (unigramCache[key] ?: 0) + 1
            unigramCache[key] = next
            userFreqPrefs.edit().putInt(key, next).apply()
            return next
        }

        override fun getBigramCount(prevWord: String, nextWord: String): Int =
            if (bigramCache.isEmpty()) 0 else (bigramCache["B|$prevWord>$nextWord"] ?: 0)

        override fun incrementBigramCount(prevWord: String, nextWord: String): Int {
            val key = "B|$prevWord>$nextWord"
            val next = (bigramCache[key] ?: 0) + 1
            bigramCache[key] = next
            userFreqPrefs.edit().putInt(key, next).apply()
            return next
        }
    }

    fun registerOnPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener
    ) {
        prefs.registerOnSharedPreferenceChangeListener(listener)
    }

    fun unregisterOnPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener
    ) {
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
    }

    companion object {
        const val MAX_EXTRA_BOTTOM_PADDING_DP = 32
        private const val MAX_RECENT_EMOJIS = 14
        private const val PREFS_NAME = "zhuyin9grid_ime_prefs"
        private const val USER_FREQ_PREFS_NAME = "zhuyin9grid_user_freq"
        const val KEY_LAYOUT_PRESET = "zhuyin_layout_preset"
        const val KEY_THEME_PRESET = "keyboard_theme_preset"
        const val KEY_KEYCAP_STYLE = "keyboard_keycap_style"
        const val KEY_SHOW_FIVE_TONE_BAR = "show_five_tone_bar"
        const val KEY_AUTO_SEGMENT = "auto_segment"
        const val KEY_HAPTIC_ENABLED = "haptic_enabled"
        const val KEY_HEIGHT_MODE = "keyboard_height_mode"
        const val KEY_EXTRA_BOTTOM_PADDING_DP = "extra_bottom_padding_dp"
        private const val KEY_RECENT_EMOJIS = "recent_emojis"
    }
}
