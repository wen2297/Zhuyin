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
     * The layout the decoder must use: always the saved nine-grid preset.
     * (41-key mode decodes exact symbols and shares the nine-grid dict
     * column; the removed 20/21-key mode no longer overrides this.)
     */
    fun effectiveDecoderLayout(
        @Suppress("UNUSED_PARAMETER") mode: InputKeyboardMode,
        nineGridPreset: ZhuyinLayoutPreset
    ): ZhuyinLayoutPreset = nineGridPreset

    /**
     * Maps a [ZhuyinLayoutPreset] to the `meta.layout` identifier stored in `zhuyin_dict.db`.
     */
    fun layoutMetaId(preset: ZhuyinLayoutPreset): String = when (preset) {
        ZhuyinLayoutPreset.HTC_TOUCHPAL_11 -> "HTC_11"
        else -> preset.prefValue.uppercase()
    }
}
