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

enum class KeyFontSizeMode(val prefValue: String, val baseSp: Float) {
    SMALL("small", 13.0f),
    MEDIUM("medium", 14.5f),
    LARGE("large", 16.0f);

    fun spForSymbolCount(count: Int): Float =
        if (count >= 4) (baseSp - 1.0f).coerceAtLeast(12.0f) else baseSp

    companion object {
        val DEFAULT: KeyFontSizeMode = MEDIUM

        fun fromPrefValue(value: String?): KeyFontSizeMode =
            entries.firstOrNull { it.prefValue == value } ?: DEFAULT
    }
}

enum class SpacebarSwipeMode(val prefValue: String) {
    SWITCH_LANGUAGE("switch_lang"),
    CURSOR_SCRUB("cursor_scrub"),
    BOTH_LONG_PRESS("both");

    companion object {
        val DEFAULT: SpacebarSwipeMode = SWITCH_LANGUAGE

        fun fromPrefValue(value: String?): SpacebarSwipeMode =
            entries.firstOrNull { it.prefValue == value } ?: DEFAULT
    }
}

enum class InputKeyboardMode(val prefValue: String, val badgeLabel: String) {
    NINE_GRID("nine_grid", "9格"),
    FULL_41("full_41", "41鍵");

    fun next(): InputKeyboardMode = when (this) {
        NINE_GRID -> FULL_41
        FULL_41 -> NINE_GRID
    }

    companion object {
        val DEFAULT: InputKeyboardMode = NINE_GRID

        // Legacy values (e.g. removed "big_20" 20/21-key mode) fall back
        // to nine-grid instead of crashing.
        fun fromPrefValue(value: String?): InputKeyboardMode =
            entries.firstOrNull { it.prefValue == value } ?: DEFAULT
    }
}

class ImePreferences(context: Context) {
    private val appContext = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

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

    var keyFontSizeMode: KeyFontSizeMode
        get() = KeyFontSizeMode.fromPrefValue(
            prefs.getString(KEY_KEY_FONT_SIZE, KeyFontSizeMode.DEFAULT.prefValue)
        )
        set(value) = prefs.edit().putString(KEY_KEY_FONT_SIZE, value.prefValue).apply()

    var showFiveToneBar: Boolean
        get() = prefs.getBoolean(KEY_SHOW_FIVE_TONE_BAR, false)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_FIVE_TONE_BAR, value).apply()

    var inputKeyboardMode: InputKeyboardMode
        get() {
            val saved = prefs.getString(KEY_INPUT_KEYBOARD_MODE, null)
            if (saved != null) return InputKeyboardMode.fromPrefValue(saved)
            return if (prefs.getBoolean(KEY_USE_FULL_KEYBOARD, false)) {
                InputKeyboardMode.FULL_41
            } else {
                InputKeyboardMode.NINE_GRID
            }
        }
        set(value) {
            prefs.edit()
                .putString(KEY_INPUT_KEYBOARD_MODE, value.prefValue)
                .putBoolean(KEY_USE_FULL_KEYBOARD, value == InputKeyboardMode.FULL_41)
                .apply()
            requestGoogleCloudBackup()
        }

    var useFullKeyboard: Boolean
        get() = inputKeyboardMode == InputKeyboardMode.FULL_41
        set(value) {
            inputKeyboardMode = if (value) InputKeyboardMode.FULL_41 else InputKeyboardMode.NINE_GRID
        }

    var fuzzyCorrectionEnabled: Boolean
        get() = prefs.getBoolean(KEY_FUZZY_CORRECTION, true)
        set(value) = prefs.edit().putBoolean(KEY_FUZZY_CORRECTION, value).apply()

    var enable41KeyAbbreviation: Boolean
        get() = prefs.getBoolean(KEY_ENABLE_41KEY_ABBREVIATION, true)
        set(value) {
            prefs.edit().putBoolean(KEY_ENABLE_41KEY_ABBREVIATION, value).apply()
            requestGoogleCloudBackup()
        }

    var swipeInputEnabled: Boolean
        get() = prefs.getBoolean(KEY_SWIPE_INPUT, true)
        set(value) = prefs.edit().putBoolean(KEY_SWIPE_INPUT, value).apply()

    var latencyDiagnosticsEnabled: Boolean
        get() = prefs.getBoolean(KEY_LATENCY_DIAGNOSTICS, true)
        set(value) = prefs.edit().putBoolean(KEY_LATENCY_DIAGNOSTICS, value).apply()

    var adaptiveHitboxEnabled: Boolean
        get() = prefs.getBoolean(KEY_ADAPTIVE_HITBOX, true)
        set(value) = prefs.edit().putBoolean(KEY_ADAPTIVE_HITBOX, value).apply()

    var touchOffsetCalibrationEnabled: Boolean
        get() = prefs.getBoolean(KEY_TOUCH_OFFSET_CALIBRATION, true)
        set(value) = prefs.edit().putBoolean(KEY_TOUCH_OFFSET_CALIBRATION, value).apply()

    var autoSegment: Boolean
        get() = prefs.getBoolean(KEY_AUTO_SEGMENT, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_SEGMENT, value).apply()

    var undoCommitOnBackspace: Boolean
        get() = prefs.getBoolean(KEY_UNDO_COMMIT_BACKSPACE, false)
        set(value) = prefs.edit().putBoolean(KEY_UNDO_COMMIT_BACKSPACE, value).apply()

    var showNextWordAssociations: Boolean
        get() {
            // One-time reset (2026-12-29): default became off after the
            // user reported useless recommendations, but an old stored
            // true survived upgrades and kept showing them. Force off
            // once; re-enabling in settings afterwards sticks.
            if (!prefs.getBoolean(KEY_NEXT_WORD_ASSOC_RESET_DONE, false)) {
                prefs.edit()
                    .putBoolean(KEY_SHOW_NEXT_WORD_ASSOCIATIONS, false)
                    .putBoolean(KEY_NEXT_WORD_ASSOC_RESET_DONE, true)
                    .apply()
                return false
            }
            return prefs.getBoolean(KEY_SHOW_NEXT_WORD_ASSOCIATIONS, false)
        }
        set(value) {
            prefs.edit().putBoolean(KEY_SHOW_NEXT_WORD_ASSOCIATIONS, value).apply()
            requestGoogleCloudBackup()
        }

    var spacebarSwipeMode: SpacebarSwipeMode
        get() = SpacebarSwipeMode.fromPrefValue(
            prefs.getString(KEY_SPACEBAR_SWIPE_MODE, SpacebarSwipeMode.DEFAULT.prefValue)
        )
        set(value) {
            prefs.edit().putString(KEY_SPACEBAR_SWIPE_MODE, value.prefValue).apply()
            requestGoogleCloudBackup()
        }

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

    var hitboxInsetPercent: Int
        get() = prefs.getInt(KEY_HITBOX_INSET_PERCENT, DEFAULT_HITBOX_INSET_PERCENT)
            .coerceIn(0, MAX_HITBOX_INSET_PERCENT)
        set(value) {
            prefs.edit()
                .putInt(KEY_HITBOX_INSET_PERCENT, value.coerceIn(0, MAX_HITBOX_INSET_PERCENT))
                .apply()
            requestGoogleCloudBackup()
        }

    fun bumpLexiconVersion() {
        val next = prefs.getLong(KEY_LEXICON_VERSION, 0L) + 1L
        prefs.edit().putLong(KEY_LEXICON_VERSION, next).apply()
        requestGoogleCloudBackup()
    }

    /**
     * Notifies Android's native BackupManager so Auto Backup schedules an encrypted
     * cloud sync of `user_lexicon.json` and `sharedpref` via Google Play Services,
     * without requiring INTERNET permission inside the IME itself.
     */
    fun requestGoogleCloudBackup() {
        runCatching {
            android.app.backup.BackupManager(appContext).dataChanged()
        }
    }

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


    var dictLoadedCount: Int
        get() = prefs.getInt(KEY_DICT_LOADED_COUNT, 0)
        set(value) {
            prefs.edit().putInt(KEY_DICT_LOADED_COUNT, value).apply()
        }

    var dictLastError: String?
        get() = prefs.getString(KEY_DICT_LAST_ERROR, null)
        set(value) {
            prefs.edit().putString(KEY_DICT_LAST_ERROR, value).apply()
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
        const val DEFAULT_HITBOX_INSET_PERCENT = 5
        const val MAX_HITBOX_INSET_PERCENT = 20
        private const val MAX_RECENT_EMOJIS = 14
        private const val PREFS_NAME = "zhuyin9grid_ime_prefs"
        const val KEY_LAYOUT_PRESET = "zhuyin_layout_preset"
        const val KEY_THEME_PRESET = "keyboard_theme_preset"
        const val KEY_KEY_FONT_SIZE = "keyboard_key_font_size"
        const val KEY_SHOW_FIVE_TONE_BAR = "show_five_tone_bar"
        const val KEY_USE_FULL_KEYBOARD = "use_full_keyboard"
        const val KEY_INPUT_KEYBOARD_MODE = "input_keyboard_mode"
        const val KEY_FUZZY_CORRECTION = "fuzzy_correction_enabled"
        const val KEY_ENABLE_41KEY_ABBREVIATION = "enable_41key_abbreviation"
        const val KEY_SWIPE_INPUT = "swipe_input_enabled"
        const val KEY_LATENCY_DIAGNOSTICS = "latency_diagnostics_enabled"
        const val KEY_ADAPTIVE_HITBOX = "adaptive_hitbox_enabled"
        const val KEY_TOUCH_OFFSET_CALIBRATION = "touch_offset_calibration_enabled"
        const val KEY_HITBOX_INSET_PERCENT = "hitbox_inset_percent"
        const val KEY_AUTO_SEGMENT = "auto_segment"
        const val KEY_UNDO_COMMIT_BACKSPACE = "undo_commit_on_backspace"
        const val KEY_SHOW_NEXT_WORD_ASSOCIATIONS = "show_next_word_associations"
        const val KEY_NEXT_WORD_ASSOC_RESET_DONE = "next_word_assoc_reset_done_20261229"
        const val KEY_SPACEBAR_SWIPE_MODE = "spacebar_swipe_mode"
        const val KEY_HAPTIC_ENABLED = "haptic_enabled"
        const val KEY_HEIGHT_MODE = "keyboard_height_mode"
        const val KEY_EXTRA_BOTTOM_PADDING_DP = "extra_bottom_padding_dp"
        const val KEY_LEXICON_VERSION = "user_lexicon_version"
        const val KEY_DICT_LOADED_COUNT = "dict_loaded_count"
        const val KEY_DICT_LAST_ERROR = "dict_last_error"
        private const val KEY_RECENT_EMOJIS = "recent_emojis"
    }
}
