package com.zhuyin9grid.ime

import android.content.Context

/**
 * Process-wide singleton ensuring [MainActivity] and [Zhuyin9GridImeService]
 * share a single [SqliteDictStore], [UserDictionaryStore], and [ZhuyinEngine] instance
 * with zero duplicate dictionary loading.
 */
object ZhuyinEngineHolder {

    private val lock = Any()

    @Volatile
    private var dictStoreInstance: SqliteDictStore? = null

    @Volatile
    private var userStoreInstance: UserDictionaryStore? = null

    @Volatile
    private var engineInstance: ZhuyinEngine? = null

    @Volatile
    private var touchOffsetCalibratorInstance: TouchOffsetCalibrator? = null

    fun getTouchOffsetCalibrator(context: Context): TouchOffsetCalibrator {
        touchOffsetCalibratorInstance?.let { return it }
        synchronized(lock) {
            touchOffsetCalibratorInstance?.let { return it }
            return TouchOffsetCalibrator(context.applicationContext).also {
                touchOffsetCalibratorInstance = it
            }
        }
    }

    fun getDictStore(context: Context): SqliteDictStore {
        dictStoreInstance?.let { return it }
        synchronized(lock) {
            dictStoreInstance?.let { return it }
            return SqliteDictStore(context.applicationContext).also { dictStoreInstance = it }
        }
    }

    fun getUserStore(context: Context): UserDictionaryStore {
        userStoreInstance?.let { return it }
        synchronized(lock) {
            userStoreInstance?.let { return it }
            val appCtx = context.applicationContext
            val prefs = ImePreferences(appCtx)
            // Async initial load: the IME service first touches this on the
            // main thread in onCreate, and parsing the personal lexicon
            // JSON there is a startup hitch. Mutations before the load
            // finishes merge safely and saves are suppressed until then.
            return UserDictionaryStore(
                context = appCtx,
                onExternalMutation = { prefs.bumpLexiconVersion() },
                loadSynchronously = false
            ).also { userStoreInstance = it }
        }
    }

    fun getEngine(context: Context): ZhuyinEngine {
        engineInstance?.let { return it }
        synchronized(lock) {
            engineInstance?.let { return it }
            val appCtx = context.applicationContext
            val prefs = ImePreferences(appCtx)
            val dictStore = getDictStore(appCtx)
            val userStore = getUserStore(appCtx)
            return ZhuyinEngine(
                userFreqStore = userStore,
                initialLayout = effectiveDecoderLayout(
                    prefs.inputKeyboardMode, prefs.layoutPreset
                ),
                dictLookup = dictStore
            ).also { engineInstance = it }
        }
    }

    /**
     * The layout the decoder must use for [mode]. In 21-key (BIG_20) mode
     * this is always [ZhuyinLayoutPreset.BIG_20_INTUITIVE], regardless of
     * the saved nine-grid [nineGridPreset]: decoding 21-key codes (incl.
     * the 21st key 'K' = ㄖ/ㄥ) with a nine-grid layout matches nothing
     * and surfaces as raw primary symbols with no candidates. Every code
     * path that (re)binds the engine or the dict grid column must go
     * through here instead of using the nine-grid preset directly.
     */
    fun effectiveDecoderLayout(
        mode: InputKeyboardMode,
        nineGridPreset: ZhuyinLayoutPreset
    ): ZhuyinLayoutPreset = if (mode == InputKeyboardMode.BIG_20) {
        ZhuyinLayoutPreset.BIG_20_INTUITIVE
    } else {
        nineGridPreset
    }

    /**
     * Maps a [ZhuyinLayoutPreset] to the `meta.layout` identifier stored in `zhuyin_dict.db`.
     */
    fun layoutMetaId(preset: ZhuyinLayoutPreset): String = when (preset) {
        ZhuyinLayoutPreset.HTC_TOUCHPAL_11 -> "HTC_11"
        // 21-key pairing change: new meta id forces a fresh dict encoding
        // column; old columns are abandoned, prefValue stays
        // "big_20_intuitive". V3 (2026-12-29): the first 21-key build
        // could leave devices with a grid_code_big_21_v2 column created
        // while the decoder was mis-bound to the nine-grid preset, so
        // force one clean rebuild under a new column name. Personal
        // learning (user_lexicon.json) is untouched.
        ZhuyinLayoutPreset.BIG_20_INTUITIVE -> "BIG_21_V3"
        else -> preset.prefValue.uppercase()
    }
}
