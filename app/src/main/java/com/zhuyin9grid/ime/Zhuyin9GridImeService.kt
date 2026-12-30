package com.zhuyin9grid.ime

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Typeface
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Tracks active pointer ids on one key so overlapping fingers during rapid
 * typing each register exactly once. Standard View click handling only
 * reliably delivers the first pointer; ACTION_POINTER_DOWN/UP for a second
 * finger landing before the first lifts were previously dropped, losing
 * keystrokes when typing fast.
 */
internal class MultiTouchTapTracker {
    private val activeIds = mutableSetOf<Int>()

    /** Returns true when this down should fire the key action. */
    fun onDown(pointerId: Int): Boolean = activeIds.add(pointerId)

    /** Returns true when no pointers remain on the key. */
    fun onUp(pointerId: Int): Boolean {
        activeIds.remove(pointerId)
        return activeIds.isEmpty()
    }

    fun reset() = activeIds.clear()
    val isActive: Boolean get() = activeIds.isNotEmpty()
}

class Zhuyin9GridImeService : InputMethodService() {

    private enum class KeyboardMode {
        ZHUYIN,
        SYMBOLS,
        ABC,
        EMOJI
    }

    private enum class EmojiTab {
        EMOJI,
        KAOMOJI,
        SYMBOLS
    }

    private enum class ShiftState {
        OFF,
        SINGLE_UPPER,
        CAPS_LOCK
    }

    private lateinit var prefs: ImePreferences
    private lateinit var dictStore: SqliteDictStore
    private lateinit var userDictStore: UserDictionaryStore
    private lateinit var touchOffsetCalibrator: TouchOffsetCalibrator
    private lateinit var engine: ZhuyinEngine
    private val translateHelper = OfflineTranslateHelper()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var layoutRebuildJob: Job? = null
    private var queryJob: Job? = null
    private var fuzzyFollowUpJob: Job? = null
    private var associationJob: Job? = null

    // All engine queries run on ONE thread: rapid typing must never stack
    // up parallel stale decodes competing for CPU/SQLite. A queued query
    // whose generation is already stale is skipped without computing.
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val queryDispatcher = Dispatchers.Default.limitedParallelism(1)

    // Serializes all personal learning writes and undo rollbacks in strict FIFO
    // order so an immediate undo-commit Backspace can never outrun its learn.
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val learningDispatcher = Dispatchers.Default.limitedParallelism(1)

    // Idle next-key prefetch runs on its own background-priority thread so
    // speculative work never queues ahead of a real keystroke query on
    // queryDispatcher, and never competes at foreground priority.
    private val prefetchExecutor = java.util.concurrent.Executors
        .newSingleThreadExecutor { r ->
            Thread(r, "zhuyin-prefetch").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        }
    private val prefetchDispatcher = prefetchExecutor.asCoroutineDispatcher()
    private var prefetchJob: Job? = null

    private data class LastCommitUndo(
        val committedText: String,
        val previousRawTokens: List<InputToken>,
        val previousLockedReading: String?,
        val learnedSegments: List<DictEntry>,
        val learnedPrevWord: String?,
        val learnedPrev2Word: String?,
        val learnedWeight: Int,
        val isAssociation: Boolean = false
    )

    private data class QueryRequest(
        val gen: Long,
        val snapshotTokens: List<InputToken>,
        val snapshotLocked: String?,
        val snapshotPrev: String?,
        val snapshotPrev2: String?,
        val snapshotPrevContext: String,
        val snapshotAutoSeg: Boolean,
        val snapshotFuzzy: Boolean,
        val snapshotFullKb: Boolean,
        val deferFuzzy: Boolean,
        val snapshotAbbr41: Boolean = true
    )

    private val cachedTextBeforeCursor = StringBuilder(MAX_CACHED_CONTEXT_CHARS)
    private var pendingInternalCursorEvents: Int = 0
    private var lastCommitUndo: LastCommitUndo? = null
    private val predictedNextKeyIds = HashSet<String>()
    private var canvasFullZhuyin: KeyboardCanvasView? = null
    private val queryScheduler = ConflatedQueryScheduler<QueryRequest> { req, onComplete ->
        executeConflatedQuery(req, onComplete)
    }
    private var associationGeneration: Long = 0L
    private var lastKeystrokeNs: Long = 0L
    private var lastEnterIconRes: Int = -1
    private var lastEnterIconTint: Int = 0
    private var lastEmojiToggleActive: Boolean? = null
    private var lastEmojiToggleTint: Int = 0
    private var lastKeyboardToggleState: String? = null

    // Deferred dictionary load: started after the first frame (or a short
    // fallback delay) so DB open / derived build / neural load never
    // compete with inflating and drawing the keyboard.
    private var dictionaryLoadStarted: Boolean = false
    private val dictionaryLoadFallback = Runnable { startDictionaryLoad() }
    private var queryGeneration: Long = 0L
    private var isQueryPending: Boolean = false
    private var rerankJob: Job? = null
    private var onnxReranker: OnnxReranker? = null
    private var lastComposingTextSent: String? = null
    private var lexiconDirtyForBackup: Boolean = false

    private var themedContext: Context? = null
    private var activePalette: KeyboardThemePalette? = null
    private var rootView: View? = null
    private var keyboardBody: View? = null
    private val tmpInsetsLoc = IntArray(2)

    private var barComposingStrip: HorizontalScrollView? = null
    private var containerComposingReadings: LinearLayout? = null
    private var barTopIdle: View? = null
    private var barTopComposing: View? = null
    private var btnEmojiToggle: ImageView? = null
    private var btnTranslateToggle: ImageView? = null
    private var btnVoiceToggle: ImageView? = null
    private var voiceController: VoiceDictationController? = null
    private var btnTopLang: ImageView? = null
    private var dividerToolbarGroup: View? = null
    private var lastLangToggleActive: Boolean? = null
    private var lastLangToggleTint: Int = 0
    private var btnKeyboardToggle: TextView? = null
    private var btnOpenSettings: ImageView? = null
    private var btnHideKeyboard: ImageView? = null
    private var btnAssocEmoji: ImageView? = null
    private var btnExpandCandidates: ImageView? = null
    private var barCandidateAction: View? = null
    private var tvCandActionWord: TextView? = null
    private var btnCandDemote: TextView? = null
    private var btnCandDeleteUser: TextView? = null
    private var btnCandCancel: TextView? = null
    private var pendingActionWord: String? = null
    private var activeEditIndex: Int? = null
    private var activeEditSentence: Candidate? = null
    private var editPositionCandidates: List<Candidate> = emptyList()
    private val composingCharPool = mutableListOf<TextView>()
    private var composingCharDivider: View? = null

    private var barTranslate: View? = null
    private var btnTrZhEn: TextView? = null
    private var btnTrEnZh: TextView? = null
    private var btnTrZhJa: TextView? = null
    private var btnTrExecute: TextView? = null
    private var barTranslatePreview: View? = null
    private var tvTrPreview: TextView? = null
    private var btnTrDismissPreview: TextView? = null

    private var isTranslateBarExpanded: Boolean = false
    private var currentTranslateDir: TranslateDirection = TranslateDirection.ZH_TO_EN
    private var pendingTranslateOriginal: String? = null
    private var pendingTranslateWasSelection: Boolean = false
    private var pendingTranslateResult: String? = null
    private var translateRequestId: Long = 0L

    private var rowFiveTones: View? = null
    private var btnTone1: TextView? = null
    private var btnTone2: TextView? = null
    private var btnTone3: TextView? = null
    private var btnTone4: TextView? = null
    private var btnTone5: TextView? = null

    private var scrollCandidates: HorizontalScrollView? = null
    private var containerCandidates: LinearLayout? = null
    private var panelExpandedCandidates: LinearLayout? = null
    private var scrollExpandedCandidates: ScrollView? = null
    private var containerExpandedTones: LinearLayout? = null
    private var btnCollapseExpanded: ImageView? = null
    private var containerExpandedCandidates: LinearLayout? = null
    private var expandedToneFilter: ZhuyinTone = ZhuyinTone.ANY

    private var panelZhuyin: LinearLayout? = null
    private var panelFullZhuyin: LinearLayout? = null
    private var panelEmoji: LinearLayout? = null
    private var panelSymbols: LinearLayout? = null
    private var panelAbc: LinearLayout? = null
    private val zhuyinTopRows = mutableListOf<View>()
    private var rowZhuyin4Ten: View? = null
    private var rowZhuyin4Eleven: View? = null

    private var keyLeft0: TextView? = null
    private var keyLeft1: TextView? = null
    private var keyLeft2: TextView? = null
    private var keyBackspace: ImageView? = null
    private var keyRight2: View? = null
    private var iconRight2: ImageView? = null
    private var textRight2: TextView? = null
    private var keyRight3: TextView? = null

    private var keyMode123Ten: TextView? = null
    private var keyModeAbcTen: ImageView? = null
    private var keySlot9Ten: TextView? = null
    private var keySpaceTen: TextView? = null
    private var keyEnterTen: ImageView? = null

    private var keyMode123Eleven: TextView? = null
    private var keySlot9Eleven: TextView? = null
    private var keySpaceEleven: TextView? = null
    private var keySlot10Eleven: TextView? = null
    private var keyEnterEleven: ImageView? = null

    private var scrollEmojiGrid: ScrollView? = null
    private var containerEmojiGrid: LinearLayout? = null
    private var btnEmojiBackZhuyin: TextView? = null
    private var tabEmoji: TextView? = null
    private var tabKaomoji: TextView? = null
    private var tabRichSymbols: TextView? = null
    private var btnEmojiBackspace: ImageView? = null

    private val main3x3Buttons = mutableListOf<TextView>()

    // 9-grid Zhuyin key views + key codes, for glide (swipe) hit-testing.
    private val swipeKeyViews = mutableListOf<Pair<View, Char>>()
    private val enterIconButtons = mutableListOf<ImageView>()
    private val fullZhuyinRows = mutableListOf<View>()
    private val symbolRows = mutableListOf<View>()
    private val abcRows = mutableListOf<View>()
    private val abcLetterButtons = mutableListOf<TextView>()
    private var abcShiftButton: TextView? = null

    // Reusable view pools for zero-allocation keystroke rendering
    private val candidateTextPool = mutableListOf<TextView>()
    private val candidateDividerPool = mutableListOf<View>()
    private var emptyCandidateHintView: TextView? = null
    private var resetFilterChipView: TextView? = null
    private val readingChipPool = mutableListOf<TextView>()

    // State caches to skip redundant background/drawable rebuilds on rapid typing
    private var lastSideComposing: Boolean? = null
    private var lastSideTone: ZhuyinTone? = null
    private var lastSideUndoable: Boolean? = null

    private var symbolPopup: PopupWindow? = null
    private var flickPreviewPopup: PopupWindow? = null
    private var activeLongPressRunnable: Runnable? = null
    private var activePressedKeyView: View? = null

    // Lazy panels: full-zhuyin / symbols / abc are built on first switch to
    // them, not during onCreateInputView. Theme changes invalidate the
    // flags; the visible panel rebuilds immediately, hidden ones on next
    // switch (with the then-current palette/height).
    private var fullZhuyinPanelBuilt: Boolean = false
    private var symbolsPanelBuilt: Boolean = false
    private var builtSymbolPageIndex: Int = -1
    private var abcPanelBuilt: Boolean = false

    // Diff caches so onWindowShown + onStartInputView (both fire per show)
    // do not redo identical bind/layout work.
    private var boundLayoutPreset: ZhuyinLayoutPreset? = null
    private var boundKeyFontSize: KeyFontSizeMode? = null
    private var lastAppliedHeightSignature: String? = null
    private var lastExpandIconExpanded: Boolean? = null

    // Render diff caches: pooled candidate/reading views only touch
    // text/typeface/visibility when the value actually changed.
    private val lastCandidateTexts = arrayOfNulls<String>(CANDIDATE_POOL_SIZE)
    private val lastCandidateBold = BooleanArray(CANDIDATE_POOL_SIZE)
    private val lastReadingTexts = ArrayList<String?>(READING_POOL_SIZE)
    private val lastReadingStates = ArrayList<Int>(READING_POOL_SIZE)
    private var lastReadingThemeBg: Int = 0
    private var lastExpandedGridSignature: String? = null

    // Render-spike guards (device render max 34.13ms vs p50 1.30ms):
    // candidate chip/toolbar drawables were rebuilt on every bold flip
    // (slot 0 toggles per query) and the expanded grid rebuilt ~80
    // TextViews + drawables per signature change. Cache the single-view
    // drawables per theme and pool expanded-grid cells for reuse.
    private var cachedChipDrawable: android.graphics.drawable.Drawable? = null
    private var cachedToolbarDrawable: android.graphics.drawable.Drawable? = null
    private var cachedLockedChipDrawable: android.graphics.drawable.Drawable? = null
    private var cachedDrawableThemeBg: Int = 0
    private val expandedCellPool = mutableListOf<TextView>()
    private var lastStripScrollKey: String? = null

    private var activeLayoutPreset: ZhuyinLayoutPreset = ZhuyinLayoutPreset.DEFAULT
    private var activeThemePreset: KeyboardThemePreset = KeyboardThemePreset.DEFAULT
    private var activeKeyFontSize: KeyFontSizeMode = KeyFontSizeMode.DEFAULT
    private var currentMode: KeyboardMode = KeyboardMode.ZHUYIN
    private var currentEmojiTab: EmojiTab = EmojiTab.EMOJI
    private var emojiGridNeedsRebuild: Boolean = true
    private var symbolPageIndex: Int = 0
    private var shiftState: ShiftState = ShiftState.OFF
    private var lastNightModeMask: Int = Configuration.UI_MODE_NIGHT_UNDEFINED
    private var systemNavBarBottomInsetPx: Int = 0

    private var isPasswordMode: Boolean = false

    /** Editor requested IME_FLAG_NO_PERSONALIZED_LEARNING (e.g. incognito). */
    private var isNoLearningMode: Boolean = false

    private val learningAllowed: Boolean get() = !isPasswordMode && !isNoLearningMode
    private var currentActionId: Int = EditorInfo.IME_ACTION_NONE
    private var lastCommittedWord: String? = null
    private var secondLastCommittedWord: String? = null
    private var isCandidatesExpanded: Boolean = false

    private val inputTokens = mutableListOf<InputToken>()
    private var lastClearedTokens: List<InputToken> = emptyList()
    private var lockedReading: String? = null
    private var lastQueryResult: QueryResult = QueryResult(emptyList(), emptyList(), false)
    private var nextWordAssociations: List<String> = emptyList()

    /** Segments committed piecemeal from one composing buffer （預 then 判）;
     *  on completion the combined word is learned as one entry. */
    private val pendingPartialSegments = ArrayList<DictEntry>()

    private var repeatDeleteRunnable: Runnable? = null

    // Strong reference required because SharedPreferences stores listeners weakly
    private val preferenceChangeListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            when (key) {
                ImePreferences.KEY_LAYOUT_PRESET -> {
                    mainHandler.post { applyLayoutPresetLive(prefs.layoutPreset) }
                }

                ImePreferences.KEY_THEME_PRESET -> {
                    mainHandler.post { applyThemeLive(prefs.themePreset) }
                }

                ImePreferences.KEY_KEY_FONT_SIZE -> {
                    mainHandler.post {
                        activeKeyFontSize = prefs.keyFontSizeMode
                        boundKeyFontSize = null
                        bindMainGridSlots(activeLayoutPreset)
                        rootView?.requestLayout()
                    }
                }

                ImePreferences.KEY_SHOW_FIVE_TONE_BAR -> {
                    mainHandler.post {
                        applyFiveToneBarVisibility()
                        rootView?.requestLayout()
                        window?.window?.decorView?.requestLayout()
                    }
                }

                ImePreferences.KEY_AUTO_SEGMENT,
                ImePreferences.KEY_FUZZY_CORRECTION -> {
                    mainHandler.post {
                        canvasFullZhuyin?.fuzzyCorrectionEnabled = prefs.fuzzyCorrectionEnabled
                        if (inputTokens.isNotEmpty()) {
                            scheduleCandidatesRefresh()
                        }
                    }
                }

                ImePreferences.KEY_SWIPE_INPUT -> {
                    mainHandler.post {
                        canvasFullZhuyin?.swipeInputEnabled = prefs.swipeInputEnabled
                    }
                }

                ImePreferences.KEY_ADAPTIVE_HITBOX -> {
                    mainHandler.post {
                        canvasFullZhuyin?.adaptiveHitboxEnabled = prefs.adaptiveHitboxEnabled
                    }
                }

                ImePreferences.KEY_TOUCH_OFFSET_CALIBRATION -> {
                    mainHandler.post {
                        canvasFullZhuyin?.touchOffsetEnabled = prefs.touchOffsetCalibrationEnabled
                    }
                }

                ImePreferences.KEY_SPACEBAR_SWIPE_MODE -> {
                    mainHandler.post {
                        canvasFullZhuyin?.spacebarSwipeMode = prefs.spacebarSwipeMode
                    }
                }

                ImePreferences.KEY_SHOW_NEXT_WORD_ASSOCIATIONS -> {
                    mainHandler.post {
                        if (!prefs.showNextWordAssociations) {
                            associationJob?.cancel()
                            associationGeneration++
                            if (nextWordAssociations.isNotEmpty()) {
                                nextWordAssociations = emptyList()
                                renderTopBarsAndCandidates()
                            }
                        }
                    }
                }

                ImePreferences.KEY_INPUT_KEYBOARD_MODE,
                ImePreferences.KEY_USE_FULL_KEYBOARD -> {
                    mainHandler.post {
                        applyFullKeyboardToggleLive()
                    }
                }

                ImePreferences.KEY_ENABLE_41KEY_ABBREVIATION -> {
                    mainHandler.post {
                        if (inputTokens.isNotEmpty()) {
                            scheduleCandidatesRefresh(forceFullQuery = true)
                        }
                    }
                }

                ImePreferences.KEY_LEXICON_VERSION -> {
                    serviceScope.launch {
                        withContext(Dispatchers.IO) {
                            userDictStore.reloadFromDisk()
                            engine.invalidateCache()
                        }
                        if (inputTokens.isNotEmpty()) {
                            scheduleCandidatesRefresh()
                        }
                    }
                }

                ImePreferences.KEY_HEIGHT_MODE,
                ImePreferences.KEY_EXTRA_BOTTOM_PADDING_DP,
                ImePreferences.KEY_LATENCY_DIAGNOSTICS -> {
                    LatencyRecorder.enabled = prefs.latencyDiagnosticsEnabled
                    if (!LatencyRecorder.enabled) LatencyRecorder.clear()
                }
                ImePreferences.KEY_HAPTIC_ENABLED -> {
                    mainHandler.post {
                        canvasFullZhuyin?.hapticEnabled = prefs.hapticEnabled
                        lastAppliedHeightSignature = null
                        applyKeyboardHeight()
                        applyBottomInsetPadding()
                        rootView?.requestLayout()
                        rootView?.invalidate()
                        window?.window?.decorView?.requestLayout()
                    }
                }
            }
        }

    override fun onCreate() {
        val startedNs = System.nanoTime()
        super.onCreate()
        prefs = ImePreferences(this)
        LatencyRecorder.enabled = prefs.latencyDiagnosticsEnabled
        activeLayoutPreset = prefs.layoutPreset
        activeThemePreset = prefs.themePreset
        activeKeyFontSize = prefs.keyFontSizeMode
        prefs.registerOnPreferenceChangeListener(preferenceChangeListener)
        dictStore = ZhuyinEngineHolder.getDictStore(this)
        userDictStore = ZhuyinEngineHolder.getUserStore(this)
        touchOffsetCalibrator = ZhuyinEngineHolder.getTouchOffsetCalibrator(this)
        engine = ZhuyinEngineHolder.getEngine(this)
        lastNightModeMask = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        // Do not open the DB yet: onCreateInputView's first frame goes
        // first, then startDictionaryLoad runs (fallback timer covers the
        // service-created-but-never-shown case).
        mainHandler.postDelayed(dictionaryLoadFallback, DICTIONARY_LOAD_FALLBACK_MS)
        logStartup("onCreate", startedNs)
    }

    private fun logStartup(stage: String, startedNs: Long) {
        val elapsedUs = (System.nanoTime() - startedNs) / 1_000
        LatencyRecorder.record(
            if (stage.startsWith("dictionaryReady")) {
                LatencyRecorder.Stage.DICTIONARY_READY
            } else {
                LatencyRecorder.Stage.STARTUP
            },
            elapsedUs
        )
        android.util.Log.d("ZhuyinStartup", "$stage ms=${elapsedUs / 1_000}")
    }

    /** Runs [block] on a background-priority IO thread, restoring priority after. */
    private suspend fun <T> withBackgroundPriorityIo(block: () -> T): T =
        withContext(Dispatchers.IO) {
            val previous = android.os.Process.getThreadPriority(android.os.Process.myTid())
            android.os.Process.setThreadPriority(
                android.os.Process.THREAD_PRIORITY_BACKGROUND
            )
            try {
                block()
            } finally {
                android.os.Process.setThreadPriority(previous)
            }
        }

    private fun startDictionaryLoad() {
        if (dictionaryLoadStarted) return
        dictionaryLoadStarted = true
        mainHandler.removeCallbacks(dictionaryLoadFallback)
        onnxReranker = OnnxRerankerHolder.get(this)
        val initialLayout = effectiveDecoderLayout()
        val startedNs = System.nanoTime()
        serviceScope.launch {
            val ready = withBackgroundPriorityIo {
                val ok = dictStore.ensureDatabaseReady(deferDerivedTables = true)
                if (ok) {
                    // Always ensure: after a process restart the store's
                    // active column defaults to the bundled grid_code, which
                    // may belong to a different layout than the user's.
                    // Already-created layout columns make this O(1).
                    val targetMeta = ZhuyinEngineHolder.layoutMetaId(initialLayout)
                    dictStore.ensureGridCodeColumnForLayout(targetMeta, initialLayout.symbolToKey)
                    // May return false until derived tables exist; retried
                    // in the derived-build completion below.
                    dictStore.ensureInitialsColumnForLayout(targetMeta, initialLayout.symbolToKey)
                }
                ok
            }
            logStartup("dictionaryReady ready=$ready", startedNs)
            if (ready) {
                engine.setLayout(initialLayout)
                prefs.dictLoadedCount = dictStore.totalCount()
                prefs.dictLastError = dictStore.lastError
                // Decoder layout and dictionary encoding column must
                // always agree (see InvariantTest); rebuild if they drift.
                val desired = effectiveDecoderLayout()
                if (engine.currentLayout != desired) {
                    rebuildEngineIndexAsync(desired)
                } else if (inputTokens.isNotEmpty()) {
                    scheduleCandidatesRefresh()
                }
                scheduleDerivedAndPrewarm(initialLayout)
            } else {
                prefs.dictLoadedCount = 0
                prefs.dictLastError = dictStore.lastError ?: "SQLite 初始化失敗"
                if (inputTokens.isNotEmpty()) {
                    renderTopBarsAndCandidates()
                }
            }
        }
    }

    /**
     * After the DB is usable and the keyboard has drawn: build derived
     * tables (chunked, low priority), then warm neural model + first-key /
     * personal-word query caches so first keystrokes are not cold.
     */
    private fun scheduleDerivedAndPrewarm(layout: ZhuyinLayoutPreset) {
        mainHandler.postDelayed({
            dictStore.ensureDerivedTablesAsync {
                // Derived completion: initials column may only exist now.
                serviceScope.launch {
                    withBackgroundPriorityIo {
                        val targetMeta = ZhuyinEngineHolder.layoutMetaId(layout)
                        dictStore.ensureInitialsColumnForLayout(targetMeta, layout.symbolToKey)
                    }
                    engine.invalidateCache()
                    if (inputTokens.isNotEmpty()) {
                        scheduleCandidatesRefresh()
                    }
                }
            }
            serviceScope.launch {
                withBackgroundPriorityIo {
                    dictStore.prewarmNeuralModel()
                    val codes = LinkedHashSet<String>()
                    for (slot in layout.gridSlots) {
                        slot?.let { codes.add(it.keyCode.toString()) }
                    }
                    // Personal top words: their codes are the likeliest
                    // first queries of the session.
                    for (item in userDictStore.getTopLearnedWords(20)) {
                        val code = layout.encodeZhuyin(item.zhuyin)
                        if (code.isNotEmpty()) codes.add(code)
                    }
                    dictStore.prewarmGridCodes(codes, limit = 40)
                    // Prefix-completion ranges are widest at burst start;
                    // warm every 2-key grid prefix + 1-symbol base prefix
                    // so the first burst is cache-hot (background, chunked).
                    val slotCodes = LinkedHashSet<String>()
                    for (slot in layout.gridSlots) {
                        slot?.let { slotCodes.add(it.keyCode.toString()) }
                    }
                    dictStore.prewarmPrefixes(
                        slotCodes,
                        "ㄅㄆㄇㄈㄉㄊㄋㄌㄍㄎㄏㄐㄑㄒㄓㄔㄕㄖㄗㄘㄙㄧㄨㄩㄚㄛㄜㄝㄞㄟㄠㄡㄢㄣㄤㄥㄦ".map { it.toString() }
                    )
                }
            }
        }, DERIVED_PREWARM_DELAY_MS)
    }

    private fun rebuildEngineIndexAsync(newPreset: ZhuyinLayoutPreset) {
        layoutRebuildJob?.cancel()
        layoutRebuildJob = serviceScope.launch {
            withBackgroundPriorityIo {
                val ok = dictStore.ensureDatabaseReady(deferDerivedTables = true)
                if (ok) {
                    val targetMeta = ZhuyinEngineHolder.layoutMetaId(newPreset)
                    dictStore.ensureGridCodeColumnForLayout(targetMeta, newPreset.symbolToKey)
                    dictStore.ensureInitialsColumnForLayout(targetMeta, newPreset.symbolToKey)
                }
            }
            engine.setLayout(newPreset)
            if (inputTokens.isNotEmpty()) {
                scheduleCandidatesRefresh()
            }
        }
    }

    private fun effectiveDecoderLayout(): ZhuyinLayoutPreset =
        ZhuyinEngineHolder.effectiveDecoderLayout(
            prefs.inputKeyboardMode, activeLayoutPreset
        )

    private fun applyLayoutPresetLive(newPreset: ZhuyinLayoutPreset) {
        if (newPreset == activeLayoutPreset && engine.currentLayout == effectiveDecoderLayout()) {
            // onWindowShown and onStartInputView both call this per show;
            // rebinding identical slots re-attaches touch listeners and
            // re-sets text for nothing.
            if (boundLayoutPreset != newPreset || boundKeyFontSize != activeKeyFontSize) {
                bindMainGridSlots(newPreset)
            }
            return
        }
        activeLayoutPreset = newPreset
        resetAllKeyInteractions()
        lastClearedTokens = emptyList()
        clearComposingState(updateConnection = true)
        bindMainGridSlots(newPreset)
        // Keep decoder layout and dictionary column in sync with preset.
        rebuildEngineIndexAsync(effectiveDecoderLayout())
        rootView?.requestLayout()
    }

    private fun applyThemeLive(newPreset: KeyboardThemePreset) {
        activeThemePreset = newPreset
        val ctx = themedContext ?: this
        activePalette = KeyboardThemePalette.resolve(ctx, newPreset)
        configureImeWindow()
        applyThemeToAllViews(ctx)
        // Hidden panels keep the old palette in their drawables; invalidate
        // them instead of rebuilding all three now. Only the visible panel
        // rebuilds immediately, the rest on next switch.
        fullZhuyinPanelBuilt = false
        symbolsPanelBuilt = false
        abcPanelBuilt = false
        lastEnterIconRes = -1
        lastEmojiToggleActive = null
        lastLangToggleActive = null
        lastCandidateBold.fill(false)
        lastKeyboardToggleState = null
        lastExpandIconExpanded = null
        lastExpandedGridSignature = null
        ensureVisiblePanelBuilt(ctx)
        emojiGridNeedsRebuild = true
        if (currentMode == KeyboardMode.EMOJI) {
            renderEmojiGrid(ctx)
        }
        lastAppliedHeightSignature = null
        applyKeyboardHeight()
        updateEnterKeyIcons()
        updateDynamicSideKeys(force = true)
        renderTopBarsAndCandidates()
        rootView?.invalidate()
    }

    /**
     * Builds the panel for the current mode if it has not been built yet
     * (or was invalidated by a theme change). No-op for the 9-grid panel,
     * which comes from XML, and for emoji, which has its own rebuild flag.
     */
    private fun ensureVisiblePanelBuilt(ctx: Context = themedContext ?: this) {
        when (currentMode) {
            KeyboardMode.ZHUYIN -> if (prefs.inputKeyboardMode != InputKeyboardMode.NINE_GRID) ensureFullZhuyinPanelBuilt(ctx)
            KeyboardMode.SYMBOLS -> ensureSymbolsPanelBuilt(ctx)
            KeyboardMode.ABC -> ensureAbcPanelBuilt(ctx)
            KeyboardMode.EMOJI -> Unit
        }
    }

    private fun ensureFullZhuyinPanelBuilt(ctx: Context) {
        if (fullZhuyinPanelBuilt) return
        val startedNs = System.nanoTime()
        buildFullZhuyinPanel(ctx)
        fullZhuyinPanelBuilt = true
        lastAppliedHeightSignature = null
        applyKeyboardHeight()
        updateEnterKeyIcons()
        logStartup("buildFullZhuyinPanel(lazy)", startedNs)
    }

    private fun ensureSymbolsPanelBuilt(ctx: Context) {
        if (symbolsPanelBuilt && builtSymbolPageIndex == symbolPageIndex) return
        val startedNs = System.nanoTime()
        buildSymbolsPanel(ctx)
        symbolsPanelBuilt = true
        builtSymbolPageIndex = symbolPageIndex
        lastAppliedHeightSignature = null
        applyKeyboardHeight()
        updateEnterKeyIcons()
        logStartup("buildSymbolsPanel(lazy)", startedNs)
    }

    private fun ensureAbcPanelBuilt(ctx: Context) {
        if (abcPanelBuilt) return
        val startedNs = System.nanoTime()
        buildAbcPanel(ctx)
        abcPanelBuilt = true
        lastAppliedHeightSignature = null
        applyKeyboardHeight()
        updateEnterKeyIcons()
        logStartup("buildAbcPanel(lazy)", startedNs)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val nightMask = newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK
        if (nightMask != lastNightModeMask) {
            lastNightModeMask = nightMask
            resetAllKeyInteractions()
            setInputView(onCreateInputView())
        }
    }

    override fun onCreateInputView(): View {
        val startedNs = System.nanoTime()
        val ctx = ContextThemeWrapper(this, R.style.Theme_Zhuyin9GridIME)
        themedContext = ctx
        activeLayoutPreset = prefs.layoutPreset
        activeThemePreset = prefs.themePreset
        activeKeyFontSize = prefs.keyFontSizeMode
        activePalette = KeyboardThemePalette.resolve(ctx, activeThemePreset)

        val inflateStartedNs = System.nanoTime()
        val view = LayoutInflater.from(ctx).inflate(R.layout.keyboard_view, null)
        rootView = view
        logStartup("onCreateInputView.inflate", inflateStartedNs)

        // Fresh view hierarchy: lazy panels start unbuilt, diff caches reset.
        fullZhuyinPanelBuilt = false
        symbolsPanelBuilt = false
        builtSymbolPageIndex = -1
        abcPanelBuilt = false
        boundLayoutPreset = null
        boundKeyFontSize = null
        lastAppliedHeightSignature = null
        lastExpandIconExpanded = null
        lastExpandedGridSignature = null
        lastCandidateTexts.fill(null)
        emojiGridNeedsRebuild = true

        enterIconButtons.clear()
        bindViews(view)
        initViewPools(ctx)
        configureImeWindow()
        setupBottomInsetsGuard(view)
        setupToolbarControls()
        setupZhuyinControls()
        setupEmojiControls()
        val themeStartedNs = System.nanoTime()
        applyThemeToAllViews(ctx)
        logStartup("onCreateInputView.applyTheme", themeStartedNs)
        bindMainGridSlots(activeLayoutPreset)
        // Only the visible panel is built now; full-zhuyin/symbols/abc
        // build on first switch (ensureVisiblePanelBuilt via switchMode).
        ensureVisiblePanelBuilt(ctx)
        applyFiveToneBarVisibility()
        applyKeyboardHeight()
        applyBottomInsetPadding()
        updateEnterKeyIcons()
        updateDynamicSideKeys(force = true)
        switchMode(currentMode)
        renderTopBarsAndCandidates()
        logStartup("onCreateInputView.total mode=$currentMode full=${prefs.useFullKeyboard}", startedNs)
        // Dictionary load starts after this view's first frame is drawn.
        view.postOnAnimation { startDictionaryLoad() }
        return view
    }

    /**
     * Shared preference sync for onWindowShown/onStartInputView, which both
     * fire for a single show. Every step is diffed (theme, font, layout
     * bind, height signature, five-tone visibility, bottom padding), so
     * the second call is near-no-op instead of redoing the same work.
     */
    private fun syncPreferencesLive() {
        val desiredTheme = prefs.themePreset
        val desiredFontSize = prefs.keyFontSizeMode
        if (desiredTheme != activeThemePreset) {
            applyThemeLive(desiredTheme)
        } else {
            configureImeWindow()
        }
        if (desiredFontSize != activeKeyFontSize) {
            activeKeyFontSize = desiredFontSize
            boundKeyFontSize = null
            bindMainGridSlots(activeLayoutPreset)
        }
        applyLayoutPresetLive(prefs.layoutPreset)
        applyFiveToneBarVisibility()
        applyKeyboardHeight()
        applyBottomInsetPadding()
    }

    override fun onWindowShown() {
        val startedNs = System.nanoTime()
        super.onWindowShown()
        syncPreferencesLive()
        // Insets may have changed while hidden; one request per show here.
        // onStartInputView no longer repeats it (it fires before this on a
        // fresh show, and insets do not change between fields while shown).
        rootView?.let { ViewCompat.requestApplyInsets(it) }
        logStartup("onWindowShown", startedNs)
    }

    override fun onWindowHidden() {
        super.onWindowHidden()
        voiceController?.cancel()
        resetAllKeyInteractions()
        if (lexiconDirtyForBackup && ::userDictStore.isInitialized && ::prefs.isInitialized) {
            lexiconDirtyForBackup = false
            serviceScope.launch(learningDispatcher) {
                userDictStore.flushPendingSave()
                if (::touchOffsetCalibrator.isInitialized) touchOffsetCalibrator.flushPendingSave()
                prefs.requestGoogleCloudBackup()
            }
        }
    }

    override fun onComputeInsets(outInsets: Insets) {
        super.onComputeInsets(outInsets)
        val body = keyboardBody
        val win = window?.window
        if (!isFullscreenMode && body != null && win != null && body.height > 0) {
            body.getLocationInWindow(tmpInsetsLoc)
            val bodyTop = tmpInsetsLoc[1].coerceAtLeast(0)
            // Pin BOTH contentTopInsets and visibleTopInsets to keyboardBody's
            // top edge forever (bar_composing_strip toggles INVISIBLE <-> VISIBLE,
            // never GONE), eliminating all IME height jumps and host-app reflow.
            outInsets.contentTopInsets = bodyTop
            outInsets.visibleTopInsets = bodyTop
            val strip = barComposingStrip
            if (strip != null && strip.visibility == View.VISIBLE && strip.height > 0) {
                strip.getLocationInWindow(tmpInsetsLoc)
                val stripTop = tmpInsetsLoc[1].coerceAtLeast(0)
                outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_REGION
                outInsets.touchableRegion.set(0, stripTop, win.decorView.width, win.decorView.height)
                return
            }
            outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_CONTENT
            return
        }
        if (!isFullscreenMode) {
            outInsets.contentTopInsets = outInsets.visibleTopInsets
        }
        outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_CONTENT
    }

    /**
     * Native Android 17 Edge-to-Edge IME window configuration:
     * Window background stays transparent so the idle floating composing band
     * reveals the host app cleanly; opaque keyboardBody extends beneath ⌄ and 🌐.
     */
    private fun configureImeWindow() {
        val win = window?.window ?: return
        val palette = currentPalette()
        win.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
        WindowCompat.getInsetsController(win, win.decorView).isAppearanceLightNavigationBars = palette.isLight
    }

    private fun setupBottomInsetsGuard(view: View) {
        systemNavBarBottomInsetPx = dp(MIN_IME_SYSTEM_BAR_FLOOR_DP)
        ViewCompat.setOnApplyWindowInsetsListener(view) { v, insets ->
            val navBottom = insets.getInsetsIgnoringVisibility(
                WindowInsetsCompat.Type.navigationBars() or WindowInsetsCompat.Type.displayCutout()
            ).bottom
            val gestureBottom = insets.getInsets(
                WindowInsetsCompat.Type.mandatorySystemGestures()
            ).bottom
            val reportedSystemBottom = maxOf(navBottom, gestureBottom)
            val ancestorReservedBottom = computeAncestorBottomPadding(v)
            val unreservedReported = (reportedSystemBottom - ancestorReservedBottom).coerceAtLeast(0)
            val floorPx = if (ancestorReservedBottom == 0) dp(MIN_IME_SYSTEM_BAR_FLOOR_DP) else 0
            val effectiveSystemBottom = maxOf(unreservedReported, floorPx)
            if (effectiveSystemBottom != systemNavBarBottomInsetPx) {
                systemNavBarBottomInsetPx = effectiveSystemBottom
            }
            applyBottomInsetPadding()
            insets
        }
        ViewCompat.requestApplyInsets(view)
    }

    private fun computeAncestorBottomPadding(view: View): Int {
        var total = 0
        var parent: Any? = view.parent
        while (parent is View) {
            total += parent.paddingBottom
            parent = parent.getParent()
        }
        return total
    }

    private fun applyBottomInsetPadding() {
        val body = keyboardBody ?: rootView ?: return
        val extraBottomPx = (prefs.extraBottomPaddingDp * resources.displayMetrics.density).toInt()
        val bottomPadding = dp(BASE_BOTTOM_PADDING_DP) + systemNavBarBottomInsetPx + extraBottomPx
        val isFull41 = currentMode == KeyboardMode.ZHUYIN && prefs.inputKeyboardMode == InputKeyboardMode.FULL_41
        val sidePadding = dp(if (isFull41) 2 else 6)
        if (body.paddingBottom != bottomPadding || body.paddingLeft != sidePadding || body.paddingRight != sidePadding) {
            body.setPadding(
                sidePadding,
                body.paddingTop,
                sidePadding,
                bottomPadding
            )
        }
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        val startedNs = System.nanoTime()
        super.onStartInputView(info, restarting)
        resetAllKeyInteractions()
        dismissTranslatePreview()
        dismissCandidateActionBar()
        isCandidatesExpanded = false
        clearCommittedContext()
        lastClearedTokens = emptyList()

        syncPreferencesLive()
        clearComposingState(updateConnection = false)
        pendingInternalCursorEvents = 0
        lastCommitUndo = null
        adaptToEditorInfo(info)
        syncCachedTextBeforeCursor()
        renderTopBarsAndCandidates()
        logStartup("onStartInputView restarting=$restarting", startedNs)
    }

    override fun onUpdateSelection(
        oldSelStart: Int,
        oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int
    ) {
        super.onUpdateSelection(
            oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd
        )
        if (pendingInternalCursorEvents > 0) {
            pendingInternalCursorEvents--
            return
        }
        // Only perform IPC sync when the cursor jumped externally (not caused by our own edits)
        if (oldSelStart != newSelStart || oldSelEnd != newSelEnd) {
            lastCommitUndo = null
            syncCachedTextBeforeCursor()
        }
    }

    private fun commitPlainText(text: CharSequence) {
        if (text.isEmpty()) return
        lastCommitUndo = null
        val ic = currentInputConnection ?: return
        pendingInternalCursorEvents++
        ic.commitText(text, 1)
        appendCachedTextBefore(text)
    }

    /**
     * Safe left context for context-aware decoding: trailing CJK (<=3)
     * from committed text before the cursor. The cache only ever holds
     * committed text (composing Bopomofo is never appended), and
     * password / no-personalized-learning editors return "" without
     * reading anything. Punctuation/whitespace before the cursor resets.
     */
    private fun extractLeftContext(): String =
        LeftContext.extract(cachedTextBeforeCursor, learningAllowed)

    /**
     * Up to 64 characters of confirmed left context for the Stage 2 ONNX reranker.
     * Crosses commas/spaces cleanly while returning "" in password / no-learning editors.
     */
    private fun extractRerankerContext(): String {
        if (!learningAllowed || cachedTextBeforeCursor.isEmpty()) return ""
        val s = cachedTextBeforeCursor.toString()
        val lastBreak = s.lastIndexOf('\n')
        val slice = if (lastBreak >= 0) s.substring(lastBreak + 1) else s
        return if (slice.length > RerankerSpec.MAX_CONTEXT_CHARS) {
            slice.substring(slice.length - RerankerSpec.MAX_CONTEXT_CHARS)
        } else {
            slice
        }
    }

    private fun syncCachedTextBeforeCursor() {
        cachedTextBeforeCursor.setLength(0)
        // Never read editor text in password / no-learning fields.
        if (!learningAllowed) return
        val text = currentInputConnection?.getTextBeforeCursor(MAX_CACHED_CONTEXT_CHARS, 0)
        if (!text.isNullOrEmpty()) {
            cachedTextBeforeCursor.append(text)
        }
    }

    private fun appendCachedTextBefore(text: CharSequence) {
        if (text.isEmpty()) return
        cachedTextBeforeCursor.append(text)
        if (cachedTextBeforeCursor.length > MAX_CACHED_CONTEXT_CHARS) {
            cachedTextBeforeCursor.delete(0, cachedTextBeforeCursor.length - MAX_CACHED_CONTEXT_CHARS)
        }
    }

    private fun trimCachedTextBefore(count: Int) {
        if (count <= 0) return
        val start = (cachedTextBeforeCursor.length - count).coerceAtLeast(0)
        cachedTextBeforeCursor.delete(start, cachedTextBeforeCursor.length)
    }

    private fun clearCommittedContext() {
        lastCommittedWord = null
        secondLastCommittedWord = null
    }

    private fun adaptToEditorInfo(info: EditorInfo?) {
        val inputType = info?.inputType ?: 0
        val inputClass = inputType and InputType.TYPE_MASK_CLASS
        val variation = inputType and InputType.TYPE_MASK_VARIATION

        isPasswordMode = isPasswordInputType(inputClass, variation)
        isNoLearningMode = ((info?.imeOptions ?: 0) and
            EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0
        if (!learningAllowed) clearCommittedContext()

        val targetMode = when {
            isPasswordMode -> KeyboardMode.ABC
            inputClass == InputType.TYPE_CLASS_NUMBER ||
                inputClass == InputType.TYPE_CLASS_PHONE ||
                inputClass == InputType.TYPE_CLASS_DATETIME -> KeyboardMode.SYMBOLS
            else -> KeyboardMode.ZHUYIN
        }
        if (targetMode == KeyboardMode.SYMBOLS) {
            // Page reset only; switchMode below builds lazily if needed
            // (ensureSymbolsPanelBuilt rebuilds when the page differs).
            symbolPageIndex = 0
        }
        if (isPasswordMode) {
            shiftState = ShiftState.OFF
            updateAbcKeyCase()
        }

        val imeOptions = info?.imeOptions ?: 0
        val noEnterAction = (imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0
        val isMultiLine = (inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0
        val rawAction = imeOptions and EditorInfo.IME_MASK_ACTION

        currentActionId = if (noEnterAction || isMultiLine) {
            EditorInfo.IME_ACTION_NONE
        } else {
            rawAction
        }

        updateEnterKeyIcons()
        switchMode(targetMode)
    }

    private fun isPasswordInputType(inputClass: Int, variation: Int): Boolean {
        if (inputClass == InputType.TYPE_CLASS_TEXT) {
            return variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
        }
        if (inputClass == InputType.TYPE_CLASS_NUMBER) {
            return variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
        }
        return false
    }

    private fun updateEnterKeyIcons() {
        val (iconRes, cdRes) = if (inputTokens.isNotEmpty() && currentMode == KeyboardMode.ZHUYIN) {
            R.drawable.ic_done to R.string.cd_confirm_candidate
        } else {
            when (currentActionId) {
                EditorInfo.IME_ACTION_SEARCH -> R.drawable.ic_search to R.string.action_search
                EditorInfo.IME_ACTION_SEND -> R.drawable.ic_send to R.string.action_send
                EditorInfo.IME_ACTION_GO -> R.drawable.ic_arrow_forward to R.string.action_go
                EditorInfo.IME_ACTION_NEXT -> R.drawable.ic_arrow_forward to R.string.action_next
                EditorInfo.IME_ACTION_DONE -> R.drawable.ic_done to R.string.action_done
                else -> R.drawable.ic_enter to R.string.cd_action_enter
            }
        }
        val palette = currentPalette()
        if (iconRes == lastEnterIconRes && palette.keyAccentIconTint == lastEnterIconTint) {
            return
        }
        lastEnterIconRes = iconRes
        lastEnterIconTint = palette.keyAccentIconTint
        canvasFullZhuyin?.rebuildLayout()
        val cd = getString(cdRes)
        for (btn in enterIconButtons) {
            btn.setImageResource(iconRes)
            btn.imageTintList = ColorStateList.valueOf(palette.keyAccentIconTint)
            btn.contentDescription = cd
        }
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        resetAllKeyInteractions()
        dismissTranslatePreview()
        dismissCandidateActionBar()
        isCandidatesExpanded = false
        pendingInternalCursorEvents = 0
        lastCommitUndo = null
        clearComposingState(updateConnection = false)
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(dictionaryLoadFallback)
        prefetchJob?.cancel()
        fuzzyFollowUpJob?.cancel()
        queryScheduler.cancelPending()
        associationJob?.cancel()
        voiceController?.destroy()
        voiceController = null
        if (::touchOffsetCalibrator.isInitialized) {
            touchOffsetCalibrator.flushPendingSave()
        }
        if (::userDictStore.isInitialized) {
            userDictStore.flushPendingSave()
            if (lexiconDirtyForBackup && ::prefs.isInitialized) {
                lexiconDirtyForBackup = false
                prefs.requestGoogleCloudBackup()
            }
        }
        prefs.unregisterOnPreferenceChangeListener(preferenceChangeListener)
        resetAllKeyInteractions()
        translateHelper.release()
        serviceScope.cancel()
        runCatching { prefetchDispatcher.close() }
        runCatching { prefetchExecutor.shutdownNow() }
        super.onDestroy()
    }

    private fun bindViews(view: View) {
        keyboardBody = view.findViewById(R.id.keyboard_body)
        barComposingStrip = view.findViewById(R.id.bar_composing_strip)
        containerComposingReadings = view.findViewById(R.id.container_composing_readings)
        barTopIdle = view.findViewById(R.id.bar_top_idle)
        barTopComposing = view.findViewById(R.id.bar_top_composing)
        btnEmojiToggle = view.findViewById(R.id.btn_emoji_toggle)
        btnTranslateToggle = view.findViewById(R.id.btn_translate_toggle)
        btnVoiceToggle = view.findViewById(R.id.btn_voice_toggle)
        btnTopLang = view.findViewById(R.id.btn_top_lang)
        dividerToolbarGroup = view.findViewById(R.id.divider_toolbar_group)
        btnKeyboardToggle = view.findViewById(R.id.btn_keyboard_toggle)
        btnOpenSettings = view.findViewById(R.id.btn_open_settings)
        btnHideKeyboard = view.findViewById(R.id.btn_hide_keyboard)
        btnAssocEmoji = view.findViewById(R.id.btn_assoc_emoji)
        btnExpandCandidates = view.findViewById(R.id.btn_expand_candidates)
        barCandidateAction = view.findViewById(R.id.bar_candidate_action)
        tvCandActionWord = view.findViewById(R.id.tv_cand_action_word)
        btnCandDemote = view.findViewById(R.id.btn_cand_demote)
        btnCandDeleteUser = view.findViewById(R.id.btn_cand_delete_user)
        btnCandCancel = view.findViewById(R.id.btn_cand_cancel)

        barTranslate = view.findViewById(R.id.bar_translate)
        btnTrZhEn = view.findViewById(R.id.btn_tr_zh_en)
        btnTrEnZh = view.findViewById(R.id.btn_tr_en_zh)
        btnTrZhJa = view.findViewById(R.id.btn_tr_zh_ja)
        btnTrExecute = view.findViewById(R.id.btn_tr_execute)
        barTranslatePreview = view.findViewById(R.id.bar_translate_preview)
        tvTrPreview = view.findViewById(R.id.tv_tr_preview)
        btnTrDismissPreview = view.findViewById(R.id.btn_tr_dismiss_preview)

        rowFiveTones = view.findViewById(R.id.row_five_tones)
        btnTone1 = view.findViewById(R.id.btn_tone_1)
        btnTone2 = view.findViewById(R.id.btn_tone_2)
        btnTone3 = view.findViewById(R.id.btn_tone_3)
        btnTone4 = view.findViewById(R.id.btn_tone_4)
        btnTone5 = view.findViewById(R.id.btn_tone_5)

        scrollCandidates = view.findViewById(R.id.scroll_candidates)
        containerCandidates = view.findViewById(R.id.container_candidates)
        panelExpandedCandidates = view.findViewById(R.id.panel_expanded_candidates)
        scrollExpandedCandidates = view.findViewById(R.id.scroll_expanded_candidates)
        containerExpandedTones = view.findViewById(R.id.container_expanded_tones)
        btnCollapseExpanded = view.findViewById(R.id.btn_collapse_expanded)
        containerExpandedCandidates = view.findViewById(R.id.container_expanded_candidates)

        panelZhuyin = view.findViewById(R.id.panel_zhuyin)
        panelFullZhuyin = view.findViewById(R.id.panel_full_zhuyin)
        canvasFullZhuyin = view.findViewById(R.id.canvas_full_zhuyin)
        panelEmoji = view.findViewById(R.id.panel_emoji)
        panelSymbols = view.findViewById(R.id.panel_symbols)
        panelAbc = view.findViewById(R.id.panel_abc)

        zhuyinTopRows.clear()
        zhuyinTopRows.add(view.findViewById(R.id.row_zhuyin_1))
        zhuyinTopRows.add(view.findViewById(R.id.row_zhuyin_2))
        zhuyinTopRows.add(view.findViewById(R.id.row_zhuyin_3))
        rowZhuyin4Ten = view.findViewById(R.id.row_zhuyin_4_ten)
        rowZhuyin4Eleven = view.findViewById(R.id.row_zhuyin_4_eleven)

        keyLeft0 = view.findViewById(R.id.key_left_0)
        keyLeft1 = view.findViewById(R.id.key_left_1)
        keyLeft2 = view.findViewById(R.id.key_left_2)
        keyBackspace = view.findViewById(R.id.key_backspace)
        keyRight2 = view.findViewById(R.id.key_right_2)
        iconRight2 = view.findViewById(R.id.icon_right_2)
        textRight2 = view.findViewById(R.id.text_right_2)
        keyRight3 = view.findViewById(R.id.key_right_3)

        keyMode123Ten = view.findViewById(R.id.key_mode_123_ten)
        keyModeAbcTen = view.findViewById(R.id.key_mode_abc_ten)
        keySlot9Ten = view.findViewById(R.id.key_slot_9_ten)
        keySpaceTen = view.findViewById(R.id.key_space_ten)
        keyEnterTen = view.findViewById(R.id.key_enter_ten)

        keyMode123Eleven = view.findViewById(R.id.key_mode_123_eleven)
        keySlot9Eleven = view.findViewById(R.id.key_slot_9_eleven)
        keySpaceEleven = view.findViewById(R.id.key_space_eleven)
        keySlot10Eleven = view.findViewById(R.id.key_slot_10_eleven)
        keyEnterEleven = view.findViewById(R.id.key_enter_eleven)

        keyEnterTen?.let { enterIconButtons.add(it) }
        keyEnterEleven?.let { enterIconButtons.add(it) }

        scrollEmojiGrid = view.findViewById(R.id.scroll_emoji_grid)
        containerEmojiGrid = view.findViewById(R.id.container_emoji_grid)
        btnEmojiBackZhuyin = view.findViewById(R.id.btn_emoji_back_zhuyin)
        tabEmoji = view.findViewById(R.id.tab_emoji)
        tabKaomoji = view.findViewById(R.id.tab_kaomoji)
        tabRichSymbols = view.findViewById(R.id.tab_rich_symbols)
        btnEmojiBackspace = view.findViewById(R.id.btn_emoji_backspace)

        main3x3Buttons.clear()
        val slotIds = intArrayOf(
            R.id.key_slot_0,
            R.id.key_slot_1,
            R.id.key_slot_2,
            R.id.key_slot_3,
            R.id.key_slot_4,
            R.id.key_slot_5,
            R.id.key_slot_6,
            R.id.key_slot_7,
            R.id.key_slot_8
        )
        for (id in slotIds) {
            main3x3Buttons.add(view.findViewById(id))
        }
    }

    /**
     * Pre-allocates reusable candidate & reading chip views once so rapid typing performs
     * ZERO view allocations and ZERO drawable allocations on the UI thread.
     */
    private fun initViewPools(ctx: Context) {
        val candidatesBox = containerCandidates ?: return
        candidatesBox.removeAllViews()
        candidateTextPool.clear()
        candidateDividerPool.clear()

        val emptyTv = TextView(ctx).apply {
            text = getString(R.string.no_candidates_hint)
            gravity = Gravity.CENTER_VERTICAL
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(dp(14), 0, dp(14), 0)
            visibility = View.GONE
        }
        emptyCandidateHintView = emptyTv
        candidatesBox.addView(emptyTv)

        for (i in 0 until CANDIDATE_POOL_SIZE) {
            if (i > 0) {
                val div = View(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(1), dp(22)).apply {
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    visibility = View.GONE
                }
                candidateDividerPool.add(div)
                candidatesBox.addView(div)
            }
            val tv = TextView(ctx).apply {
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                maxLines = 1
                includeFontPadding = false
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f)
                setPadding(dp(17), 0, dp(17), 0)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                visibility = View.GONE
                attachCrispDownHaptic(this)
                setOnClickListener {
                    dismissCandidateActionBar()
                    if (activeEditIndex != null) {
                        applyInPlaceNodeOverride(i)
                    } else if (inputTokens.isNotEmpty()) {
                        val candidate = lastQueryResult.candidates.getOrNull(i) ?: return@setOnClickListener
                        commitCandidate(candidate)
                    } else {
                        val assoc = nextWordAssociations.getOrNull(i) ?: return@setOnClickListener
                        commitAssociationWord(assoc)
                    }
                }
                setOnLongClickListener {
                    val word = when {
                        activeEditIndex != null -> editPositionCandidates.getOrNull(i)?.entry?.word
                        inputTokens.isNotEmpty() -> lastQueryResult.candidates.getOrNull(i)?.entry?.word
                        else -> nextWordAssociations.getOrNull(i)
                    } ?: return@setOnLongClickListener false
                    performKeyTapHaptic(this)
                    showCandidateActionBar(word)
                    true
                }
            }
            candidateTextPool.add(tv)
            candidatesBox.addView(tv)
        }

        val readingsBox = containerComposingReadings ?: return
        readingsBox.removeAllViews()
        composingCharPool.clear()
        composingCharDivider = null
        readingChipPool.clear()
        lastReadingTexts.clear()
        lastReadingStates.clear()
        lastReadingThemeBg = 0

        val resetChip = TextView(ctx).apply {
            text = getString(R.string.key_any_tone)
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            includeFontPadding = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(dp(11), dp(4), dp(11), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(30)
            ).apply { marginEnd = dp(8) }
            visibility = View.GONE
            attachCrispDownHaptic(this)
            setOnClickListener { onClearToneOrReadingFilter() }
        }
        resetFilterChipView = resetChip
        readingsBox.addView(resetChip)

        for (i in 0 until READING_POOL_SIZE) {
            val chip = TextView(ctx).apply {
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                includeFontPadding = false
                maxLines = 1
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
                setPadding(dp(11), dp(4), dp(11), dp(4))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(30)
                ).apply { marginEnd = dp(6) }
                visibility = View.GONE
                attachCrispDownHaptic(this)
                setOnClickListener { v ->
                    val reading = v.getTag(R.id.container_composing_readings) as? String
                        ?: return@setOnClickListener
                    lockedReading = if (lockedReading == reading) null else reading
                    scheduleCandidatesRefresh()
                }
            }
            readingChipPool.add(chip)
            lastReadingTexts.add(null)
            lastReadingStates.add(-1)
            readingsBox.addView(chip)
        }
    }

    private fun currentPalette(): KeyboardThemePalette {
        val ctx = themedContext ?: this
        return activePalette ?: KeyboardThemePalette.resolve(ctx, activeThemePreset).also {
            activePalette = it
        }
    }

    private fun applyThemeToAllViews(ctx: Context) {
        val palette = currentPalette()
        val keyCorner = dpFloat(KEY_CORNER_DP)
        val pillCorner = dpFloat(ENTER_PILL_CORNER_DP)
        val shadowPx = dp(KEY_SHADOW_DP)
        val iconBtnCorner = dpFloat(18)

        rootView?.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        keyboardBody?.setBackgroundColor(palette.keyboardBg)
        barComposingStrip?.background = android.graphics.drawable.GradientDrawable().apply {
            setColor(palette.composingStripBg)
            val r = dpFloat(12)
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        }
        panelExpandedCandidates?.setBackgroundColor(palette.keyboardBg)
        panelEmoji?.setBackgroundColor(palette.keyboardBg)

        // Top toolbar buttons
        updateEmojiButtonVisual(palette, iconBtnCorner)
        updateTranslateButtonVisual(palette, iconBtnCorner)
        updateVoiceButtonVisual(palette, iconBtnCorner)
        updateTranslateBarTheme(palette)
        updateLangButtonVisual(palette, iconBtnCorner)
        dividerToolbarGroup?.setBackgroundColor(palette.dividerColor)
        updateKeyboardToggleVisual(palette, iconBtnCorner)
        btnOpenSettings?.apply {
            background = palette.buildToolbarButtonDrawable(false, iconBtnCorner)
            imageTintList = ColorStateList.valueOf(palette.toolbarIconTint)
        }
        btnHideKeyboard?.apply {
            background = palette.buildToolbarButtonDrawable(false, iconBtnCorner)
            imageTintList = ColorStateList.valueOf(palette.toolbarIconTint)
        }
        btnAssocEmoji?.apply {
            background = palette.buildToolbarButtonDrawable(false, iconBtnCorner)
            imageTintList = ColorStateList.valueOf(palette.toolbarIconTint)
        }
        btnExpandCandidates?.apply {
            background = palette.buildToolbarButtonDrawable(isCandidatesExpanded, iconBtnCorner)
            imageTintList = ColorStateList.valueOf(
                if (isCandidatesExpanded) palette.toolbarActiveTint else palette.toolbarIconTint
            )
        }
        btnCollapseExpanded?.apply {
            background = palette.buildToolbarButtonDrawable(false, iconBtnCorner)
            imageTintList = ColorStateList.valueOf(palette.toolbarIconTint)
        }
        barCandidateAction?.setBackgroundColor(palette.keyboardBg)
        tvCandActionWord?.setTextColor(palette.keyPrimaryText)
        val actionCorner = dpFloat(10)
        btnCandDemote?.apply {
            background = palette.buildChipDrawable(true, actionCorner)
            setTextColor(palette.keyAccentText)
        }
        btnCandDeleteUser?.apply {
            background = palette.buildChipDrawable(false, actionCorner)
            setTextColor(palette.keySelectedText)
        }
        btnCandCancel?.apply {
            background = palette.buildToolbarButtonDrawable(false, actionCorner)
            setTextColor(palette.keyPrimarySubText)
        }

        // Pooled candidate & reading views styling
        emptyCandidateHintView?.setTextColor(palette.keyPrimarySubText)
        val candCorner = dpFloat(10)
        for (tv in candidateTextPool) {
            tv.setTextColor(palette.keyPrimaryText)
            tv.background = palette.buildToolbarButtonDrawable(false, candCorner)
        }
        for (div in candidateDividerPool) {
            div.setBackgroundColor(palette.dividerColor)
        }
        resetFilterChipView?.apply {
            setTextColor(palette.keySelectedText)
            background = palette.buildChipDrawable(false, dpFloat(10))
        }

        // Main 3x3 + Row 4 Zhuyin primary keys
        for (btn in main3x3Buttons) {
            btn.background = palette.buildPrimaryKeyDrawable(keyCorner, shadowPx)
            btn.setTextColor(palette.keyPrimaryText)
        }
        keySlot9Ten?.apply {
            background = palette.buildPrimaryKeyDrawable(keyCorner, shadowPx)
            setTextColor(palette.keyPrimaryText)
        }
        keySlot9Eleven?.apply {
            background = palette.buildPrimaryKeyDrawable(keyCorner, shadowPx)
            setTextColor(palette.keyPrimaryText)
        }
        keySlot10Eleven?.apply {
            background = palette.buildPrimaryKeyDrawable(keyCorner, shadowPx)
            setTextColor(palette.keyPrimaryText)
        }

        // Function & bottom keys
        keyBackspace?.apply {
            background = palette.buildFunctionKeyDrawable(keyCorner, shadowPx)
            imageTintList = ColorStateList.valueOf(palette.keyFuncIconTint)
        }
        keyRight2?.background = palette.buildFunctionKeyDrawable(keyCorner, shadowPx)
        iconRight2?.imageTintList = ColorStateList.valueOf(palette.keyFuncIconTint)
        textRight2?.setTextColor(palette.keyFuncText)

        keyMode123Ten?.apply {
            background = palette.buildFunctionKeyDrawable(keyCorner, shadowPx)
            setTextColor(palette.keyFuncText)
        }
        keyModeAbcTen?.apply {
            background = palette.buildFunctionKeyDrawable(keyCorner, shadowPx)
            imageTintList = ColorStateList.valueOf(palette.keyFuncIconTint)
        }
        keyMode123Eleven?.apply {
            background = palette.buildFunctionKeyDrawable(keyCorner, shadowPx)
            setTextColor(palette.keyFuncText)
        }
        keyEnterTen?.apply {
            background = palette.buildAccentKeyDrawable(pillCorner, shadowPx)
            imageTintList = ColorStateList.valueOf(palette.keyAccentIconTint)
        }
        keyEnterEleven?.apply {
            background = palette.buildAccentKeyDrawable(pillCorner, shadowPx)
            imageTintList = ColorStateList.valueOf(palette.keyAccentIconTint)
        }

        // Emoji panel bottom controls
        btnEmojiBackZhuyin?.apply {
            background = palette.buildFunctionKeyDrawable(keyCorner, shadowPx)
            setTextColor(palette.keyFuncText)
        }
        btnEmojiBackspace?.apply {
            background = palette.buildFunctionKeyDrawable(keyCorner, shadowPx)
            imageTintList = ColorStateList.valueOf(palette.keyFuncIconTint)
        }
        updateEmojiTabVisuals(palette)

        updateDynamicSideKeys(force = true)
    }

    private fun updateEmojiButtonVisual(palette: KeyboardThemePalette, cornerPx: Float = dpFloat(18)) {
        val active = currentMode == KeyboardMode.EMOJI
        if (lastEmojiToggleActive == active && lastEmojiToggleTint == palette.toolbarActiveTint) {
            return
        }
        lastEmojiToggleActive = active
        lastEmojiToggleTint = palette.toolbarActiveTint
        btnEmojiToggle?.apply {
            background = palette.buildToolbarButtonDrawable(active, cornerPx)
            imageTintList = ColorStateList.valueOf(
                if (active) palette.toolbarActiveTint else palette.toolbarIconTint
            )
        }
    }

    private fun updateLangButtonVisual(palette: KeyboardThemePalette, cornerPx: Float = dpFloat(18)) {
        val active = currentMode == KeyboardMode.ABC
        if (lastLangToggleActive == active && lastLangToggleTint == palette.toolbarActiveTint) {
            return
        }
        lastLangToggleActive = active
        lastLangToggleTint = palette.toolbarActiveTint
        btnTopLang?.apply {
            background = palette.buildToolbarButtonDrawable(active, cornerPx)
            imageTintList = ColorStateList.valueOf(
                if (active) palette.toolbarActiveTint else palette.toolbarIconTint
            )
        }
    }

    private fun showSystemInputMethodPicker() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
        imm?.showInputMethodPicker()
    }

    private fun updateTranslateButtonVisual(palette: KeyboardThemePalette, cornerPx: Float = dpFloat(18)) {
        btnTranslateToggle?.apply {
            background = palette.buildToolbarButtonDrawable(isTranslateBarExpanded, cornerPx)
            imageTintList = ColorStateList.valueOf(
                if (isTranslateBarExpanded) palette.toolbarActiveTint else palette.toolbarIconTint
            )
        }
    }

    private fun updateTranslateBarTheme(palette: KeyboardThemePalette) {
        val pillCorner = dpFloat(16)
        val dirBindings = listOf(
            btnTrZhEn to TranslateDirection.ZH_TO_EN,
            btnTrEnZh to TranslateDirection.EN_TO_ZH,
            btnTrZhJa to TranslateDirection.ZH_TO_JA
        )
        for ((btn, dir) in dirBindings) {
            if (btn == null) continue
            val selected = currentTranslateDir == dir
            btn.background = palette.buildChipDrawable(selected, pillCorner)
            btn.setTextColor(if (selected) palette.keyAccentText else palette.keyFuncText)
            btn.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
        }
        btnTrExecute?.apply {
            background = palette.buildAccentKeyDrawable(pillCorner, dp(KEY_SHADOW_DP))
            setTextColor(palette.keyAccentText)
            setTypeface(null, Typeface.BOLD)
        }
        tvTrPreview?.apply {
            val hasResult = pendingTranslateResult != null
            background = palette.buildChipDrawable(hasResult, pillCorner)
            setTextColor(if (hasResult) palette.keyAccentText else palette.keyFuncText)
        }
        btnTrDismissPreview?.apply {
            background = palette.buildToolbarButtonDrawable(false, dpFloat(14))
            setTextColor(palette.toolbarIconTint)
        }
    }

    private fun setupToolbarControls() {
        btnEmojiToggle?.let { btn ->
            attachCrispDownHaptic(btn)
            btn.setOnClickListener {
                if (currentMode == KeyboardMode.EMOJI) {
                    switchMode(KeyboardMode.ZHUYIN)
                } else {
                    commitComposingTopIfNeeded()
                    switchMode(KeyboardMode.EMOJI)
                }
            }
        }

        btnVoiceToggle?.let { btn ->
            attachCrispDownHaptic(btn)
            btn.setOnClickListener { onVoiceToggleTapped() }
        }

        btnTranslateToggle?.let { btn ->
            attachCrispDownHaptic(btn)
            btn.setOnClickListener {
                isTranslateBarExpanded = !isTranslateBarExpanded
                barTranslate?.visibility = if (isTranslateBarExpanded) View.VISIBLE else View.GONE
                if (!isTranslateBarExpanded) {
                    dismissTranslatePreview()
                }
                val palette = currentPalette()
                updateTranslateButtonVisual(palette)
                updateTranslateBarTheme(palette)
            }
        }

        val dirClicks = listOf(
            btnTrZhEn to TranslateDirection.ZH_TO_EN,
            btnTrEnZh to TranslateDirection.EN_TO_ZH,
            btnTrZhJa to TranslateDirection.ZH_TO_JA
        )
        for ((btn, dir) in dirClicks) {
            if (btn == null) continue
            attachCrispDownHaptic(btn)
            btn.setOnClickListener {
                currentTranslateDir = dir
                updateTranslateBarTheme(currentPalette())
            }
        }

        btnTrExecute?.let { btn ->
            attachCrispDownHaptic(btn)
            btn.setOnClickListener { executeOfflineTranslation() }
        }

        tvTrPreview?.let { tv ->
            attachCrispDownHaptic(tv)
            tv.setOnClickListener { applyPendingTranslation() }
        }

        btnTrDismissPreview?.let { btn ->
            attachCrispDownHaptic(btn)
            btn.setOnClickListener { dismissTranslatePreview() }
        }

        btnTopLang?.let { btn ->
            attachCrispDownHaptic(btn)
            btn.setOnClickListener {
                commitComposingTopIfNeeded()
                switchMode(if (currentMode == KeyboardMode.ABC) KeyboardMode.ZHUYIN else KeyboardMode.ABC)
            }
            btn.setOnLongClickListener {
                performLongPressHaptic(it)
                showSystemInputMethodPicker()
                true
            }
        }

        btnKeyboardToggle?.let { btn ->
            attachCrispDownHaptic(btn)
            btn.setOnClickListener {
                val nextMode = prefs.inputKeyboardMode.next()
                prefs.inputKeyboardMode = nextMode
                applyFullKeyboardToggleLive()
            }
        }

        btnOpenSettings?.let { btn ->
            attachCrispDownHaptic(btn)
            btn.setOnClickListener { openSettingsActivity() }
        }

        btnHideKeyboard?.let { btn ->
            attachCrispDownHaptic(btn)
            btn.setOnClickListener {
                resetAllKeyInteractions()
                requestHideSelf(0)
            }
        }

        btnAssocEmoji?.let { btn ->
            attachCrispDownHaptic(btn)
            btn.setOnClickListener {
                associationJob?.cancel()
                associationGeneration++
                nextWordAssociations = emptyList()
                switchMode(KeyboardMode.EMOJI)
            }
        }

        btnExpandCandidates?.let { btn ->
            attachCrispDownHaptic(btn)
            btn.setOnClickListener {
                dismissCandidateActionBar()
                if (inputTokens.isEmpty()) return@setOnClickListener
                isCandidatesExpanded = !isCandidatesExpanded
                expandedToneFilter = ZhuyinTone.ANY
                if (isCandidatesExpanded) {
                    ensureQueryUpToDate(maxResults = 80) { renderTopBarsAndCandidates() }
                } else {
                    renderTopBarsAndCandidates()
                }
            }
        }

        btnCollapseExpanded?.let { btn ->
            attachCrispDownHaptic(btn)
            btn.setOnClickListener {
                dismissCandidateActionBar()
                isCandidatesExpanded = false
                expandedToneFilter = ZhuyinTone.ANY
                renderTopBarsAndCandidates()
            }
        }

        btnCandDemote?.let { btn ->
            attachCrispDownHaptic(btn)
            btn.setOnClickListener {
                val word = pendingActionWord ?: return@setOnClickListener
                dismissCandidateActionBar()
                serviceScope.launch(learningDispatcher) {
                    userDictStore.demoteWord(word)
                    engine.invalidateCache()
                    withContext(Dispatchers.Main) {
                        if (inputTokens.isNotEmpty()) {
                            if (activeEditIndex != null) {
                                val idx = activeEditIndex!!
                                activeEditSentence?.let { selectEditPosition(idx, it) }
                            } else {
                                scheduleCandidatesRefresh(forceFullQuery = true)
                            }
                        } else {
                            nextWordAssociations = nextWordAssociations.filterNot { it == word }
                            renderTopBarsAndCandidates()
                        }
                    }
                }
            }
        }

        btnCandDeleteUser?.let { btn ->
            attachCrispDownHaptic(btn)
            btn.setOnClickListener {
                val word = pendingActionWord ?: return@setOnClickListener
                dismissCandidateActionBar()
                serviceScope.launch(learningDispatcher) {
                    userDictStore.deleteUserWord(word)
                    engine.invalidateCache()
                    withContext(Dispatchers.Main) {
                        if (inputTokens.isNotEmpty()) {
                            if (activeEditIndex != null) {
                                val idx = activeEditIndex!!
                                activeEditSentence?.let { selectEditPosition(idx, it) }
                            } else {
                                scheduleCandidatesRefresh(forceFullQuery = true)
                            }
                        } else {
                            nextWordAssociations = nextWordAssociations.filterNot { it == word }
                            renderTopBarsAndCandidates()
                        }
                    }
                }
            }
        }

        btnCandCancel?.let { btn ->
            attachCrispDownHaptic(btn)
            btn.setOnClickListener { dismissCandidateActionBar() }
        }
    }

    private fun executeOfflineTranslation() {
        commitComposingTopIfNeeded { executeOfflineTranslationAfterCommit() }
    }

    private fun executeOfflineTranslationAfterCommit() {
        val ic = currentInputConnection
        val selected = ic?.getSelectedText(0)?.toString().orEmpty()
        val wasSelection = selected.isNotBlank()
        val sourceText = if (wasSelection) {
            selected
        } else {
            ic?.getTextBeforeCursor(TRANSLATE_CONTEXT_CHAR_LIMIT, 0)?.toString().orEmpty()
        }

        if (sourceText.isBlank()) {
            showTranslatePreview(getString(R.string.tr_no_text), resultText = null)
            return
        }

        pendingTranslateOriginal = sourceText
        pendingTranslateWasSelection = wasSelection
        pendingTranslateResult = null
        val reqId = ++translateRequestId

        showTranslatePreview(getString(R.string.tr_translating), resultText = null)
        translateHelper.translate(
            direction = currentTranslateDir,
            sourceText = sourceText,
            onDownloadingModel = {
                if (reqId == translateRequestId) {
                    showTranslatePreview(getString(R.string.tr_downloading_model), resultText = null)
                }
            },
            onSuccess = { translated ->
                if (reqId == translateRequestId) {
                    showTranslatePreview("✓ $translated", resultText = translated)
                }
            },
            onError = { errMsg ->
                if (reqId == translateRequestId) {
                    showTranslatePreview(errMsg, resultText = null)
                }
            }
        )
    }

    private fun showTranslatePreview(displayText: String, resultText: String?) {
        pendingTranslateResult = resultText
        tvTrPreview?.text = displayText
        barTranslatePreview?.visibility = View.VISIBLE
        updateTranslateBarTheme(currentPalette())
    }

    private fun applyPendingTranslation() {
        val translated = pendingTranslateResult ?: return
        val original = pendingTranslateOriginal ?: return
        val ic = currentInputConnection ?: return

        lastCommitUndo = null
        pendingInternalCursorEvents++
        if (pendingTranslateWasSelection) {
            ic.commitText(translated, 1)
            syncCachedTextBeforeCursor()
        } else {
            ic.beginBatchEdit()
            ic.deleteSurroundingText(original.length, 0)
            ic.commitText(translated, 1)
            ic.endBatchEdit()
            trimCachedTextBefore(original.length)
            appendCachedTextBefore(translated)
        }
        dismissTranslatePreview()
    }

    private fun dismissTranslatePreview() {
        translateRequestId++
        pendingTranslateOriginal = null
        pendingTranslateResult = null
        barTranslatePreview?.visibility = View.GONE
    }

    private fun openSettingsActivity() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { startActivity(intent) }
    }

    private fun applyFiveToneBarVisibility() {
        val show = currentMode == KeyboardMode.ZHUYIN && prefs.inputKeyboardMode == InputKeyboardMode.NINE_GRID && prefs.showFiveToneBar
        setVisibilityIfChanged(rowFiveTones, if (show) View.VISIBLE else View.GONE)
    }

    private fun setVisibilityIfChanged(view: View?, visibility: Int) {
        if (view != null && view.visibility != visibility) {
            view.visibility = visibility
        }
    }

    private fun setupZhuyinControls() {
        // Optional five-tone bar buttons
        val toneBindings = listOf(
            btnTone1 to ZhuyinTone.FIRST,
            btnTone2 to ZhuyinTone.SECOND,
            btnTone3 to ZhuyinTone.THIRD,
            btnTone4 to ZhuyinTone.FOURTH,
            btnTone5 to ZhuyinTone.NEUTRAL
        )
        for ((btn, tone) in toneBindings) {
            if (btn == null) continue
            attachFastTapKey(btn) { onToneKeyTapped(tone) }
        }

        // Left column: Idle (， / 。 / ？) <-> Composing (ˊ / ˇ / ˋ)
        keyLeft0?.let { btn ->
            attachFastTapWithIdleLongPress(
                view = btn,
                onTap = {
                    if (inputTokens.isNotEmpty()) {
                        onToneKeyTapped(ZhuyinTone.SECOND)
                    } else {
                        clearCommittedContext()
                        commitPlainText("，")
                    }
                },
                onIdleLongPress = { anchor ->
                    if (inputTokens.isEmpty()) {
                        showQuickPunctuationPopup(anchor, listOf("，", "、", "；", "：", "～"))
                        true
                    } else {
                        false
                    }
                }
            )
        }
        keyLeft1?.let { btn ->
            attachFastTapWithIdleLongPress(
                view = btn,
                onTap = {
                    if (inputTokens.isNotEmpty()) {
                        onToneKeyTapped(ZhuyinTone.THIRD)
                    } else {
                        clearCommittedContext()
                        commitPlainText("。")
                    }
                },
                onIdleLongPress = { anchor ->
                    if (inputTokens.isEmpty()) {
                        showQuickPunctuationPopup(anchor, listOf("。", "…", "「」", "『』", "．"))
                        true
                    } else {
                        false
                    }
                }
            )
        }
        keyLeft2?.let { btn ->
            attachFastTapWithIdleLongPress(
                view = btn,
                onTap = {
                    if (inputTokens.isNotEmpty()) {
                        onToneKeyTapped(ZhuyinTone.FOURTH)
                    } else {
                        clearCommittedContext()
                        commitPlainText("？")
                    }
                },
                onIdleLongPress = { anchor ->
                    if (inputTokens.isEmpty()) {
                        showQuickPunctuationPopup(anchor, listOf("？", "！", "（）", "《》", "—"))
                        true
                    } else {
                        false
                    }
                }
            )
        }

        // Right column: Row 1 Backspace, Row 2 Clear/Undo or 、, Row 3 ˙ or ！
        keyBackspace?.let { attachRepeatableBackspace(it) }

        keyRight2?.let { btn ->
            attachFastTapWithIdleLongPress(
                view = btn,
                onTap = {
                    if (inputTokens.isNotEmpty() || lastClearedTokens.isNotEmpty()) {
                        onRetypeOrUndoTapped()
                    } else {
                        clearCommittedContext()
                        commitPlainText("、")
                    }
                },
                onIdleLongPress = { anchor ->
                    if (inputTokens.isEmpty() && lastClearedTokens.isEmpty()) {
                        showQuickPunctuationPopup(anchor, listOf("、", "：", "；", "／", "—"))
                        true
                    } else {
                        false
                    }
                }
            )
        }

        keyRight3?.let { btn ->
            attachFastTapWithIdleLongPress(
                view = btn,
                onTap = {
                    if (inputTokens.isNotEmpty()) {
                        onToneKeyTapped(ZhuyinTone.NEUTRAL)
                    } else {
                        clearCommittedContext()
                        commitPlainText("！")
                    }
                },
                onIdleLongPress = { anchor ->
                    if (inputTokens.isEmpty()) {
                        showQuickPunctuationPopup(anchor, listOf("！", "～", "@", "#", "%"))
                        true
                    } else {
                        false
                    }
                }
            )
        }

        // Row 4 (10-group & 11-group controls)
        val openSymbols = View.OnClickListener {
            commitComposingTopIfNeeded()
            symbolPageIndex = 0
            // switchMode -> ensureSymbolsPanelBuilt: rebuilds only if the
            // panel is unbuilt or showing the other page (previously this
            // rebuilt ~45 keys on every 123 tap).
            switchMode(KeyboardMode.SYMBOLS)
        }
        keyMode123Ten?.let { attachCrispDownHaptic(it); it.setOnClickListener(openSymbols) }
        keyMode123Eleven?.let { attachCrispDownHaptic(it); it.setOnClickListener(openSymbols) }

        keyModeAbcTen?.let { btn ->
            attachFastTapWithIdleLongPress(
                view = btn,
                onTap = {
                    commitComposingTopIfNeeded()
                    switchMode(KeyboardMode.ABC)
                },
                onIdleLongPress = {
                    showSystemInputMethodPicker()
                    true
                }
            )
        }

        keySpaceTen?.let { attachSpacebarCursorScrub(it) { onZhuyinSpaceTapped() } }
        keySpaceEleven?.let { attachSpacebarCursorScrub(it) { onZhuyinSpaceTapped() } }
        keyEnterTen?.let { attachFastTapKey(it) { onEnterKeyTapped() } }
        keyEnterEleven?.let { attachFastTapKey(it) { onEnterKeyTapped() } }
    }

    private fun setupEmojiControls() {
        btnEmojiBackZhuyin?.let { btn ->
            attachCrispDownHaptic(btn)
            btn.setOnClickListener { switchMode(KeyboardMode.ZHUYIN) }
        }
        tabEmoji?.let { btn ->
            attachCrispDownHaptic(btn)
            btn.setOnClickListener { selectEmojiTab(EmojiTab.EMOJI) }
        }
        tabKaomoji?.let { btn ->
            attachCrispDownHaptic(btn)
            btn.setOnClickListener { selectEmojiTab(EmojiTab.KAOMOJI) }
        }
        tabRichSymbols?.let { btn ->
            attachCrispDownHaptic(btn)
            btn.setOnClickListener { selectEmojiTab(EmojiTab.SYMBOLS) }
        }
        btnEmojiBackspace?.let { attachRepeatableBackspace(it) }
    }

    private fun selectEmojiTab(tab: EmojiTab) {
        if (currentEmojiTab == tab && !emojiGridNeedsRebuild) return
        currentEmojiTab = tab
        emojiGridNeedsRebuild = true
        updateEmojiTabVisuals(currentPalette())
        themedContext?.let { renderEmojiGrid(it) }
    }

    private fun updateEmojiTabVisuals(palette: KeyboardThemePalette) {
        val corner = dpFloat(KEY_CORNER_DP)
        val shadow = dp(KEY_SHADOW_DP)
        val bindings = listOf(
            tabEmoji to EmojiTab.EMOJI,
            tabKaomoji to EmojiTab.KAOMOJI,
            tabRichSymbols to EmojiTab.SYMBOLS
        )
        for ((btn, tab) in bindings) {
            if (btn == null) continue
            val selected = currentEmojiTab == tab
            btn.background = if (selected) {
                palette.buildSelectedKeyDrawable(corner, shadow)
            } else {
                palette.buildFunctionKeyDrawable(corner, shadow)
            }
            btn.setTextColor(if (selected) palette.keySelectedText else palette.keyFuncText)
            btn.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
        }
    }

    private fun renderEmojiGrid(ctx: Context) {
        val container = containerEmojiGrid ?: return
        val palette = currentPalette()
        container.removeAllViews()
        emojiGridNeedsRebuild = false

        when (currentEmojiTab) {
            EmojiTab.EMOJI -> {
                val recent = prefs.getRecentEmojis()
                if (recent.isNotEmpty()) {
                    addEmojiSectionHeader(ctx, palette, getString(R.string.emoji_section_recent))
                    addGridItems(ctx, container, palette, recent, cols = 7, textSp = 23f, rowHeightDp = 42, isEmoji = true)
                    addEmojiSectionHeader(ctx, palette, getString(R.string.emoji_section_all))
                }
                addGridItems(ctx, container, palette, EmojiCatalog.EMOJIS, cols = 7, textSp = 23f, rowHeightDp = 42, isEmoji = true)
            }

            EmojiTab.KAOMOJI -> {
                addGridItems(ctx, container, palette, EmojiCatalog.KAOMOJIS, cols = 3, textSp = 13.5f, rowHeightDp = 42, isEmoji = false)
            }

            EmojiTab.SYMBOLS -> {
                addGridItems(ctx, container, palette, EmojiCatalog.RICH_SYMBOLS, cols = 6, textSp = 17.5f, rowHeightDp = 42, isEmoji = false)
            }
        }
        scrollEmojiGrid?.scrollTo(0, 0)
    }

    private fun addEmojiSectionHeader(ctx: Context, palette: KeyboardThemePalette, title: String) {
        val header = TextView(ctx).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTextColor(palette.keyPrimarySubText)
            setPadding(dp(6), dp(2), dp(6), dp(4))
        }
        containerEmojiGrid?.addView(header)
    }

    private fun addGridItems(
        ctx: Context,
        container: LinearLayout,
        palette: KeyboardThemePalette,
        items: List<String>,
        cols: Int,
        textSp: Float,
        rowHeightDp: Int,
        isEmoji: Boolean
    ) {
        val corner = dpFloat(8)
        val shadow = dp(KEY_SHADOW_DP)
        var idx = 0
        while (idx < items.size) {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(rowHeightDp)
                ).apply { bottomMargin = dp(4) }
            }
            for (c in 0 until cols) {
                val item = items.getOrNull(idx + c)
                if (item != null) {
                    val tv = TextView(ctx).apply {
                        text = item
                        gravity = Gravity.CENTER
                        isClickable = true
                        isFocusable = true
                        maxLines = 1
                        includeFontPadding = false
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp)
                        setTextColor(palette.keyPrimaryText)
                        background = if (isEmoji) {
                            palette.buildToolbarButtonDrawable(false, corner)
                        } else {
                            palette.buildPrimaryKeyDrawable(corner, shadow)
                        }
                        layoutParams = LinearLayout.LayoutParams(
                            0,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            1f
                        ).apply {
                            if (c < cols - 1) marginEnd = dp(4)
                        }
                        attachCrispDownHaptic(this)
                        setOnClickListener {
                            clearCommittedContext()
                            commitPlainText(item)
                            if (isEmoji) {
                                prefs.recordRecentEmoji(item)
                                emojiGridNeedsRebuild = true
                            }
                        }
                    }
                    row.addView(tv)
                } else {
                    row.addView(
                        View(ctx).apply {
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                                if (c < cols - 1) marginEnd = dp(4)
                            }
                        }
                    )
                }
            }
            container.addView(row)
            idx += cols
        }
    }

    /**
     * Dynamically binds the 3x3 Zhuyin keys plus the strictly 5-column aligned Row 4
     * (either 10-group row or 11-group row: ?123 | ㄈㄌㄝ | 空格 | ㄖㄥㄩ | Enter).
     */
    private fun bindMainGridSlots(preset: ZhuyinLayoutPreset) {
        val isEleven = preset.isElevenKeyLayout
        val fontSize = activeKeyFontSize

        swipeKeyViews.clear()

        fun styleZhuyinKey(btn: TextView, spec: KeySlotSpec) {
            swipeKeyViews.add(btn to spec.keyCode)
            btn.maxLines = 1
            btn.isSingleLine = true
            btn.gravity = Gravity.CENTER
            btn.text = spec.symbols
            btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, fontSize.spForSymbolCount(spec.symbols.length))
            btn.setOnClickListener(null)
            attachFlickAndLongPressKey(btn, spec.keyCode, preset)
        }

        for (slotIdx in 0..8) {
            val btn = main3x3Buttons.getOrNull(slotIdx) ?: continue
            val spec = preset.gridSlots.getOrNull(slotIdx) ?: continue
            styleZhuyinKey(btn, spec)
        }

        rowZhuyin4Ten?.visibility = if (isEleven) View.GONE else View.VISIBLE
        rowZhuyin4Eleven?.visibility = if (isEleven) View.VISIBLE else View.GONE

        val spec9 = preset.gridSlots.getOrNull(9)
        val spec10 = preset.gridSlots.getOrNull(10)

        if (isEleven) {
            if (spec9 != null) {
                keySlot9Eleven?.let { styleZhuyinKey(it, spec9) }
            }
            if (spec10 != null) {
                keySlot10Eleven?.let { styleZhuyinKey(it, spec10) }
            }
        } else {
            if (spec9 != null) {
                keySlot9Ten?.let { styleZhuyinKey(it, spec9) }
            }
        }
        boundLayoutPreset = preset
        boundKeyFontSize = activeKeyFontSize
    }

    /**
     * State-diffed update for side tone/punct keys, five-tone bar, and space hint.
     * Skips drawable allocations completely when composing/tone state hasn't changed.
     */
    private fun updateDynamicSideKeys(force: Boolean = false) {
        val composing = inputTokens.isNotEmpty()
        val trailingTone = trailingToneAnchor()
        val undoable = !composing && lastClearedTokens.isNotEmpty()

        if (!force &&
            composing == lastSideComposing &&
            trailingTone == lastSideTone &&
            undoable == lastSideUndoable
        ) {
            return
        }
        lastSideComposing = composing
        lastSideTone = trailingTone
        lastSideUndoable = undoable

        val palette = currentPalette()
        val keyCorner = dpFloat(KEY_CORNER_DP)
        val shadowPx = dp(KEY_SHADOW_DP)

        fun bindToneOrPunctKey(
            tv: TextView?,
            idleText: String,
            composingText: String,
            tone: ZhuyinTone
        ) {
            if (tv == null) return
            val selected = composing && trailingTone == tone
            tv.text = if (composing) composingText else idleText
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (composing) 22f else 18.5f)
            tv.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            tv.background = if (selected) {
                palette.buildSelectedKeyDrawable(keyCorner, shadowPx)
            } else {
                palette.buildFunctionKeyDrawable(keyCorner, shadowPx)
            }
            tv.setTextColor(if (selected) palette.keySelectedText else palette.keyFuncText)
        }

        bindToneOrPunctKey(keyLeft0, "，", "ˊ", ZhuyinTone.SECOND)
        bindToneOrPunctKey(keyLeft1, "。", "ˇ", ZhuyinTone.THIRD)
        bindToneOrPunctKey(keyLeft2, "？", "ˋ", ZhuyinTone.FOURTH)
        bindToneOrPunctKey(keyRight3, "！", "˙", ZhuyinTone.NEUTRAL)

        // Optional five-tone bar visuals (skip allocations when hidden)
        if (force || rowFiveTones?.visibility == View.VISIBLE) {
            val fiveToneCorner = dpFloat(8)
            val fiveToneButtons = arrayOf(
                btnTone1 to ZhuyinTone.FIRST,
                btnTone2 to ZhuyinTone.SECOND,
                btnTone3 to ZhuyinTone.THIRD,
                btnTone4 to ZhuyinTone.FOURTH,
                btnTone5 to ZhuyinTone.NEUTRAL
            )
            for ((btn, tone) in fiveToneButtons) {
                if (btn == null) continue
                val selected = composing && trailingTone == tone
                btn.background = if (selected) {
                    palette.buildSelectedKeyDrawable(fiveToneCorner, shadowPx)
                } else {
                    palette.buildFunctionKeyDrawable(fiveToneCorner, shadowPx)
                }
                btn.setTextColor(if (selected) palette.keySelectedText else palette.keyFuncText)
                btn.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            }
        }

        // Row 2 Right: Composing -> ic_refresh (Clear), Idle+undoable -> 復原, Idle -> 、
        if (composing) {
            iconRight2?.visibility = View.VISIBLE
            textRight2?.visibility = View.GONE
            keyRight2?.contentDescription = getString(R.string.key_retype)
        } else if (undoable) {
            iconRight2?.visibility = View.GONE
            textRight2?.visibility = View.VISIBLE
            textRight2?.text = getString(R.string.key_undo_clear)
            textRight2?.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            keyRight2?.contentDescription = getString(R.string.key_undo_clear)
        } else {
            iconRight2?.visibility = View.GONE
            textRight2?.visibility = View.VISIBLE
            textRight2?.text = "、"
            textRight2?.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18.5f)
            keyRight2?.contentDescription = getString(R.string.cd_clear_or_punct)
        }

        // Space key hint (update only the active row variant unless forced)
        val spaceText: String
        val spaceTextColor: Int
        val spaceSelected: Boolean
        when {
            !composing -> {
                spaceText = getString(R.string.key_space)
                spaceTextColor = palette.keyPrimarySubText
                spaceSelected = false
            }

            trailingTone == ZhuyinTone.FIRST -> {
                spaceText = getString(R.string.key_confirm_top)
                spaceTextColor = palette.keySelectedText
                spaceSelected = true
            }

            else -> {
                spaceText = getString(R.string.key_first_tone)
                spaceTextColor = palette.keyPrimarySubText
                spaceSelected = false
            }
        }
        val activeSpace = if (activeLayoutPreset.isElevenKeyLayout) keySpaceEleven else keySpaceTen
        val targets = if (force) listOfNotNull(keySpaceTen, keySpaceEleven) else listOfNotNull(activeSpace)
        for (sp in targets) {
            sp.text = spaceText
            sp.setTextColor(spaceTextColor)
            sp.background = if (spaceSelected) {
                palette.buildSelectedKeyDrawable(keyCorner, shadowPx)
            } else {
                palette.buildPrimaryKeyDrawable(keyCorner, shadowPx)
            }
        }
        updateEnterKeyIcons()
        if (prefs.useFullKeyboard) {
            canvasFullZhuyin?.rebuildLayout()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachFlickAndLongPressKey(
        keyView: View,
        keyCode: Char,
        preset: ZhuyinLayoutPreset
    ) {
        val flickThresholdPx = dp(FLICK_THRESHOLD_DP).toFloat()
        var downX = 0f
        var downY = 0f
        var flickTriggered = false
        var flickSymbol: Char? = null
        var longPressTriggered = false
        // Per-key pointer + long-press + tentative-token state:
        // Registers the digit IMMEDIATELY on ACTION_DOWN / ACTION_POINTER_DOWN
        // (matching Gboard's zero-latency feel instead of waiting 60-110ms for lift).
        // If the gesture turns into a flick or long-press, the exact token is
        // replaced or removed by reference identity (===), keeping overlapping
        // multi-touch taps strictly in finger-down order.
        var activePointerId = -1
        var tentativeToken: InputToken.Digit? = null
        var longPressRunnable: Runnable? = null
        val swipeTracker = SwipeGestureTracker()

        fun cancelOwnLongPress() {
            longPressRunnable?.let { mainHandler.removeCallbacks(it) }
            longPressRunnable = null
        }

        keyView.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                    if (activePointerId != -1) return@setOnTouchListener true
                    val idx = event.actionIndex
                    activePointerId = event.getPointerId(idx)
                    if (symbolPopup != null || flickPreviewPopup != null) dismissAllPopups()
                    v.isPressed = true
                    performKeyTapHaptic(v)
                    downX = event.getX(idx)
                    downY = event.getY(idx)
                    flickTriggered = false
                    flickSymbol = null
                    longPressTriggered = false
                    swipeTracker.reset(keyCode.toString())

                    val tok = InputToken.Digit(keyCode)
                    tentativeToken = if (onTentativeKeyDown(tok)) tok else null

                    val runnable = Runnable {
                        longPressRunnable = null
                        longPressTriggered = true
                        v.isPressed = false
                        dismissFlickPreviewPopup()
                        val pending = tentativeToken
                        tentativeToken = null
                        if (pending != null) {
                            removeTentativeToken(pending)
                        }
                        performLongPressHaptic(v)
                        showSymbolPickerPopup(v, keyCode, preset)
                    }
                    longPressRunnable = runnable
                    activeLongPressRunnable = runnable
                    mainHandler.postDelayed(runnable, LONG_PRESS_DELAY_MS)
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    if (longPressTriggered || activePointerId == -1) return@setOnTouchListener true
                    val idx = event.findPointerIndex(activePointerId)
                    if (idx < 0) return@setOnTouchListener true
                    val dx = event.getX(idx) - downX
                    val dy = event.getY(idx) - downY
                    val distance = hypot(dx.toDouble(), dy.toDouble()).toFloat()

                    // Glide typing: finger entered another Zhuyin key
                    // deeply -> swipe takes over, flick/long-press disarm,
                    // tentative digit is withdrawn and the whole path is
                    // entered on finger-up. Grazes keep flick behaviour.
                    if (prefs.swipeInputEnabled) {
                        val under = swipeKeyAtRaw(event.rawX, event.rawY)
                        val activated = swipeTracker.onMove(
                            under?.second?.toString(),
                            event.rawX,
                            event.rawY,
                            under?.first?.width?.toFloat() ?: 0f
                        )
                        if (activated) {
                            cancelOwnLongPress()
                            flickTriggered = false
                            flickSymbol = null
                            dismissFlickPreviewPopup()
                            val pending = tentativeToken
                            tentativeToken = null
                            if (pending != null) removeTentativeToken(pending)
                            performKeyTapHaptic(v)
                        }
                        if (swipeTracker.isActive) return@setOnTouchListener true
                    }

                    if (distance >= flickThresholdPx) {
                        cancelOwnLongPress()
                        val direction = if (abs(dx) >= abs(dy)) {
                            if (dx < 0f) ZhuyinLayout.FlickDirection.LEFT else ZhuyinLayout.FlickDirection.RIGHT
                        } else {
                            if (dy < 0f) ZhuyinLayout.FlickDirection.UP else ZhuyinLayout.FlickDirection.DOWN
                        }
                        val targetSymbol = preset.symbolForFlick(keyCode, direction)
                        if (targetSymbol != null && targetSymbol != flickSymbol) {
                            flickTriggered = true
                            flickSymbol = targetSymbol
                            showFlickPreviewPopup(v, targetSymbol)
                        }
                    } else if (flickTriggered) {
                        flickTriggered = false
                        flickSymbol = null
                        dismissFlickPreviewPopup()
                    }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                    if (event.getPointerId(event.actionIndex) != activePointerId) {
                        return@setOnTouchListener true
                    }
                    activePointerId = -1
                    cancelOwnLongPress()
                    v.isPressed = false
                    dismissFlickPreviewPopup()

                    val pending = tentativeToken
                    tentativeToken = null
                    val swipeKeys = swipeTracker.finish()
                    if (!longPressTriggered && swipeKeys.size >= 2) {
                        onSwipeKeyCodes(swipeKeys)
                    } else if (!longPressTriggered) {
                        val chosen = flickSymbol
                        if (flickTriggered && chosen != null) {
                            replaceTentativeToken(pending, chosen)
                        } else if (pending == null) {
                            onKeyCodeTapped(keyCode)
                        }
                    }
                    flickTriggered = false
                    flickSymbol = null
                    longPressTriggered = false
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    val wasActive = activePointerId != -1
                    activePointerId = -1
                    cancelOwnLongPress()
                    v.isPressed = false
                    dismissFlickPreviewPopup()
                    val pending = tentativeToken
                    tentativeToken = null
                    if (swipeTracker.isActive) {
                        // Cancelled glide: tentative already withdrawn,
                        // enter nothing.
                    } else if (wasActive && !longPressTriggered && pending == null) {
                        val chosen = flickSymbol
                        if (flickTriggered && chosen != null) {
                            onExactSymbolChosen(chosen)
                        } else {
                            onKeyCodeTapped(keyCode)
                        }
                    } else if (wasActive && !longPressTriggered && flickTriggered && flickSymbol != null) {
                        replaceTentativeToken(pending, flickSymbol!!)
                    }
                    flickTriggered = false
                    flickSymbol = null
                    longPressTriggered = false
                    true
                }

                else -> false
            }
        }
    }

    /** 9-grid glide hit-test in raw screen coordinates. */
    private fun swipeKeyAtRaw(rawX: Float, rawY: Float): Pair<View, Char>? {
        val loc = IntArray(2)
        for ((view, code) in swipeKeyViews) {
            if (view.visibility != View.VISIBLE || view.width <= 0) continue
            view.getLocationOnScreen(loc)
            if (rawX >= loc[0] && rawX < loc[0] + view.width &&
                rawY >= loc[1] && rawY < loc[1] + view.height
            ) {
                return view to code
            }
        }
        return null
    }

    /** Enter a finished 9-grid glide path as digit tokens in order. */
    private fun onSwipeKeyCodes(keyIds: List<String>) {
        voiceController?.cancel()
        var added = false
        for (id in keyIds) {
            val code = id.firstOrNull() ?: continue
            if (inputTokens.size >= MAX_COMPOSING_TOKENS) break
            inputTokens.add(InputToken.Digit(code))
            added = true
        }
        if (added) {
            lastCommitUndo = null
            lastClearedTokens = emptyList()
            isCandidatesExpanded = false
            lockedReading = null
            scheduleCandidatesRefresh()
        }
    }

    private fun onTentativeKeyDown(token: InputToken.Digit): Boolean {
        voiceController?.cancel()
        if (inputTokens.size >= MAX_COMPOSING_TOKENS) return false
        lastCommitUndo = null
        lastClearedTokens = emptyList()
        isCandidatesExpanded = false
        inputTokens.add(token)
        lockedReading = null
        scheduleCandidatesRefresh()
        return true
    }

    private fun replaceTentativeToken(token: InputToken.Digit?, symbol: Char) {
        if (token != null) {
            val idx = inputTokens.indexOfLast { it === token }
            if (idx >= 0) {
                lastCommitUndo = null
                lastClearedTokens = emptyList()
                isCandidatesExpanded = false
                inputTokens[idx] = InputToken.ExactSymbol(symbol)
                lockedReading = null
                scheduleCandidatesRefresh()
                return
            }
        }
        onExactSymbolChosen(symbol)
    }

    private fun removeTentativeToken(token: InputToken.Digit) {
        val idx = inputTokens.indexOfLast { it === token }
        if (idx >= 0) {
            inputTokens.removeAt(idx)
            lockedReading = null
            if (inputTokens.isEmpty()) {
                clearComposingState(updateConnection = true)
            } else {
                scheduleCandidatesRefresh()
            }
        }
    }

    /**
     * Fast tap key: fires on ACTION_DOWN / ACTION_POINTER_DOWN immediately
     * (visual + haptic + input recorded, never waiting for release or
     * query), and every overlapping finger registers exactly once.
     * Used for 41-key symbols/tones, tone side keys, space and enter,
     * where standard click handling loses rapid overlapping taps.
     * Click listener is kept for accessibility performClick; the touch
     * listener consumes events so it never double-fires.
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun attachFastTapKey(view: View, action: () -> Unit) {
        val tracker = MultiTouchTapTracker()
        view.setOnClickListener { action() }
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                    if (tracker.onDown(event.getPointerId(event.actionIndex))) {
                        v.isPressed = true
                        performKeyTapHaptic(v)
                        action()
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                    if (tracker.onUp(event.getPointerId(event.actionIndex))) {
                        v.isPressed = false
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    tracker.reset()
                    v.isPressed = false
                    true
                }
                else -> false
            }
        }
    }

    /**
     * Hybrid zero-latency key:
     * - When composing (e.g. tone keys), fires IMMEDIATELY on ACTION_DOWN just like [attachFastTapKey].
     * - When idle (e.g. punctuation / Globe keys), supports long-press popup or IME picker
     *   without emitting a stray tap character before the popup opens.
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun attachFastTapWithIdleLongPress(
        view: View,
        onTap: () -> Unit,
        onIdleLongPress: (View) -> Boolean
    ) {
        val tracker = MultiTouchTapTracker()
        var activePointerId = -1
        var firedOnDown = false
        var longPressFired = false
        var lpRunnable: Runnable? = null

        fun cancelLp() {
            lpRunnable?.let { mainHandler.removeCallbacks(it) }
            lpRunnable = null
        }

        view.setOnClickListener { onTap() }
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                    val pointerId = event.getPointerId(event.actionIndex)
                    if (tracker.onDown(pointerId)) {
                        activePointerId = pointerId
                        v.isPressed = true
                        performKeyTapHaptic(v)
                        longPressFired = false
                        if (inputTokens.isNotEmpty() && v !== keyModeAbcTen) {
                            firedOnDown = true
                            onTap()
                        } else {
                            firedOnDown = false
                            val r = Runnable {
                                lpRunnable = null
                                if (activePointerId == pointerId && onIdleLongPress(v)) {
                                    longPressFired = true
                                    v.isPressed = false
                                    performLongPressHaptic(v)
                                }
                            }
                            lpRunnable = r
                            activeLongPressRunnable = r
                            mainHandler.postDelayed(r, LONG_PRESS_DELAY_MS)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                    val pointerId = event.getPointerId(event.actionIndex)
                    if (tracker.onUp(pointerId)) {
                        cancelLp()
                        v.isPressed = false
                        if (activePointerId == pointerId) {
                            activePointerId = -1
                            if (!firedOnDown && !longPressFired) {
                                onTap()
                            }
                        }
                        firedOnDown = false
                        longPressFired = false
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    cancelLp()
                    tracker.reset()
                    activePointerId = -1
                    firedOnDown = false
                    longPressFired = false
                    v.isPressed = false
                    true
                }
                else -> false
            }
        }
    }

    private fun commitPairedBrackets(pair: String) {
        if (pair.length != 2) {
            commitPlainText(pair)
            return
        }
        clearCommittedContext()
        val ic = currentInputConnection ?: return
        lastCommitUndo = null
        pendingInternalCursorEvents += 2
        ic.beginBatchEdit()
        ic.commitText(pair, 1)
        ic.endBatchEdit()
        appendCachedTextBefore(pair)
        sendDownUpKeyEvents(KeyEvent.KEYCODE_DPAD_LEFT)
        trimCachedTextBefore(1)
    }

    /**
     * Triggers crisp linear-motor feedback immediately on ACTION_DOWN without consuming click events.
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun attachCrispDownHaptic(view: View) {
        view.setOnTouchListener { v, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                performKeyTapHaptic(v)
            }
            false
        }
    }

    private fun cancelActiveLongPress() {
        val r = activeLongPressRunnable ?: return
        mainHandler.removeCallbacks(r)
        activeLongPressRunnable = null
    }

    private fun clearPressedView(view: View? = activePressedKeyView) {
        val target = view ?: activePressedKeyView
        if (target != null) {
            target.isPressed = false
            target.jumpDrawablesToCurrentState()
            if (target == activePressedKeyView) {
                activePressedKeyView = null
            }
        }
    }

    private fun resetAllKeyInteractions() {
        cancelActiveLongPress()
        clearPressedView()
        stopContinuousDelete()
        canvasFullZhuyin?.clearPressedStates()
        if (symbolPopup != null || flickPreviewPopup != null) {
            dismissAllPopups()
        }
    }

    private fun showFlickPreviewPopup(anchor: View, symbol: Char) {
        if (!anchor.isAttachedToWindow) return
        val ctx = themedContext ?: this
        val palette = currentPalette()
        val existing = flickPreviewPopup
        if (existing != null && existing.isShowing) {
            (existing.contentView as? TextView)?.text = symbol.toString()
            return
        }
        dismissFlickPreviewPopup()

        val bubble = TextView(ctx).apply {
            text = symbol.toString()
            gravity = Gravity.CENTER
            includeFontPadding = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            setTextColor(palette.keyAccentText)
            background = palette.buildFlickBubbleDrawable(dpFloat(14))
            minWidth = dp(52)
            minHeight = dp(52)
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        bubble.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )

        val popup = PopupWindow(
            bubble,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            false
        ).apply {
            isTouchable = false
            isFocusable = false
            elevation = dp(8).toFloat()
        }

        val xOffset = (anchor.width - bubble.measuredWidth) / 2
        val yOffset = -(anchor.height + bubble.measuredHeight + dp(10))
        runCatching {
            popup.showAsDropDown(anchor, xOffset, yOffset)
            flickPreviewPopup = popup
        }
    }

    private fun dismissFlickPreviewPopup() {
        val popup = flickPreviewPopup ?: return
        runCatching { popup.dismiss() }
        flickPreviewPopup = null
    }

    private fun dismissAllPopups() {
        dismissSymbolPopup()
        dismissFlickPreviewPopup()
    }

    private fun buildSymbolsPanel(ctx: Context) {
        val panel = panelSymbols ?: return
        val existingSymEnter = panel.findViewWithTag<ImageView>(TAG_ENTER_KEY)
        if (existingSymEnter != null) {
            enterIconButtons.remove(existingSymEnter)
        }
        panel.removeAllViews()
        symbolRows.clear()

        val page0Rows = listOf(
            listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0"),
            listOf("「", "」", "『", "』", "（", "）", "？", "！", "、", "…"),
            listOf("～", "@", "#", "%", "&", "-", "+", "*", "/", "=")
        )
        val page0Row4Mid = listOf("，", "。", "：", "；", "(", ")", "\"", "'")

        val page1Rows = listOf(
            listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0"),
            listOf("《", "》", "【", "】", "〈", "〉", "—", "·", "￥", "＄"),
            listOf("$", "^", "_", "~", "|", "\\", "<", ">", "[", "]")
        )
        val page1Row4Mid = listOf("{", "}", "!", "?", ":", ";", ".", ",")

        val topRows = if (symbolPageIndex == 0) page0Rows else page1Rows
        val row4Mid = if (symbolPageIndex == 0) page0Row4Mid else page1Row4Mid

        val pairedBrackets = mapOf(
            "「" to "「」", "『" to "『』", "（" to "（）",
            "《" to "《》", "【" to "【】", "〈" to "〈〉",
            "(" to "()", "[" to "[]", "{" to "{}"
        )

        for (symbols in topRows) {
            val row = createHorizontalRow(ctx)
            symbols.forEachIndexed { index, sym ->
                val btn = createThemedTextKey(
                    ctx = ctx,
                    text = sym,
                    weight = 1f,
                    isFunction = false,
                    marginEndDp = if (index < symbols.lastIndex) 4 else 0
                )
                val pair = pairedBrackets[sym]
                if (pair != null) {
                    btn.setOnClickListener { commitPlainText(sym) }
                    btn.setOnLongClickListener {
                        performLongPressHaptic(it)
                        commitPairedBrackets(pair)
                        true
                    }
                } else {
                    btn.setOnClickListener { commitPlainText(sym) }
                }
                row.addView(btn)
            }
            symbolRows.add(row)
            panel.addView(row)
        }

        val row4 = createHorizontalRow(ctx)
        val pageToggleLabel = if (symbolPageIndex == 0) "1/2" else "2/2"
        val btnPage = createThemedTextKey(ctx, pageToggleLabel, 1.3f, true, 4)
        btnPage.setOnClickListener {
            symbolPageIndex = if (symbolPageIndex == 0) 1 else 0
            buildSymbolsPanel(ctx)
            symbolsPanelBuilt = true
            builtSymbolPageIndex = symbolPageIndex
            lastAppliedHeightSignature = null
            applyKeyboardHeight()
            updateEnterKeyIcons()
        }
        row4.addView(btnPage)

        for (sym in row4Mid) {
            val btn = createThemedTextKey(ctx, sym, 1f, false, 4)
            val pair = pairedBrackets[sym]
            if (pair != null) {
                btn.setOnClickListener { commitPlainText(sym) }
                btn.setOnLongClickListener {
                    performLongPressHaptic(it)
                    commitPairedBrackets(pair)
                    true
                }
            } else {
                btn.setOnClickListener { commitPlainText(sym) }
            }
            row4.addView(btn)
        }

        val btnBack = createThemedIconKey(
            ctx = ctx,
            iconRes = R.drawable.ic_backspace,
            cd = getString(R.string.cd_backspace),
            weight = 1.3f,
            isAccent = false,
            marginEndDp = 0
        )
        attachRepeatableBackspace(btnBack)
        row4.addView(btnBack)
        symbolRows.add(row4)
        panel.addView(row4)

        val bottomRow = createHorizontalRow(ctx, marginBottomDp = 0)
        val btnZhuyin = createThemedTextKey(ctx, getString(R.string.key_mode_zhuyin), 1.3f, true, 5)
        btnZhuyin.setOnClickListener { switchMode(KeyboardMode.ZHUYIN) }
        val btnAbc = createThemedTextKey(ctx, getString(R.string.key_mode_abc), 1.1f, true, 5)
        btnAbc.setOnClickListener { switchMode(KeyboardMode.ABC) }
        val btnSpace = createThemedTextKey(ctx, getString(R.string.key_space), 2.5f, false, 5)
        attachSpacebarCursorScrub(btnSpace, switchTargetMode = KeyboardMode.ZHUYIN) { commitPlainText(" ") }
        val btnEnter = createThemedIconKey(
            ctx = ctx,
            iconRes = R.drawable.ic_enter,
            cd = getString(R.string.cd_action_enter),
            weight = 1.4f,
            isAccent = true,
            marginEndDp = 0
        ).apply {
            tag = TAG_ENTER_KEY
            attachCrispDownHaptic(this)
            setOnClickListener { onEnterKeyTapped() }
        }
        enterIconButtons.add(btnEnter)

        bottomRow.addView(btnZhuyin)
        bottomRow.addView(btnAbc)
        bottomRow.addView(btnSpace)
        bottomRow.addView(btnEnter)
        symbolRows.add(bottomRow)
        panel.addView(bottomRow)
    }

    private fun buildAbcPanel(ctx: Context) {
        val panel = panelAbc ?: return
        val existingAbcEnter = panel.findViewWithTag<ImageView>(TAG_ENTER_KEY)
        if (existingAbcEnter != null) {
            enterIconButtons.remove(existingAbcEnter)
        }
        panel.removeAllViews()
        abcRows.clear()
        abcLetterButtons.clear()

        val row1Keys = listOf("q", "w", "e", "r", "t", "y", "u", "i", "o", "p")
        val row2Keys = listOf("a", "s", "d", "f", "g", "h", "j", "k", "l")
        val row3Keys = listOf("z", "x", "c", "v", "b", "n", "m")

        val row1 = createHorizontalRow(ctx)
        row1Keys.forEachIndexed { idx, letter ->
            row1.addView(createAbcLetterButton(ctx, letter, if (idx < row1Keys.lastIndex) 4 else 0))
        }
        abcRows.add(row1)
        panel.addView(row1)

        val row2 = createHorizontalRow(ctx)
        row2.setPadding(dp(14), 0, dp(14), 0)
        row2Keys.forEachIndexed { idx, letter ->
            row2.addView(createAbcLetterButton(ctx, letter, if (idx < row2Keys.lastIndex) 4 else 0))
        }
        abcRows.add(row2)
        panel.addView(row2)

        val row3 = createHorizontalRow(ctx)
        val shiftBtn = createThemedTextKey(ctx, "⇧", 1.45f, true, 4)
        shiftBtn.contentDescription = getString(R.string.cd_shift)
        shiftBtn.setOnClickListener {
            shiftState = when (shiftState) {
                ShiftState.OFF -> ShiftState.SINGLE_UPPER
                ShiftState.SINGLE_UPPER -> ShiftState.CAPS_LOCK
                ShiftState.CAPS_LOCK -> ShiftState.OFF
            }
            updateAbcKeyCase()
        }
        abcShiftButton = shiftBtn
        row3.addView(shiftBtn)

        row3Keys.forEach { letter ->
            row3.addView(createAbcLetterButton(ctx, letter, 4))
        }

        val backBtn = createThemedIconKey(
            ctx = ctx,
            iconRes = R.drawable.ic_backspace,
            cd = getString(R.string.cd_backspace),
            weight = 1.45f,
            isAccent = false,
            marginEndDp = 0
        )
        attachRepeatableBackspace(backBtn)
        row3.addView(backBtn)

        abcRows.add(row3)
        panel.addView(row3)

        val row4 = createHorizontalRow(ctx, marginBottomDp = 0)
        val btnZhuyin = createThemedTextKey(ctx, getString(R.string.key_mode_zhuyin), 1.3f, true, 5)
        btnZhuyin.setOnClickListener { switchMode(KeyboardMode.ZHUYIN) }
        val btnNum = createThemedTextKey(ctx, getString(R.string.key_mode_num_q), 1.0f, true, 5)
        btnNum.setOnClickListener { switchMode(KeyboardMode.SYMBOLS) }
        val btnComma = createThemedTextKey(ctx, ",", 0.75f, false, 5)
        btnComma.setOnClickListener { commitPlainText(",") }
        val btnSpace = createThemedTextKey(ctx, getString(R.string.key_space), 2.3f, false, 5)
        attachSpacebarCursorScrub(btnSpace, switchTargetMode = KeyboardMode.ZHUYIN) { commitPlainText(" ") }
        val btnDot = createThemedTextKey(ctx, ".", 0.75f, false, 5)
        btnDot.setOnClickListener { commitPlainText(".") }
        val btnEnter = createThemedIconKey(
            ctx = ctx,
            iconRes = R.drawable.ic_enter,
            cd = getString(R.string.cd_action_enter),
            weight = 1.35f,
            isAccent = true,
            marginEndDp = 0
        ).apply {
            tag = TAG_ENTER_KEY
            attachCrispDownHaptic(this)
            setOnClickListener { onEnterKeyTapped() }
        }
        enterIconButtons.add(btnEnter)

        row4.addView(btnZhuyin)
        row4.addView(btnNum)
        row4.addView(btnComma)
        row4.addView(btnSpace)
        row4.addView(btnDot)
        row4.addView(btnEnter)

        abcRows.add(row4)
        panel.addView(row4)
        updateAbcKeyCase()
    }

    private fun createAbcLetterButton(ctx: Context, lowerLetter: String, marginEndDp: Int): TextView {
        val btn = createThemedTextKey(ctx, lowerLetter, 1f, false, marginEndDp)
        btn.tag = lowerLetter
        btn.setOnClickListener { v ->
            val base = v.tag as String
            val out = if (shiftState == ShiftState.OFF) base else base.uppercase()
            commitPlainText(out)
            if (shiftState == ShiftState.SINGLE_UPPER) {
                shiftState = ShiftState.OFF
                updateAbcKeyCase()
            }
        }
        abcLetterButtons.add(btn)
        return btn
    }

    private fun updateAbcKeyCase() {
        val upper = shiftState != ShiftState.OFF
        for (btn in abcLetterButtons) {
            val base = btn.tag as String
            btn.text = if (upper) base.uppercase() else base
        }
        val palette = currentPalette()
        val keyCorner = dpFloat(KEY_CORNER_DP)
        val shadowPx = dp(KEY_SHADOW_DP)
        abcShiftButton?.let { shiftBtn ->
            shiftBtn.text = if (shiftState == ShiftState.CAPS_LOCK) "⇪" else "⇧"
            val active = shiftState != ShiftState.OFF
            shiftBtn.background = if (active) {
                palette.buildSelectedKeyDrawable(keyCorner, shadowPx)
            } else {
                palette.buildFunctionKeyDrawable(keyCorner, shadowPx)
            }
            shiftBtn.setTextColor(if (active) palette.keySelectedText else palette.keyFuncText)
        }
    }

    private fun createHorizontalRow(ctx: Context, marginBottomDp: Int = 6): LinearLayout {
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(prefs.keyboardHeightMode.keyHeightDp)
            ).apply {
                bottomMargin = dp(marginBottomDp)
            }
        }
    }

    private fun createThemedTextKey(
        ctx: Context,
        text: String,
        weight: Float,
        isFunction: Boolean,
        marginEndDp: Int
    ): TextView {
        val palette = currentPalette()
        val cornerPx = dpFloat(KEY_CORNER_DP)
        val shadowPx = dp(KEY_SHADOW_DP)
        return TextView(ctx).apply {
            this.text = text
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            includeFontPadding = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (text.length > 1) 14f else 17.5f)
            background = if (isFunction) {
                palette.buildFunctionKeyDrawable(cornerPx, shadowPx)
            } else {
                palette.buildPrimaryKeyDrawable(cornerPx, shadowPx)
            }
            setTextColor(if (isFunction) palette.keyFuncText else palette.keyPrimaryText)
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.MATCH_PARENT,
                weight
            ).apply {
                marginEnd = dp(marginEndDp)
            }
            attachCrispDownHaptic(this)
        }
    }

    private fun createThemedIconKey(
        ctx: Context,
        iconRes: Int,
        cd: String,
        weight: Float,
        isAccent: Boolean,
        marginEndDp: Int
    ): ImageView {
        val palette = currentPalette()
        val cornerPx = dpFloat(if (isAccent) ENTER_PILL_CORNER_DP else KEY_CORNER_DP)
        val shadowPx = dp(KEY_SHADOW_DP)
        return ImageView(ctx).apply {
            setImageResource(iconRes)
            contentDescription = cd
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            isClickable = true
            isFocusable = true
            val pad = dp(12)
            setPadding(pad, pad, pad, pad)
            background = if (isAccent) {
                palette.buildAccentKeyDrawable(cornerPx, shadowPx)
            } else {
                palette.buildFunctionKeyDrawable(cornerPx, shadowPx)
            }
            imageTintList = ColorStateList.valueOf(
                if (isAccent) palette.keyAccentIconTint else palette.keyFuncIconTint
            )
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.MATCH_PARENT,
                weight
            ).apply {
                marginEnd = dp(marginEndDp)
            }
        }
    }

    private fun updateKeyboardToggleVisual(
        palette: KeyboardThemePalette = currentPalette(),
        corner: Float = dpFloat(14)
    ) {
        val kbMode = prefs.inputKeyboardMode
        val isAltMode = kbMode != InputKeyboardMode.NINE_GRID
        val state = "${kbMode.prefValue}|${palette.toolbarActiveTint}|${palette.toolbarIconTint}"
        if (state == lastKeyboardToggleState) return
        lastKeyboardToggleState = state
        btnKeyboardToggle?.apply {
            text = kbMode.badgeLabel
            background = palette.buildToolbarButtonDrawable(isAltMode, corner)
            setTextColor(if (isAltMode) palette.toolbarActiveTint else palette.toolbarIconTint)
        }
    }

    private fun applyFullKeyboardToggleLive() {
        resetAllKeyInteractions()
        commitComposingTopIfNeeded()
        isCandidatesExpanded = false
        val targetLayout = effectiveDecoderLayout()
        if (engine.currentLayout != targetLayout) {
            rebuildEngineIndexAsync(targetLayout)
        }
        canvasFullZhuyin?.let { canvas ->
            val mode = prefs.inputKeyboardMode
            canvas.canvasModeTag = mode.badgeLabel
            canvas.touchOffsetEnabled = prefs.touchOffsetCalibrationEnabled
            canvas.rebuildLayout()
        }
        updateKeyboardToggleVisual()
        applyFiveToneBarVisibility()
        applyKeyboardHeight()
        if (currentMode != KeyboardMode.ZHUYIN) {
            switchMode(KeyboardMode.ZHUYIN)
        } else {
            ensureVisiblePanelBuilt()
            updatePanelVisibilities()
            renderTopBarsAndCandidates()
        }
        rootView?.requestLayout()
    }

    private fun buildFullZhuyinPanel(ctx: Context) {
        val canvas = canvasFullZhuyin ?: return
        fullZhuyinRows.clear()
        canvas.setThemePalette(currentPalette())
        val initKbMode = prefs.inputKeyboardMode
        canvas.hapticEnabled = prefs.hapticEnabled
        canvas.swipeInputEnabled = prefs.swipeInputEnabled
        canvas.adaptiveHitboxEnabled = prefs.adaptiveHitboxEnabled
        canvas.fuzzyCorrectionEnabled = prefs.fuzzyCorrectionEnabled
        canvas.touchOffsetEnabled = prefs.touchOffsetCalibrationEnabled
        canvas.touchOffsetCalibrator = touchOffsetCalibrator
        canvas.learningAllowedProvider = { learningAllowed }
        canvas.canvasModeTag = initKbMode.badgeLabel
        canvas.spacebarSwipeMode = prefs.spacebarSwipeMode
        canvas.spacebarSwitchTargetLabel = getString(R.string.key_switch_to_en)
        canvas.predictedNextKeyIds = predictedNextKeyIds.toSet()

        canvas.listener = object : KeyboardCanvasView.Listener {
            override fun onKeyTap(key: KeyboardCanvasView.CanvasKey) {
                when (key.id) {
                    CANVAS_ID_123 -> {
                        commitComposingTopIfNeeded()
                        switchMode(KeyboardMode.SYMBOLS)
                    }
                    CANVAS_ID_PUNCT -> {
                        commitComposingTopIfNeeded { commitPlainText("，") }
                    }
                    CANVAS_ID_LANG -> {
                        commitComposingTopIfNeeded()
                        switchMode(KeyboardMode.ABC)
                    }
                    CANVAS_ID_SPACE -> onZhuyinSpaceTapped()
                    CANVAS_ID_BACK -> handleBackspaceStep()
                    CANVAS_ID_ENTER -> onEnterKeyTapped()
                    else -> {
                        val ch = key.id.firstOrNull() ?: return
                        val tone = FullZhuyinLayout.TONE_CHAR_TO_ENUM[ch]
                        when {
                            tone != null -> onToneKeyTapped(tone)
                            ZhuyinLayout.isZhuyinSymbol(ch) -> onExactSymbolChosen(ch)
                        }
                    }
                }
            }

            override fun onSoftKeyTap(
                key: KeyboardCanvasView.CanvasKey,
                softKeystroke: SoftKeystroke
            ) {
                onExactSymbolChosen(softKeystroke)
            }

            override fun onKeyRepeat(key: KeyboardCanvasView.CanvasKey) {
                if (key.id == CANVAS_ID_BACK) {
                    handleBackspaceStep()
                }
            }

            override fun onKeyFlick(
                key: KeyboardCanvasView.CanvasKey,
                direction: ZhuyinLayout.FlickDirection,
                symbol: Char
            ) {
                if (key.id == CANVAS_ID_PUNCT) {
                    commitComposingTopIfNeeded { commitPlainText(symbol.toString()) }
                } else {
                    onExactSymbolChosen(symbol)
                }
            }

            override fun onKeyLongPress(key: KeyboardCanvasView.CanvasKey) {
                when (key.id) {
                    CANVAS_ID_PUNCT -> commitComposingTopIfNeeded { commitPlainText("。") }
                    CANVAS_ID_LANG -> {
                        performLongPressHaptic(canvas)
                        showSystemInputMethodPicker()
                    }
                }
            }

            override fun onSwipeKeys(keyIds: List<String>) {
                // Glide path decoded exactly like tapping the symbols in
                // order; candidates/learning/guardrails are the normal
                // query path. Path itself is never recorded.
                voiceController?.cancel()
                var added = false
                for (id in keyIds) {
                    val ch = id.firstOrNull() ?: continue
                    if (!ZhuyinLayout.isZhuyinSymbol(ch)) continue
                    if (inputTokens.size >= MAX_COMPOSING_TOKENS) break
                    inputTokens.add(InputToken.ExactSymbol(ch))
                    added = true
                }
                if (added) {
                    lastCommitUndo = null
                    lastClearedTokens = emptyList()
                    isCandidatesExpanded = false
                    lockedReading = null
                    scheduleCandidatesRefresh()
                }
            }

            override fun onCursorScrub(steps: Int) {
                performCursorScrub(steps)
            }

            override fun onSpaceScrubStateChanged(active: Boolean) {
                // Visual scrub indicator and highlight are drawn directly inside KeyboardCanvasView
            }

            override fun onSpaceLanguageSwitch() {
                commitComposingTopIfNeeded()
                switchMode(KeyboardMode.ABC)
            }
        }

        canvas.setLayoutProvider { widthPx, heightPx ->
            computeFullZhuyinCanvasKeys(widthPx, heightPx)
        }
        canvas.rebuildLayout()
        fullZhuyinRows.add(canvas)
        updateEnterKeyIcons()
    }

    private fun computeFullZhuyinCanvasKeys(
        widthPx: Int,
        heightPx: Int
    ): List<KeyboardCanvasView.CanvasKey> {
        if (widthPx <= 0 || heightPx <= 0) return emptyList()
        val gapX = dpFloat(2)
        val gapY = dpFloat(4)
        val rowH = ((heightPx - gapY * 4f) / 5f).coerceAtLeast(1f)
        val result = ArrayList<KeyboardCanvasView.CanvasKey>(47)

        val topRows = listOf(
            FullZhuyinLayout.ROW_1,
            FullZhuyinLayout.ROW_2,
            FullZhuyinLayout.ROW_3,
            FullZhuyinLayout.ROW_4
        )
        for (r in topRows.indices) {
            val rowLabels = topRows[r]
            val top = r * (rowH + gapY)
            val bottom = top + rowH
            val totalGap = gapX * (rowLabels.size - 1)
            val keyW = (widthPx - totalGap) / rowLabels.size.toFloat()
            for (c in rowLabels.indices) {
                val label = rowLabels[c]
                val left = c * (keyW + gapX)
                val isTone = FullZhuyinLayout.TONE_CHAR_TO_ENUM.containsKey(label[0])
                result.add(
                    KeyboardCanvasView.CanvasKey(
                        id = label,
                        label = label,
                        rect = android.graphics.RectF(left, top, left + keyW, bottom),
                        role = if (isTone) {
                            KeyboardCanvasView.KeyRole.FUNCTION
                        } else {
                            KeyboardCanvasView.KeyRole.PRIMARY
                        },
                        textSizeSp = 15.5f,
                        isCalibratable = !isTone
                    )
                )
            }
        }

        // Row 5 (Bottom): ?123 | 。， | 中/英 | 注音 (一聲/確認) | ㄦ | ⌫ | ↵
        val bTop = 4 * (rowH + gapY)
        val bBottom = (bTop + rowH).coerceAtMost(heightPx.toFloat())
        val bottomGap = dpFloat(2)
        val weights = floatArrayOf(1.2f, 0.95f, 1.0f, 2.85f, 0.95f, 1.15f, 1.3f)
        val weightSum = weights.sum()
        val availW = (widthPx - bottomGap * (weights.size - 1)).coerceAtLeast(1f)
        val enterIcon = currentEnterIconRes()
        val composing = inputTokens.isNotEmpty()
        val trailingTone = trailingToneAnchor()
        val spaceLabel = when {
            !composing -> getString(R.string.key_full_zhuyin_space)
            trailingTone == ZhuyinTone.FIRST -> getString(R.string.key_confirm_top)
            else -> getString(R.string.key_first_tone)
        }
        val spaceRole = if (composing && trailingTone == ZhuyinTone.FIRST) {
            KeyboardCanvasView.KeyRole.SELECTED
        } else {
            KeyboardCanvasView.KeyRole.PRIMARY
        }

        val bottomSpecs = listOf(
            Triple(CANVAS_ID_123, getString(R.string.key_mode_num_q), KeyboardCanvasView.KeyRole.FUNCTION),
            Triple(CANVAS_ID_PUNCT, "。，", KeyboardCanvasView.KeyRole.FUNCTION),
            Triple(CANVAS_ID_LANG, getString(R.string.key_mode_zh_en), KeyboardCanvasView.KeyRole.FUNCTION),
            Triple(CANVAS_ID_SPACE, spaceLabel, spaceRole),
            Triple(FullZhuyinLayout.BOTTOM_ER, FullZhuyinLayout.BOTTOM_ER, KeyboardCanvasView.KeyRole.PRIMARY),
            Triple(CANVAS_ID_BACK, "", KeyboardCanvasView.KeyRole.FUNCTION),
            Triple(CANVAS_ID_ENTER, "", KeyboardCanvasView.KeyRole.ACCENT)
        )
        var cursorX = 0f
        for (i in bottomSpecs.indices) {
            val (id, label, role) = bottomSpecs[i]
            val w = availW * (weights[i] / weightSum)
            result.add(
                KeyboardCanvasView.CanvasKey(
                    id = id,
                    label = label,
                    rect = android.graphics.RectF(cursorX, bTop, cursorX + w, bBottom),
                    role = role,
                    textSizeSp = when (id) {
                        FullZhuyinLayout.BOTTOM_ER -> 15.5f
                        CANVAS_ID_LANG -> 13f
                        else -> 13.5f
                    },
                    isSpacebar = (id == CANVAS_ID_SPACE),
                    flickSymbols = if (id == CANVAS_ID_PUNCT) "？。！、" else null,
                    iconRes = when (id) {
                        CANVAS_ID_BACK -> R.drawable.ic_backspace
                        CANVAS_ID_ENTER -> enterIcon
                        else -> 0
                    },
                    isRepeatable = (id == CANVAS_ID_BACK)
                )
            )
            cursorX += w + bottomGap
        }
        return result
    }

    private fun currentEnterIconRes(): Int = if (inputTokens.isNotEmpty() && currentMode == KeyboardMode.ZHUYIN) {
        R.drawable.ic_done
    } else {
        when (currentActionId) {
            EditorInfo.IME_ACTION_SEARCH -> R.drawable.ic_search
            EditorInfo.IME_ACTION_SEND -> R.drawable.ic_send
            EditorInfo.IME_ACTION_GO, EditorInfo.IME_ACTION_NEXT -> R.drawable.ic_arrow_forward
            EditorInfo.IME_ACTION_DONE -> R.drawable.ic_done
            else -> R.drawable.ic_enter
        }
    }

    private fun applyKeyboardHeight() {
        val mode = prefs.keyboardHeightMode
        val signature = "${mode.ordinal}|${fullZhuyinRows.size}|${symbolRows.size}|${abcRows.size}"
        if (signature == lastAppliedHeightSignature) return
        lastAppliedHeightSignature = signature
        val mainRowPx = dp(mode.keyHeightDp)
        val bottomRowPx = dp((mode.keyHeightDp * 0.94f).toInt())
        val gapPx = dp(6)

        for (row in zhuyinTopRows) {
            row.layoutParams = (row.layoutParams as LinearLayout.LayoutParams).apply {
                height = mainRowPx
                bottomMargin = gapPx
            }
        }
        rowZhuyin4Ten?.let { row ->
            row.layoutParams = (row.layoutParams as LinearLayout.LayoutParams).apply {
                height = bottomRowPx
                bottomMargin = 0
            }
        }
        rowZhuyin4Eleven?.let { row ->
            row.layoutParams = (row.layoutParams as LinearLayout.LayoutParams).apply {
                height = bottomRowPx
                bottomMargin = 0
            }
        }

        val totalZhuyinHeight = mainRowPx * 3 + bottomRowPx + gapPx * 3
        canvasFullZhuyin?.let { canvas ->
            canvas.layoutParams = canvas.layoutParams.apply { height = totalZhuyinHeight }
            canvas.rebuildLayout()
        }

        panelExpandedCandidates?.let { expanded ->
            expanded.layoutParams = expanded.layoutParams.apply { height = totalZhuyinHeight }
        }
        panelEmoji?.let { emojiPanel ->
            emojiPanel.layoutParams = emojiPanel.layoutParams.apply { height = totalZhuyinHeight }
        }

        val symHeight = dp((mode.keyHeightDp * 0.85f).toInt())
        for (row in symbolRows) {
            row.layoutParams = row.layoutParams.apply { height = symHeight }
        }
        val abcHeight = dp((mode.keyHeightDp * 0.96f).toInt())
        for (row in abcRows) {
            row.layoutParams = row.layoutParams.apply { height = abcHeight }
        }
        rootView?.requestLayout()
    }

    private fun switchMode(mode: KeyboardMode) {
        val startedNs = System.nanoTime()
        currentMode = mode
        isCandidatesExpanded = false
        activeEditIndex = null
        editPositionCandidates = emptyList()
        dismissCandidateActionBar()
        resetAllKeyInteractions()
        ensureVisiblePanelBuilt()
        applyFiveToneBarVisibility()
        updateEmojiButtonVisual(currentPalette())
        updateLangButtonVisual(currentPalette())
        updateKeyboardToggleVisual(currentPalette())
        if (mode == KeyboardMode.EMOJI && emojiGridNeedsRebuild) {
            themedContext?.let { renderEmojiGrid(it) }
        }
        updatePanelVisibilities()
        renderTopBarsAndCandidates()
        LatencyRecorder.recordNs(LatencyRecorder.Stage.SWITCH_MODE, startedNs)
        android.util.Log.d(
            "ZhuyinLatency",
            "switchMode mode=$mode ms=${(System.nanoTime() - startedNs) / 1_000_000}"
        )
    }

    private fun updatePanelVisibilities() {
        val showExpanded = isCandidatesExpanded && inputTokens.isNotEmpty() && currentMode == KeyboardMode.ZHUYIN
        val showZhuyin = !showExpanded && currentMode == KeyboardMode.ZHUYIN
        setVisibilityIfChanged(panelExpandedCandidates, if (showExpanded) View.VISIBLE else View.GONE)
        val isNineGrid = prefs.inputKeyboardMode == InputKeyboardMode.NINE_GRID
        setVisibilityIfChanged(panelZhuyin, if (showZhuyin && isNineGrid) View.VISIBLE else View.GONE)
        setVisibilityIfChanged(panelFullZhuyin, if (showZhuyin && !isNineGrid) View.VISIBLE else View.GONE)
        applyBottomInsetPadding()
        setVisibilityIfChanged(panelEmoji, if (!showExpanded && currentMode == KeyboardMode.EMOJI) View.VISIBLE else View.GONE)
        setVisibilityIfChanged(panelSymbols, if (!showExpanded && currentMode == KeyboardMode.SYMBOLS) View.VISIBLE else View.GONE)
        setVisibilityIfChanged(panelAbc, if (!showExpanded && currentMode == KeyboardMode.ABC) View.VISIBLE else View.GONE)
    }

    private fun onKeyCodeTapped(keyCode: Char) {
        voiceController?.cancel()
        dismissCandidateActionBar()
        activeEditIndex = null
        editPositionCandidates = emptyList()
        if (inputTokens.size >= MAX_COMPOSING_TOKENS) return
        lastCommitUndo = null
        lastClearedTokens = emptyList()
        isCandidatesExpanded = false
        inputTokens.add(InputToken.Digit(keyCode))
        lockedReading = null
        scheduleCandidatesRefresh()
    }

    private fun onExactSymbolChosen(symbol: Char) {
        dismissCandidateActionBar()
        activeEditIndex = null
        editPositionCandidates = emptyList()
        if (inputTokens.size >= MAX_COMPOSING_TOKENS) return
        lastCommitUndo = null
        lastClearedTokens = emptyList()
        isCandidatesExpanded = false
        inputTokens.add(InputToken.ExactSymbol(symbol))
        lockedReading = null
        scheduleCandidatesRefresh()
    }

    private fun onExactSymbolChosen(soft: SoftKeystroke) {
        dismissCandidateActionBar()
        activeEditIndex = null
        editPositionCandidates = emptyList()
        if (inputTokens.size >= MAX_COMPOSING_TOKENS) return
        lastCommitUndo = null
        lastClearedTokens = emptyList()
        isCandidatesExpanded = false
        val alts = if (soft.hasNeighborAlternative && prefs.fuzzyCorrectionEnabled) {
            soft.alternatives
        } else {
            emptyList()
        }
        inputTokens.add(InputToken.ExactSymbol(soft.primary, alts))
        lockedReading = null
        scheduleCandidatesRefresh()
    }

    private fun onToneKeyTapped(tone: ZhuyinTone) {
        dismissCandidateActionBar()
        activeEditIndex = null
        editPositionCandidates = emptyList()
        if (inputTokens.isEmpty()) {
            if (tone == ZhuyinTone.FIRST) {
                commitPlainText(" ")
            } else {
                tone.mark?.let { commitPlainText(it.toString()) }
            }
            return
        }
        lastCommitUndo = null
        lastClearedTokens = emptyList()
        val last = inputTokens.last()
        when (last) {
            is InputToken.ToneAnchor -> {
                if (last.tone == tone) {
                    inputTokens.removeAt(inputTokens.lastIndex)
                } else {
                    inputTokens[inputTokens.lastIndex] = InputToken.ToneAnchor(tone)
                }
            }

            InputToken.SyllableBreak -> {
                inputTokens[inputTokens.lastIndex] = InputToken.ToneAnchor(tone)
            }

            else -> {
                inputTokens.add(InputToken.ToneAnchor(tone))
            }
        }
        lockedReading = null
        scheduleCandidatesRefresh()
    }

    private fun onRetypeOrUndoTapped() {
        isCandidatesExpanded = false
        if (inputTokens.isNotEmpty()) {
            lastClearedTokens = inputTokens.toList()
            clearComposingState(updateConnection = true)
            return
        }
        if (lastClearedTokens.isNotEmpty()) {
            inputTokens.clear()
            inputTokens.addAll(lastClearedTokens)
            lastClearedTokens = emptyList()
            lockedReading = null
            scheduleCandidatesRefresh()
        }
    }

    private fun onClearToneOrReadingFilter() {
        if (inputTokens.isEmpty()) return
        val last = inputTokens.last()
        when {
            last is InputToken.ToneAnchor -> {
                inputTokens.removeAt(inputTokens.lastIndex)
                lockedReading = null
                scheduleCandidatesRefresh()
            }

            lockedReading != null -> {
                lockedReading = null
                scheduleCandidatesRefresh()
            }
        }
    }

    private fun onZhuyinSpaceTapped() {
        if (inputTokens.isEmpty()) {
            commitPlainText(" ")
            return
        }

        ensureQueryUpToDate { continueSpaceTap() }
    }

    private fun continueSpaceTap() {
        if (inputTokens.isEmpty()) return
        val last = inputTokens.lastOrNull()
        val lastIsDelimiter = last is InputToken.ToneAnchor || last is InputToken.SyllableBreak
        if (!prefs.autoSegment && !lastIsDelimiter) {
            if (lastQueryResult.hasFirstToneMatches) {
                inputTokens.add(InputToken.ToneAnchor(ZhuyinTone.FIRST))
            } else {
                inputTokens.add(InputToken.SyllableBreak)
            }
            scheduleCandidatesRefresh()
            return
        }

        if (!prefs.showFiveToneBar && !lastIsDelimiter && lockedReading == null) {
            val hasMultipleTones = lastQueryResult.candidates.any { it.entry.lastTone != ZhuyinTone.FIRST }
            if (lastQueryResult.hasFirstToneMatches && hasMultipleTones) {
                inputTokens.add(InputToken.ToneAnchor(ZhuyinTone.FIRST))
                scheduleCandidatesRefresh()
                return
            }
        }

        commitComposingTopIfNeeded()
    }

    private fun onEnterKeyTapped() {
        if (inputTokens.isNotEmpty()) {
            commitComposingTopIfNeeded()
            return
        }
        clearCommittedContext()
        lastClearedTokens = emptyList()
        if (nextWordAssociations.isNotEmpty()) {
            nextWordAssociations = emptyList()
            renderTopBarsAndCandidates()
        }
        updateDynamicSideKeys()

        val ic = currentInputConnection ?: return
        val hasExplicitAction = currentActionId != EditorInfo.IME_ACTION_NONE &&
            currentActionId != EditorInfo.IME_ACTION_UNSPECIFIED
        if (hasExplicitAction && ic.performEditorAction(currentActionId)) {
            return
        }
        ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
        ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachRepeatableBackspace(view: View) {
        var activePointerId = -1
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                    if (activePointerId == -1) {
                        activePointerId = event.getPointerId(event.actionIndex)
                        v.isPressed = true
                        performKeyTapHaptic(v)
                        handleBackspaceStep()
                        startContinuousDelete(v)
                    }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                    if (event.getPointerId(event.actionIndex) == activePointerId) {
                        activePointerId = -1
                        v.isPressed = false
                        stopContinuousDelete()
                    }
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    activePointerId = -1
                    v.isPressed = false
                    stopContinuousDelete()
                    true
                }

                else -> false
            }
        }
    }

    private fun startContinuousDelete(anchor: View) {
        stopContinuousDelete()
        val runnable = object : Runnable {
            override fun run() {
                performKeyTapHaptic(anchor)
                handleBackspaceStep()
                mainHandler.postDelayed(this, REPEAT_DELETE_INTERVAL_MS)
            }
        }
        repeatDeleteRunnable = runnable
        mainHandler.postDelayed(runnable, REPEAT_DELETE_INITIAL_DELAY_MS)
    }

    private fun stopContinuousDelete() {
        val r = repeatDeleteRunnable ?: return
        mainHandler.removeCallbacks(r)
        repeatDeleteRunnable = null
    }

    private fun handleBackspaceStep() {
        dismissCandidateActionBar()
        if (activeEditIndex != null) {
            activeEditIndex = null
            editPositionCandidates = emptyList()
            renderTopBarsAndCandidates()
            return
        }
        if (inputTokens.isNotEmpty()) {
            lastClearedTokens = emptyList()
            inputTokens.removeAt(inputTokens.lastIndex)
            lockedReading = null
            if (inputTokens.isEmpty()) {
                isCandidatesExpanded = false
                clearComposingState(updateConnection = true)
            } else {
                val newPhoneticLen = ParsedInput.parse(inputTokens, effectiveDecoderLayout()).phoneticLength
                engine.trimNodeOverridesAfter(newPhoneticLen)
                scheduleCandidatesRefresh()
            }
            return
        }

        // Undo the just-committed candidate selection on immediate single Backspace
        val undo = lastCommitUndo
        if (undo != null) {
            lastCommitUndo = null
            val ic = currentInputConnection
            if (ic != null) {
                pendingInternalCursorEvents++
                ic.beginBatchEdit()
                ic.deleteSurroundingText(undo.committedText.length, 0)
                trimCachedTextBefore(undo.committedText.length)
                inputTokens.clear()
                inputTokens.addAll(undo.previousRawTokens)
                lockedReading = undo.previousLockedReading
                val preview = buildRawTokenDisplay()
                lastComposingTextSent = preview
                ic.setComposingText(preview, 1)
                ic.endBatchEdit()
            }
            if (undo.isAssociation) {
                val prev = undo.learnedPrevWord
                val prev2 = undo.learnedPrev2Word
                if (!prev.isNullOrEmpty()) {
                    serviceScope.launch(learningDispatcher) {
                        userDictStore.decrementBigramCount(prev, undo.committedText, undo.learnedWeight)
                        if (!prev2.isNullOrEmpty()) {
                            userDictStore.decrementTrigramCount(prev2, prev, undo.committedText, undo.learnedWeight)
                        }
                        engine.invalidateCache()
                    }
                }
            } else if (undo.learnedSegments.isNotEmpty()) {
                serviceScope.launch(learningDispatcher) {
                    engine.rollbackCandidateSelection(
                        segments = undo.learnedSegments,
                        previousCommittedWord = undo.learnedPrevWord,
                        previousPreviousCommittedWord = undo.learnedPrev2Word,
                        weight = undo.learnedWeight
                    )
                }
            }
            nextWordAssociations = emptyList()
            if (inputTokens.isNotEmpty()) {
                scheduleCandidatesRefresh(forceFullQuery = true)
            } else {
                renderTopBarsAndCandidates()
            }
            return
        }

        clearCommittedContext()
        lastClearedTokens = emptyList()
        if (nextWordAssociations.isNotEmpty()) {
            nextWordAssociations = emptyList()
            renderTopBarsAndCandidates()
        }
        updateDynamicSideKeys()
        val ic = currentInputConnection ?: return
        val selected = ic.getSelectedText(0)
        pendingInternalCursorEvents++
        if (!selected.isNullOrEmpty()) {
            ic.commitText("", 1)
        } else {
            ic.deleteSurroundingText(1, 0)
            trimCachedTextBefore(1)
        }
    }

    private fun showSymbolPickerPopup(anchor: View, keyCode: Char, preset: ZhuyinLayoutPreset) {
        if (!anchor.isAttachedToWindow) return
        val symbols = preset.keyToSymbols[keyCode] ?: return
        val ctx = themedContext ?: this
        val palette = currentPalette()
        dismissSymbolPopup()

        val popupRoot = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = palette.buildPopupContainerDrawable(dpFloat(14), dp(1))
            val pad = dp(6)
            setPadding(pad, pad, pad, pad)
        }
        val keyCorner = dpFloat(KEY_CORNER_DP)
        val shadowPx = dp(KEY_SHADOW_DP)

        for (symbol in symbols) {
            val btn = TextView(ctx).apply {
                text = symbol.toString()
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                includeFontPadding = false
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                background = palette.buildPrimaryKeyDrawable(keyCorner, shadowPx)
                setTextColor(palette.keyPrimaryText)
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                    marginStart = dp(3)
                    marginEnd = dp(3)
                }
                attachCrispDownHaptic(this)
                setOnClickListener {
                    dismissSymbolPopup()
                    onExactSymbolChosen(symbol)
                }
            }
            popupRoot.addView(btn)
        }

        popupRoot.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )

        val popup = PopupWindow(
            popupRoot,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            false
        ).apply {
            isOutsideTouchable = true
            elevation = dp(8).toFloat()
        }

        val xOffset = (anchor.width - popupRoot.measuredWidth) / 2
        val yOffset = -(anchor.height + popupRoot.measuredHeight + dp(8))
        runCatching {
            popup.showAsDropDown(anchor, xOffset, yOffset)
            symbolPopup = popup
        }
    }

    private fun showQuickPunctuationPopup(anchor: View, items: List<String>) {
        if (!anchor.isAttachedToWindow || items.isEmpty()) return
        val ctx = themedContext ?: this
        val palette = currentPalette()
        dismissSymbolPopup()

        val popupRoot = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = palette.buildPopupContainerDrawable(dpFloat(14), dp(1))
            val pad = dp(6)
            setPadding(pad, pad, pad, pad)
        }
        val keyCorner = dpFloat(KEY_CORNER_DP)
        val shadowPx = dp(KEY_SHADOW_DP)

        for (item in items) {
            val btn = TextView(ctx).apply {
                text = item
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                includeFontPadding = false
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (item.length > 1) 15.5f else 19f)
                background = palette.buildPrimaryKeyDrawable(keyCorner, shadowPx)
                setTextColor(palette.keyPrimaryText)
                minWidth = dp(44)
                setPadding(dp(8), 0, dp(8), 0)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(44)
                ).apply {
                    marginStart = dp(3)
                    marginEnd = dp(3)
                }
                attachCrispDownHaptic(this)
                setOnClickListener {
                    dismissSymbolPopup()
                    if (item.length == 2) {
                        commitPairedBrackets(item)
                    } else {
                        clearCommittedContext()
                        commitPlainText(item)
                    }
                }
            }
            popupRoot.addView(btn)
        }

        popupRoot.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )

        val popup = PopupWindow(
            popupRoot,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            false
        ).apply {
            isOutsideTouchable = true
            elevation = dp(8).toFloat()
        }

        val xOffset = (anchor.width - popupRoot.measuredWidth) / 2
        val yOffset = -(anchor.height + popupRoot.measuredHeight + dp(8))
        runCatching {
            popup.showAsDropDown(anchor, xOffset, yOffset)
            symbolPopup = popup
        }
    }

    private fun dismissSymbolPopup() {
        val popup = symbolPopup ?: return
        runCatching { popup.dismiss() }
        symbolPopup = null
    }

    /**
     * Offloads engine decoding to Dispatchers.Default with immediate stale-query cancellation
     * so rapid multi-character bursts never block the main UI thread.
     */
    private fun updateVoiceButtonVisual(
        palette: KeyboardThemePalette = currentPalette(),
        cornerPx: Float = dpFloat(18)
    ) {
        val active = voiceController?.isListening == true
        btnVoiceToggle?.apply {
            background = palette.buildToolbarButtonDrawable(active, cornerPx)
            imageTintList = ColorStateList.valueOf(
                if (active) palette.toolbarActiveTint else palette.toolbarIconTint
            )
        }
    }

    /**
     * Voice dictation toggle: on-device recognition only (see
     * [VoiceDictationController]); unavailable on-device support stops
     * with a message, never a silent cloud fallback. Password fields
     * disable voice entirely. The controller is created lazily on first
     * tap so typing pays nothing when voice is unused.
     */
    private fun onVoiceToggleTapped() {
        if (isPasswordMode) {
            android.widget.Toast.makeText(
                this, "密碼欄位停用語音輸入", android.widget.Toast.LENGTH_SHORT
            ).show()
            return
        }
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            // IME services cannot request runtime permissions; route to
            // the settings activity, which asks and explains.
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(MainActivity.EXTRA_REQUEST_MIC, true)
            }
            startActivity(intent)
            return
        }
        commitComposingTopIfNeeded()
        val controller = voiceController ?: VoiceDictationController(
            context = this,
            onPartial = { text ->
                currentInputConnection?.setComposingText(text, 1)
            },
            onFinal = { text ->
                commitPlainText(text)
                updateVoiceButtonVisual()
            },
            onError = { message ->
                currentInputConnection?.setComposingText("", 1)
                android.widget.Toast.makeText(
                    this, message, android.widget.Toast.LENGTH_LONG
                ).show()
                updateVoiceButtonVisual()
            },
            onListeningChanged = { updateVoiceButtonVisual() }
        ).also { voiceController = it }
        controller.start()
        updateVoiceButtonVisual()
    }

    private fun scheduleCandidatesRefresh(forceFullQuery: Boolean = false) {
        if (inputTokens.isEmpty()) {
            clearComposingState(updateConnection = true)
            return
        }

        // Typing cancels any pending next-word association or fuzzy follow-up work.
        associationGeneration++
        associationJob?.cancel()
        prefetchJob?.cancel()
        fuzzyFollowUpJob?.cancel()

        // Update side keys immediately for zero visual latency
        updateDynamicSideKeys()

        // Immediate composing feedback on key-down: update the editor composing
        // text synchronously (Gboard-style). Only render a temporary single-chip
        // strip when transitioning from idle so mid-word typing never wipes all
        // reading chips and triggers a redundant double measure/layout pass.
        if (!forceFullQuery) {
            val rawDisplay = buildRawTokenDisplay()
            if (rawDisplay.isNotEmpty() && rawDisplay != lastComposingTextSent) {
                lastComposingTextSent = rawDisplay
                currentInputConnection?.setComposingText(rawDisplay, 1)
            }
            val ctx = themedContext
            if (ctx != null && currentMode == KeyboardMode.ZHUYIN) {
                val stripWasHidden = barComposingStrip?.visibility != View.VISIBLE
                setVisibilityIfChanged(barComposingStrip, View.VISIBLE)
                setVisibilityIfChanged(barTopIdle, View.GONE)
                setVisibilityIfChanged(barTopComposing, View.VISIBLE)
                if (stripWasHidden) {
                    rootView?.invalidate()
                }
                if (stripWasHidden || lastQueryResult.readings.isEmpty()) {
                    renderComposingPreviewStrip(ctx, currentPalette(), listOf(rawDisplay))
                }
            }
        }

        val snapshotTokens = inputTokens.toList()
        val snapshotLocked = lockedReading
        val snapshotPrev = if (learningAllowed) lastCommittedWord else null
        val snapshotPrev2 = if (learningAllowed) secondLastCommittedWord else null
        val snapshotPrevContext = extractLeftContext()
        val snapshotAutoSeg = prefs.autoSegment
        val snapshotFuzzy = prefs.fuzzyCorrectionEnabled
        val snapshotFullKb = prefs.useFullKeyboard
        val snapshotAbbr41 = prefs.enable41KeyAbbreviation
        val gen = ++queryGeneration
        isQueryPending = true
        queryJob?.cancel()
        rerankJob?.cancel()
        queryScheduler.cancelPending()

        val nowNs = System.nanoTime()
        val rapidTyping = !forceFullQuery && lastKeystrokeNs != 0L &&
            (nowNs - lastKeystrokeNs) / 1_000_000 < RAPID_TYPING_WINDOW_MS
        lastKeystrokeNs = nowNs
        val syllableComplete = snapshotTokens.lastOrNull() is InputToken.ToneAnchor
        val deferFuzzy = rapidTyping && snapshotFuzzy && !syllableComplete

        // 0ms start when idle; while a query is running, intermediate strokes
        // conflate into the single latest pendingRequest with zero artificial delay.
        queryScheduler.submit(
            QueryRequest(
                gen = gen,
                snapshotTokens = snapshotTokens,
                snapshotLocked = snapshotLocked,
                snapshotPrev = snapshotPrev,
                snapshotPrev2 = snapshotPrev2,
                snapshotPrevContext = snapshotPrevContext,
                snapshotAutoSeg = snapshotAutoSeg,
                snapshotFuzzy = snapshotFuzzy,
                snapshotFullKb = snapshotFullKb,
                deferFuzzy = deferFuzzy,
                snapshotAbbr41 = snapshotAbbr41
            )
        )
    }

    private fun executeConflatedQuery(req: QueryRequest, onComplete: () -> Unit) {
        queryJob = serviceScope.launch {
            var scheduleFuzzyFollowUp = false
            try {
                if (req.gen != queryGeneration) return@launch
                val startedNs = System.nanoTime()
                val result = withContext(queryDispatcher) {
                    if (req.gen != queryGeneration) {
                        return@withContext QueryResult(emptyList(), emptyList(), false)
                    }
                    val base = engine.query(
                        tokens = req.snapshotTokens,
                        toneFilter = ZhuyinTone.ANY,
                        lockedReading = req.snapshotLocked,
                        maxResults = CANDIDATE_POOL_SIZE,
                        previousCommittedWord = req.snapshotPrev,
                        autoSegment = req.snapshotAutoSeg,
                        enableFuzzyCorrection = req.snapshotFuzzy && !req.deferFuzzy,
                        useFullKeyboard = req.snapshotFullKb,
                        previousPreviousCommittedWord = req.snapshotPrev2,
                        prevContext = req.snapshotPrevContext,
                        shouldContinue = { req.gen == queryGeneration },
                        onPartialResult = { partial ->
                            serviceScope.launch {
                                if (req.gen == queryGeneration) applyQueryResult(partial)
                            }
                        },
                        onStageTiming = LatencyRecorder::recordEngineStage,
                        enable41KeyAbbreviation = req.snapshotAbbr41
                    )
                    mergeCustomPhraseCandidates(base, req.snapshotTokens)
                }
                val elapsedUs = (System.nanoTime() - startedNs) / 1_000
                LatencyRecorder.record(LatencyRecorder.Stage.QUERY_TOTAL, elapsedUs)
                val elapsedMs = elapsedUs / 1_000
                if (elapsedMs >= 16L) {
                    android.util.Log.d(
                        "ZhuyinLatency",
                        "slow query tokens=${req.snapshotTokens.size} ms=$elapsedMs"
                    )
                }
                if (req.gen != queryGeneration) return@launch
                isQueryPending = false
                applyQueryResult(result)
                scheduleNeuralRerank(req.gen, req.snapshotTokens, result)
                scheduleNextKeyPrefetch(
                    gen = req.gen,
                    snapshotTokens = req.snapshotTokens,
                    snapshotLocked = req.snapshotLocked,
                    snapshotPrev = req.snapshotPrev,
                    snapshotPrev2 = req.snapshotPrev2,
                    snapshotPrevContext = req.snapshotPrevContext,
                    snapshotAutoSeg = req.snapshotAutoSeg,
                    snapshotFullKb = req.snapshotFullKb,
                    snapshotAbbr41 = req.snapshotAbbr41
                )
                scheduleFuzzyFollowUp = req.deferFuzzy && result.candidates.none {
                    it.tier == MatchTier.EXACT || it.tier == MatchTier.VITERBI_SENTENCE
                }
            } finally {
                // Release queryScheduler immediately BEFORE any delayed fuzzy
                // retry so subsequent keystrokes never wait 200ms behind a sleep.
                onComplete()
            }
            if (scheduleFuzzyFollowUp && req.gen == queryGeneration) {
                fuzzyFollowUpJob?.cancel()
                fuzzyFollowUpJob = serviceScope.launch {
                    delay(FUZZY_FILL_IN_DELAY_MS)
                    if (req.gen == queryGeneration && inputTokens == req.snapshotTokens) {
                        scheduleCandidatesRefresh(forceFullQuery = true)
                    }
                }
            }
        }
    }

    /**
     * Idle next-key prefetch: the user types 4-5 characters in a burst,
     * pauses to look, then continues. During that pause, precompute the
     * query result for every plausible next key into the engine query
     * cache, so the next keystroke is a cache hit instead of a decode.
     * Guards: only after [PREFETCH_IDLE_MS] with no new keystroke
     * (generation unchanged), background-priority thread, generation
     * re-checked between keys, burst fast-path parameters (fuzzy off;
     * the engine cache treats fuzzy on/off as equivalent when the base
     * result is non-empty, so the pause-then-type query still hits).
     * Speculative results are identical to computing on demand; ranking
     * is untouched.
     *
     * Nine-grid: 11 digit keys + 4 tone anchors. 41-key: next symbols
     * pruned by the valid-syllable table -- continuations of the current
     * syllable fragment plus tone anchors, capped; after a tone anchor
     * the next symbol is unconstrained (37 options) and prefetch skips.
     */
    private fun scheduleNextKeyPrefetch(
        gen: Long,
        snapshotTokens: List<InputToken>,
        snapshotLocked: String?,
        snapshotPrev: String?,
        snapshotPrev2: String?,
        snapshotPrevContext: String,
        snapshotAutoSeg: Boolean,
        snapshotFullKb: Boolean,
        snapshotAbbr41: Boolean = true
    ) {
        if (snapshotTokens.size < 2) return
        val nextTokens: List<InputToken> = if (snapshotFullKb) {
            // Current syllable fragment: exact symbols since the last
            // tone anchor / manual break.
            val fragment = StringBuilder()
            for (token in snapshotTokens) {
                when (token) {
                    is InputToken.ExactSymbol -> fragment.append(token.symbol)
                    is InputToken.ToneAnchor, InputToken.SyllableBreak ->
                        fragment.setLength(0)
                    is InputToken.Digit -> return
                }
            }
            if (fragment.isEmpty()) return
            val frag = fragment.toString()
            val continuations = ZhuyinLayout.ALL_37_SYMBOLS.filter { symbol ->
                ValidSyllables.isValidPrefix(frag + symbol)
            }
            if (continuations.size > PREFETCH_MAX_NEXT) return
            continuations.map { InputToken.ExactSymbol(it) } +
                PREFETCH_TONES.map { InputToken.ToneAnchor(it) }
        } else {
            if (snapshotTokens.any { it is InputToken.ExactSymbol }) return
            ('0'..'9').map { InputToken.Digit(it) } +
                InputToken.Digit('A') +
                PREFETCH_TONES.map { InputToken.ToneAnchor(it) }
        }
        predictedNextKeyIds.clear()
        for (tok in nextTokens) {
            when (tok) {
                is InputToken.Digit -> predictedNextKeyIds.add(tok.digit.toString())
                is InputToken.ExactSymbol -> predictedNextKeyIds.add(tok.symbol.toString())
                is InputToken.ToneAnchor -> predictedNextKeyIds.add(tok.displayText)
                InputToken.SyllableBreak -> Unit
            }
        }
        canvasFullZhuyin?.predictedNextKeyIds = predictedNextKeyIds.toSet()
        prefetchJob?.cancel()
        prefetchJob = serviceScope.launch {
            delay(PREFETCH_IDLE_MS)
            if (gen != queryGeneration) return@launch
            withContext(prefetchDispatcher) {
                android.os.Process.setThreadPriority(
                    android.os.Process.THREAD_PRIORITY_BACKGROUND
                )
                for (next in nextTokens) {
                    if (gen != queryGeneration) return@withContext
                    engine.query(
                        tokens = snapshotTokens + next,
                        toneFilter = ZhuyinTone.ANY,
                        lockedReading = snapshotLocked,
                        maxResults = CANDIDATE_POOL_SIZE,
                        previousCommittedWord = snapshotPrev,
                        autoSegment = snapshotAutoSeg,
                        enableFuzzyCorrection = false,
                        useFullKeyboard = snapshotFullKb,
                        previousPreviousCommittedWord = snapshotPrev2,
                        prevContext = snapshotPrevContext,
                        shouldContinue = { gen == queryGeneration },
                        enable41KeyAbbreviation = snapshotAbbr41
                    )
                }
            }
        }
    }

    /**
     * Guarantees up-to-date query results before Space/Enter commit or
     * expanding the candidate grid -- without running the decoder on the
     * main thread. When the per-keystroke query already finished (the
     * common case) [onReady] runs immediately; otherwise the query runs
     * on Dispatchers.Default and [onReady] is invoked on the main thread.
     */
    private fun ensureQueryUpToDate(
        maxResults: Int = CANDIDATE_POOL_SIZE,
        onReady: () -> Unit
    ) {
        if (inputTokens.isEmpty()) {
            onReady()
            return
        }
        if (!isQueryPending && maxResults <= CANDIDATE_POOL_SIZE) {
            onReady()
            return
        }
        val snapshotTokens = inputTokens.toList()
        val snapshotLocked = lockedReading
        val snapshotPrev = if (learningAllowed) lastCommittedWord else null
        val snapshotPrev2 = if (learningAllowed) secondLastCommittedWord else null
        val snapshotPrevContext = extractLeftContext()
        val snapshotAutoSeg = prefs.autoSegment
        val snapshotFuzzy = prefs.fuzzyCorrectionEnabled
        val snapshotFullKb = prefs.useFullKeyboard
        val snapshotAbbr41 = prefs.enable41KeyAbbreviation
        queryJob?.cancel()
        val gen = ++queryGeneration
        isQueryPending = true
        queryJob = serviceScope.launch {
            val result = withContext(queryDispatcher) {
                val base = engine.query(
                    tokens = snapshotTokens,
                    toneFilter = ZhuyinTone.ANY,
                    lockedReading = snapshotLocked,
                    maxResults = maxResults,
                    previousCommittedWord = snapshotPrev,
                    autoSegment = snapshotAutoSeg,
                    enableFuzzyCorrection = snapshotFuzzy,
                    useFullKeyboard = snapshotFullKb,
                    previousPreviousCommittedWord = snapshotPrev2,
                    prevContext = snapshotPrevContext,
                    enable41KeyAbbreviation = snapshotAbbr41
                )
                mergeCustomPhraseCandidates(base, snapshotTokens)
            }
            if (gen != queryGeneration) return@launch
            isQueryPending = false
            if (inputTokens != snapshotTokens) {
                // User kept typing while we queried; re-run for the new input.
                ensureQueryUpToDate(maxResults, onReady)
                return@launch
            }
            applyQueryResult(result)
            onReady()
        }
    }

    private fun mergeCustomPhraseCandidates(base: QueryResult, tokens: List<InputToken>): QueryResult {
        if (!userDictStore.totalCustomPhraseCount().let { it > 0 }) return base
        val keySeq = buildString(tokens.size) {
            for (t in tokens) {
                if (t is InputToken.Digit || t is InputToken.ExactSymbol) {
                    append(t.keyCodeFor(effectiveDecoderLayout()))
                }
            }
        }
        val matches = userDictStore.findMatchingCustomPhrases(keySeq, effectiveDecoderLayout())
        if (matches.isEmpty()) return base

        val existingWords = base.candidates.mapTo(HashSet(base.candidates.size)) { it.entry.word }
        val prepended = ArrayList<Candidate>(matches.size + base.candidates.size)
        for (item in matches) {
            if (item.phrase in existingWords) continue
            val customEntry = DictEntry(
                word = item.phrase,
                zhuyin = item.code,
                phoneticOnly = item.code,
                t9Key = keySeq,
                initialsKey = keySeq.take(1),
                syllables = emptyList(),
                lastTone = ZhuyinTone.FIRST,
                baseFreq = 900_000
            )
            prepended.add(
                Candidate(
                    entry = customEntry,
                    tier = MatchTier.EXACT,
                    score = Long.MAX_VALUE / 4,
                    consumedTokenCount = tokens.size,
                    segments = listOf(customEntry)
                )
            )
        }
        if (prepended.isEmpty()) return base
        prepended.addAll(base.candidates)
        return base.copy(candidates = prepended)
    }

    private fun applyQueryResult(result: QueryResult) {
        if (lockedReading != null && lockedReading !in result.readings) {
            lockedReading = null
        }
        lastQueryResult = result

        val composingPreview = when {
            lockedReading != null -> lockedReading!!
            result.readings.isNotEmpty() -> result.readings.first()
            else -> buildRawTokenDisplay()
        }
        if (composingPreview != lastComposingTextSent) {
            lastComposingTextSent = composingPreview
            currentInputConnection?.setComposingText(composingPreview, 1)
        }

        updateDynamicSideKeys()
        renderTopBarsAndCandidates()
    }

    /**
     * Stage 2 async ONNX Transformer reranking (`Funmula/0c-sequence-d512` q4):
     * supports both same-reading (1 group fast path) and cross-reading 9-grid / 41-key
     * soft-key candidates (up to 6 candidates, at most 4 reading groups).
     * Runs off the UI thread after a 20ms debounce with a strict <= 80ms timeout fallback
     * to Stage 1 (`DagGridDecoder`). Cancelled immediately on any new keystroke.
     */
    private fun scheduleNeuralRerank(
        gen: Long,
        snapshotTokens: List<InputToken>,
        stage1Result: QueryResult
    ) {
        rerankJob?.cancel()
        if (!prefs.enableNeuralReranker) return
        if (!learningAllowed) return
        if (lockedReading != null || activeEditIndex != null) return
        if (::engine.isInitialized && engine.getNodeOverrides().isNotEmpty()) return
        val reranker = onnxReranker ?: return
        if (!reranker.isReady()) return

        val layout = effectiveDecoderLayout()
        val eligible = ArrayList<Candidate>(RerankerCore.MAX_MULTI_READING_CANDIDATES)
        val rerankCandidates = ArrayList<RerankCandidate>(RerankerCore.MAX_MULTI_READING_CANDIDATES)

        for (cand in stage1Result.candidates) {
            if (eligible.size >= RerankerCore.MAX_MULTI_READING_CANDIDATES) break
            if (cand.tier != MatchTier.EXACT && cand.tier != MatchTier.VITERBI_SENTENCE) continue
            if (cand.consumedTokenCount < snapshotTokens.size) continue
            val sylCount = cand.entry.syllables.size
            if (sylCount !in RerankerSpec.MIN_SYLLABLES..RerankerSpec.MAX_SYLLABLES) continue
            if (cand.entry.word.length != sylCount) continue

            val perCandReadings = RerankerCore.buildToneOptionalReadings(
                tokens = snapshotTokens,
                referenceCandidate = cand,
                layout = layout
            ) ?: continue

            eligible.add(cand)
            rerankCandidates.add(
                RerankCandidate(
                    text = cand.entry.word,
                    readings = perCandReadings,
                    engineScore = cand.segments.sumOf { it.logBaseProb }
                )
            )
        }
        if (rerankCandidates.size < 2) return

        val rerankerContext = extractRerankerContext()
        val demotedWords = if (::userDictStore.isInitialized) {
            userDictStore.getDemotedWords().keys
        } else {
            emptySet()
        }

        rerankJob = serviceScope.launch {
            delay(RERANK_DEBOUNCE_MS)
            if (gen != queryGeneration || inputTokens != snapshotTokens) return@launch
            val rerankResult = try {
                withContext(Dispatchers.Default) {
                    reranker.rerankMultiReading(
                        context = rerankerContext,
                        candidates = rerankCandidates,
                        demotedWords = demotedWords,
                        passwordOrNoLearning = !learningAllowed,
                        hasNodeOverrides = engine.getNodeOverrides().isNotEmpty(),
                        timeoutMs = RERANK_TIMEOUT_MS,
                        shouldContinue = { gen == queryGeneration }
                    )
                }
            } catch (_: Throwable) {
                null
            }

            val winIdx = rerankResult?.winningIndex ?: 0
            if (winIdx <= 0 || winIdx >= eligible.size) return@launch
            if (gen != queryGeneration || inputTokens != snapshotTokens) return@launch
            if (activeEditIndex != null || engine.getNodeOverrides().isNotEmpty()) return@launch

            val winner = eligible[winIdx]
            if (winner.entry.word in demotedWords) return@launch
            val currentList = lastQueryResult.candidates
            if (currentList.firstOrNull()?.entry?.word == winner.entry.word) return@launch

            val reordered = ArrayList<Candidate>(currentList.size)
            reordered.add(winner)
            for (c in currentList) {
                if (c.entry.word != winner.entry.word) reordered.add(c)
            }
            applyQueryResult(lastQueryResult.copy(candidates = reordered))
        }
    }

    private fun commitCandidate(candidate: Candidate) {
        val rawTokensBeforeCommit = inputTokens.toList()
        val lockedBeforeCommit = lockedReading
        val committedWord = candidate.entry.word
        val learnPrev = if (learningAllowed) lastCommittedWord else null
        val learnPrev2 = if (learningAllowed) secondLastCommittedWord else null
        val selectedRank = lastQueryResult.candidates.indexOf(candidate).coerceAtLeast(0)
        val learnWeight = if (selectedRank >= 1) 2 else 1
        val learnedSegment = candidate.segments.lastOrNull() ?: candidate.entry

        val ic = currentInputConnection
        val remaining = ZhuyinEngine.consumeCandidateTokens(inputTokens, candidate)
        if (ic != null) {
            pendingInternalCursorEvents++
            ic.beginBatchEdit()
            ic.commitText(committedWord, 1)
            appendCachedTextBefore(committedWord)
            lastComposingTextSent = null
            if (remaining.isEmpty()) {
                ic.finishComposingText()
            }
            ic.endBatchEdit()
        }

        lastCommitUndo = if (prefs.undoCommitOnBackspace) {
            LastCommitUndo(
                committedText = committedWord,
                previousRawTokens = rawTokensBeforeCommit,
                previousLockedReading = lockedBeforeCommit,
                learnedSegments = if (learningAllowed) candidate.segments.toList() else emptyList(),
                learnedPrevWord = learnPrev,
                learnedPrev2Word = learnPrev2,
                learnedWeight = learnWeight,
                isAssociation = false
            )
        } else {
            null
        }

        val committedTail = learnedSegment.word
        if (learningAllowed) {
            lexiconDirtyForBackup = true
            serviceScope.launch(learningDispatcher) {
                engine.recordCandidateSelection(
                    candidate = candidate,
                    previousCommittedWord = learnPrev,
                    previousPreviousCommittedWord = learnPrev2,
                    selectedRank = selectedRank
                )
            }
            val words = candidate.segments.map { it.word }
            secondLastCommittedWord = when {
                words.size >= 2 -> words[words.size - 2]
                else -> lastCommittedWord
            }
            lastCommittedWord = committedTail
        }
        lastClearedTokens = emptyList()
        isCandidatesExpanded = false
        if (remaining.isEmpty()) {
            // Partial-then-final sequence （預+判）: learn the combined
            // word+reading once, on top of the per-segment/bigram learning.
            if (learningAllowed && pendingPartialSegments.isNotEmpty()) {
                val combined = (pendingPartialSegments + candidate.segments)
                val combinedWord = combined.joinToString("") { it.word }
                val combinedReading = combined.joinToString("") { it.zhuyin }
                serviceScope.launch(learningDispatcher) {
                    userDictStore.incrementUnigramCount(combinedWord, combinedReading)
                    engine.invalidateCache()
                }
            }
            pendingPartialSegments.clear()
            clearComposingState(updateConnection = false)
            if (learningAllowed && NextWordPredictionPolicy.shouldShowPredictionsAfter(
                    NextWordPredictionPolicy.CommitSource.TYPED,
                    prefs.showNextWordAssociations
                )
            ) {
                scheduleNextWordAssociations(committedTail, secondLastCommittedWord)
            }
        } else {
            if (learningAllowed) pendingPartialSegments.addAll(candidate.segments)
            nextWordAssociations = emptyList()
            inputTokens.clear()
            inputTokens.addAll(remaining)
            lockedReading = null
            scheduleCandidatesRefresh()
        }
    }

    private fun commitAssociationWord(word: String) {
        val prev = if (learningAllowed) lastCommittedWord else null
        val prev2 = if (learningAllowed) secondLastCommittedWord else null
        lastCommitUndo = if (prefs.undoCommitOnBackspace) {
            LastCommitUndo(
                committedText = word,
                previousRawTokens = emptyList(),
                previousLockedReading = null,
                learnedSegments = emptyList(),
                learnedPrevWord = prev,
                learnedPrev2Word = prev2,
                learnedWeight = 1,
                isAssociation = true
            )
        } else {
            null
        }
        pendingInternalCursorEvents++
        currentInputConnection?.commitText(word, 1)
        appendCachedTextBefore(word)
        if (learningAllowed) {
            if (!prev.isNullOrEmpty()) {
                lexiconDirtyForBackup = true
                serviceScope.launch(learningDispatcher) {
                    userDictStore.incrementBigramCount(prev, word)
                    if (!prev2.isNullOrEmpty()) {
                        userDictStore.incrementTrigramCount(prev2, prev, word)
                    }
                    engine.invalidateCache()
                }
            }
            secondLastCommittedWord = prev
            lastCommittedWord = word
            // One-shot: tapping a prediction dismisses predictions and
            // restores the icon toolbar; never chain a second round.
            nextWordAssociations = emptyList()
            associationJob?.cancel()
            associationGeneration++
            renderTopBarsAndCandidates()
        } else {
            nextWordAssociations = emptyList()
            renderTopBarsAndCandidates()
        }
    }

    /**
     * Next-word associations used to run SQLite lookups synchronously on
     * the main thread after every commit — a visible hitch, worse as
     * personal data grows. Compute off-thread and apply only if the user
     * is still idle after the same committed word.
     */
    private fun scheduleNextWordAssociations(word: String, previousWord: String?) {
        if (!prefs.showNextWordAssociations) return
        associationJob?.cancel()
        val gen = ++associationGeneration
        associationJob = serviceScope.launch {
            val associations = withContext(Dispatchers.Default) {
                engine.getNextWordAssociations(
                    word,
                    maxResults = CANDIDATE_POOL_SIZE,
                    previousPreviousWord = previousWord,
                    shouldContinue = { gen == associationGeneration }
                )
            }
            if (gen != associationGeneration) return@launch
            if (inputTokens.isEmpty() && learningAllowed &&
                lastCommittedWord == word && currentMode == KeyboardMode.ZHUYIN
            ) {
                nextWordAssociations = associations
                renderTopBarsAndCandidates()
            }
        }
    }

    private fun commitComposingTopIfNeeded(onDone: () -> Unit = {}) {
        if (inputTokens.isEmpty()) {
            onDone()
            return
        }
        ensureQueryUpToDate {
            if (inputTokens.isEmpty()) {
                onDone()
                return@ensureQueryUpToDate
            }
            val top = lastQueryResult.candidates.firstOrNull()
            if (top != null) {
                commitCandidate(top)
            } else {
                // Never commit raw internal keypad digit codes (e.g. 08650868) to the input field
                clearComposingState(updateConnection = true)
            }
            onDone()
        }
    }

    private fun clearComposingState(
        updateConnection: Boolean,
        keepAssociations: List<String> = emptyList()
    ) {
        queryJob?.cancel()
        rerankJob?.cancel()
        queryScheduler.cancelPending()
        associationJob?.cancel()
        associationGeneration++
        queryGeneration++
        isQueryPending = false
        inputTokens.clear()
        lockedReading = null
        isCandidatesExpanded = false
        expandedToneFilter = ZhuyinTone.ANY
        activeEditIndex = null
        activeEditSentence = null
        editPositionCandidates = emptyList()
        dismissCandidateActionBar()
        if (::engine.isInitialized) engine.clearNodeOverrides()
        lastQueryResult = QueryResult(emptyList(), emptyList(), false)
        pendingPartialSegments.clear()
        predictedNextKeyIds.clear()
        canvasFullZhuyin?.predictedNextKeyIds = emptySet()
        nextWordAssociations = keepAssociations
        lastComposingTextSent = null
        if (updateConnection) {
            currentInputConnection?.setComposingText("", 1)
            currentInputConnection?.finishComposingText()
        }
        updateDynamicSideKeys()
        renderTopBarsAndCandidates()
    }

    private fun buildRawTokenDisplay(): String {
        return ZhuyinEngine.formatSafeZhuyinPreview(inputTokens, effectiveDecoderLayout())
    }

    private fun trailingToneAnchor(): ZhuyinTone {
        val last = inputTokens.lastOrNull()
        return if (last is InputToken.ToneAnchor) last.tone else ZhuyinTone.ANY
    }

    private fun renderTopBarsAndCandidates() {
        val renderStartedNs = System.nanoTime()
        renderTopBarsAndCandidatesInner()
        LatencyRecorder.recordNs(LatencyRecorder.Stage.RENDER, renderStartedNs)
    }

    private fun renderTopBarsAndCandidatesInner() {
        val ctx = themedContext ?: return
        val palette = currentPalette()
        val isComposing = inputTokens.isNotEmpty() && currentMode == KeyboardMode.ZHUYIN
        val showAssociations = !isComposing && currentMode == KeyboardMode.ZHUYIN && nextWordAssociations.isNotEmpty()
        val showCandidateBar = isComposing || showAssociations

        // Floating 34dp composing preview strip (INVISIBLE when idle, never GONE,
        // so IME window height and host-app layout never jump vertically).
        val stripVis = if (isComposing) View.VISIBLE else View.INVISIBLE
        if (barComposingStrip?.visibility != stripVis) {
            barComposingStrip?.visibility = stripVis
            // Nudge InputMethodService to recompute touchableRegion immediately
            // without triggering a measure/layout resize.
            rootView?.invalidate()
        }
        if (isComposing) {
            renderComposingPreviewStrip(ctx, palette)
        }

        // Single 44dp top bar toggles cleanly between Idle toolbar and Composing / Association bar
        setVisibilityIfChanged(barTopIdle, if (showCandidateBar) View.GONE else View.VISIBLE)
        setVisibilityIfChanged(barTopComposing, if (showCandidateBar) View.VISIBLE else View.GONE)

        btnAssocEmoji?.let { btn ->
            setVisibilityIfChanged(btn, if (showAssociations) View.VISIBLE else View.GONE)
        }

        btnExpandCandidates?.let { btn ->
            setVisibilityIfChanged(btn, if (isComposing) View.VISIBLE else View.GONE)
            // setImageResource re-decodes/re-layouts; only on state change.
            if (lastExpandIconExpanded != isCandidatesExpanded) {
                lastExpandIconExpanded = isCandidatesExpanded
                btn.setImageResource(
                    if (isCandidatesExpanded) R.drawable.ic_expand_less
                    else R.drawable.ic_expand_more
                )
                btn.imageTintList = ColorStateList.valueOf(
                    if (isCandidatesExpanded) palette.toolbarActiveTint
                    else palette.toolbarIconTint
                )
            }
        }

        updatePanelVisibilities()

        if (!showCandidateBar) return

        if (showAssociations) {
            setVisibilityIfChanged(emptyCandidateHintView, View.GONE)
            renderCandidatePool(nextWordAssociations, boldFirst = false)
            return
        }

        val candidates = if (activeEditIndex != null && editPositionCandidates.isNotEmpty()) {
            editPositionCandidates
        } else {
            lastQueryResult.candidates
        }
        setVisibilityIfChanged(
            emptyCandidateHintView,
            if (candidates.isEmpty()) View.VISIBLE else View.GONE
        )
        renderCandidatePoolFromCandidates(candidates, boldFirst = activeEditIndex == null)

        if (isCandidatesExpanded) {
            renderExpandedCandidateGrid(ctx, palette)
        }
    }

    /**
     * Diffed pooled-candidate render: text/typeface/visibility are only
     * touched when changed. Previously every render (several per keystroke:
     * side-key update, query result, composing strip) re-set all 22
     * TextViews, each setText/setTypeface invalidating layout and forcing
     * re-measure of the candidate row — a per-keystroke frame cost even
     * when the visible words were identical.
     */
    private fun renderCandidatePool(words: List<String>, boldFirst: Boolean) {
        val count = words.size.coerceAtMost(candidateTextPool.size)
        for (i in 0 until candidateTextPool.size) {
            val tv = candidateTextPool[i]
            if (i < count) {
                bindCandidatePoolSlot(i, tv, words[i], boldFirst && i == 0)
            } else {
                clearCandidatePoolSlot(i, tv)
            }
        }
        scrollCandidates?.let { if (it.scrollX != 0) it.scrollTo(0, 0) }
    }

    private fun renderCandidatePoolFromCandidates(candidates: List<Candidate>, boldFirst: Boolean) {
        val count = candidates.size.coerceAtMost(candidateTextPool.size)
        for (i in 0 until candidateTextPool.size) {
            val tv = candidateTextPool[i]
            if (i < count) {
                bindCandidatePoolSlot(i, tv, candidates[i].entry.word, boldFirst && i == 0)
            } else {
                clearCandidatePoolSlot(i, tv)
            }
        }
        scrollCandidates?.let { if (it.scrollX != 0) it.scrollTo(0, 0) }
    }

    private fun bindCandidatePoolSlot(i: Int, tv: TextView, word: String, bold: Boolean) {
        if (lastCandidateTexts[i] != word) {
            lastCandidateTexts[i] = word
            tv.text = word
        }
        if (lastCandidateBold[i] != bold) {
            lastCandidateBold[i] = bold
            tv.setTypeface(null, if (bold) Typeface.BOLD else Typeface.NORMAL)
            val palette = currentPalette()
            tv.background = cachedCandidateDrawable(palette, selected = bold && i == 0)
            tv.setTextColor(if (bold && i == 0) palette.keySelectedText else palette.keyPrimaryText)
        }
        setVisibilityIfChanged(tv, View.VISIBLE)
        if (i > 0) setVisibilityIfChanged(candidateDividerPool[i - 1], View.VISIBLE)
    }

    private fun cachedCandidateDrawable(
        palette: KeyboardThemePalette,
        selected: Boolean
    ): android.graphics.drawable.Drawable {
        if (cachedDrawableThemeBg != palette.keyboardBg) {
            cachedDrawableThemeBg = palette.keyboardBg
            cachedChipDrawable = null
            cachedToolbarDrawable = null
            cachedLockedChipDrawable = null
        }
        val corner = dpFloat(10)
        return if (selected) {
            cachedChipDrawable ?: palette.buildChipDrawable(false, corner)
                .also { cachedChipDrawable = it }
        } else {
            cachedToolbarDrawable ?: palette.buildToolbarButtonDrawable(false, corner)
                .also { cachedToolbarDrawable = it }
        }
    }

    private fun cachedLockedChipDrawable(
        palette: KeyboardThemePalette
    ): android.graphics.drawable.Drawable {
        if (cachedDrawableThemeBg != palette.keyboardBg) {
            cachedDrawableThemeBg = palette.keyboardBg
            cachedChipDrawable = null
            cachedToolbarDrawable = null
            cachedLockedChipDrawable = null
        }
        return cachedLockedChipDrawable
            ?: palette.buildChipDrawable(true, dpFloat(10))
                .also { cachedLockedChipDrawable = it }
    }

    private fun clearCandidatePoolSlot(i: Int, tv: TextView) {
        if (lastCandidateTexts[i] != null) lastCandidateTexts[i] = null
        setVisibilityIfChanged(tv, View.GONE)
        if (i > 0) setVisibilityIfChanged(candidateDividerPool[i - 1], View.GONE)
    }

    private fun renderComposingPreviewStrip(
        ctx: Context,
        palette: KeyboardThemePalette,
        overrideReadings: List<String>? = null
    ) {
        val hasFilter = lockedReading != null || trailingToneAnchor() != ZhuyinTone.ANY
        setVisibilityIfChanged(resetFilterChipView, if (hasFilter) View.VISIBLE else View.GONE)

        // In-place composing tap-to-edit ("組字列點字就地改"): render interactive
        // per-character chips when a multi-char composing sentence is active.
        val readingsBoxForChars = containerComposingReadings
        val topSentence = lastQueryResult.candidates.firstOrNull()?.takeIf {
            it.entry.word.length >= 2 &&
                it.entry.syllables.size == it.entry.word.length &&
                it.consumedTokenCount >= inputTokens.size
        }
        val charWord = topSentence?.entry?.word.orEmpty()
        if (readingsBoxForChars != null && charWord.isNotEmpty()) {
            val insertBase = if (resetFilterChipView != null) 1 else 0
            while (composingCharPool.size < charWord.length) {
                val idx = composingCharPool.size
                val charTv = TextView(ctx).apply {
                    gravity = Gravity.CENTER
                    isClickable = true
                    isFocusable = true
                    includeFontPadding = false
                    maxLines = 1
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                    setPadding(dp(6), dp(3), dp(6), dp(3))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        dp(28)
                    ).apply { marginEnd = dp(2) }
                    attachCrispDownHaptic(this)
                    setOnClickListener {
                        val sent = activeEditSentence ?: lastQueryResult.candidates.firstOrNull()
                            ?: return@setOnClickListener
                        if (activeEditIndex == idx) {
                            activeEditIndex = null
                            editPositionCandidates = emptyList()
                            renderTopBarsAndCandidates()
                        } else {
                            selectEditPosition(idx, sent)
                        }
                    }
                }
                composingCharPool.add(charTv)
                readingsBoxForChars.addView(charTv, insertBase + idx)
            }
            if (composingCharDivider == null) {
                val div = View(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(1), dp(16)).apply {
                        marginStart = dp(4)
                        marginEnd = dp(6)
                    }
                }
                composingCharDivider = div
                readingsBoxForChars.addView(div, insertBase + composingCharPool.size)
            }
            composingCharDivider?.setBackgroundColor(palette.dividerColor)
            setVisibilityIfChanged(composingCharDivider, View.VISIBLE)
            for (ci in 0 until composingCharPool.size) {
                val tv = composingCharPool[ci]
                if (ci < charWord.length) {
                    val chStr = charWord[ci].toString()
                    val isEditing = activeEditIndex == ci
                    if (tv.text != chStr) tv.text = chStr
                    tv.setTypeface(null, if (isEditing) Typeface.BOLD else Typeface.NORMAL)
                    tv.setTextColor(if (isEditing) palette.keyAccentText else palette.keyPrimaryText)
                    tv.background = if (isEditing) cachedLockedChipDrawable(palette) else null
                    setVisibilityIfChanged(tv, View.VISIBLE)
                } else {
                    setVisibilityIfChanged(tv, View.GONE)
                }
            }
        } else {
            for (tv in composingCharPool) setVisibilityIfChanged(tv, View.GONE)
            setVisibilityIfChanged(composingCharDivider, View.GONE)
        }

        val readings = overrideReadings
            ?: lastQueryResult.readings.ifEmpty { listOf(buildRawTokenDisplay()) }
        // Dynamically grow pool if needed so NO valid reading is ever truncated
        val readingsBox = containerComposingReadings
        while (readingChipPool.size < readings.size && readingsBox != null) {
            val chip = TextView(ctx).apply {
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                includeFontPadding = false
                maxLines = 1
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
                setPadding(dp(11), dp(4), dp(11), dp(4))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(30)
                ).apply { marginEnd = dp(6) }
                visibility = View.GONE
                attachCrispDownHaptic(this)
                setOnClickListener { v ->
                    val reading = v.getTag(R.id.container_composing_readings) as? String
                        ?: return@setOnClickListener
                    lockedReading = if (lockedReading == reading) null else reading
                    scheduleCandidatesRefresh()
                }
            }
            readingChipPool.add(chip)
            lastReadingTexts.add(null)
            lastReadingStates.add(-1)
            readingsBox.addView(chip)
        }

        val count = readings.size
        val lockedBgCorner = dpFloat(10)
        val themeChanged = lastReadingThemeBg != palette.keyboardBg
        if (themeChanged) {
            lastReadingThemeBg = palette.keyboardBg
        }

        for (i in 0 until readingChipPool.size) {
            val chip = readingChipPool[i]
            if (i < count) {
                val reading = readings[i]
                val isLocked = reading == lockedReading
                val isActive = isLocked || (lockedReading == null && i == 0)
                val stateCode = if (isLocked) 2 else if (isActive) 1 else 0
                // Zero-allocation diff: unchanged chips skip text/typeface/color
                // and locked-chip drawable allocation entirely.
                if (themeChanged || lastReadingTexts[i] != reading || lastReadingStates[i] != stateCode) {
                    lastReadingTexts[i] = reading
                    lastReadingStates[i] = stateCode
                    chip.setTag(R.id.container_composing_readings, reading)
                    chip.text = reading
                    chip.setTypeface(null, if (isActive) Typeface.BOLD else Typeface.NORMAL)
                    chip.setTextColor(
                        when {
                            isLocked -> palette.keyAccentText
                            isActive -> palette.keyPrimaryText
                            else -> palette.keyPrimarySubText
                        }
                    )
                    chip.background = if (isLocked) {
                        cachedLockedChipDrawable(palette)
                    } else {
                        null
                    }
                }
                setVisibilityIfChanged(chip, View.VISIBLE)
            } else {
                setVisibilityIfChanged(chip, View.GONE)
            }
        }
        // Long composing (5+ syllables): anchor to the RIGHT end so the
        // trailing Bopomofo being edited/deleted is always visible; the
        // strip itself stays VISIBLE whenever composing is non-empty.
        val scrollKey = readings.joinToString("|") + "#" + inputTokens.size
        if (scrollKey != lastStripScrollKey) {
            lastStripScrollKey = scrollKey
            barComposingStrip?.let { strip ->
                strip.post { strip.fullScroll(View.FOCUS_RIGHT) }
            }
        }
    }

    private fun renderExpandedCandidateGrid(ctx: Context, palette: KeyboardThemePalette) {
        val box = containerExpandedCandidates ?: return
        val toneBox = containerExpandedTones
        val isEditing = activeEditIndex != null && editPositionCandidates.isNotEmpty()
        val sourceList = if (isEditing) editPositionCandidates else lastQueryResult.candidates

        val signature = buildString {
            append(palette.keyboardBg)
            append('#').append(expandedToneFilter.ordinal)
            append('#').append(if (isEditing) activeEditIndex else -1)
            for (cand in sourceList) append('|').append(cand.entry.word)
        }
        if (signature == lastExpandedGridSignature && box.childCount > 0) return
        lastExpandedGridSignature = signature

        // 1. Top Tone Quick-Filter Pills: 不限 | 一聲 | ˊ | ˇ | ˋ | ˙
        if (toneBox != null) {
            toneBox.removeAllViews()
            val tonePills = listOf(
                ZhuyinTone.ANY to getString(R.string.expanded_tone_all),
                ZhuyinTone.FIRST to getString(R.string.expanded_tone_first),
                ZhuyinTone.SECOND to "ˊ",
                ZhuyinTone.THIRD to "ˇ",
                ZhuyinTone.FOURTH to "ˋ",
                ZhuyinTone.NEUTRAL to "˙"
            )
            val pillCorner = dpFloat(14)
            for ((tone, label) in tonePills) {
                val selected = expandedToneFilter == tone
                val pill = TextView(ctx).apply {
                    text = label
                    gravity = Gravity.CENTER
                    isClickable = true
                    isFocusable = true
                    maxLines = 1
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    setTypeface(null, if (selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
                    setTextColor(if (selected) palette.keySelectedText else palette.keyPrimaryText)
                    background = palette.buildChipDrawable(selected, pillCorner)
                    setPadding(dp(12), dp(4), dp(12), dp(4))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        dp(32)
                    ).apply { marginEnd = dp(6) }
                    attachCrispDownHaptic(this)
                    setOnClickListener {
                        if (expandedToneFilter != tone) {
                            expandedToneFilter = tone
                            renderExpandedCandidateGrid(ctx, palette)
                        }
                    }
                }
                toneBox.addView(pill)
            }
        }

        // Recycle existing tile TextViews into the pool
        for (r in 0 until box.childCount) {
            val rowView = box.getChildAt(r) as? LinearLayout ?: continue
            for (c in 0 until rowView.childCount) {
                (rowView.getChildAt(c) as? TextView)?.let { expandedCellPool.add(it) }
            }
        }
        box.removeAllViews()

        val categorized = ExpandedCandidateHelper.partitionAndFilter(sourceList, expandedToneFilter)
        val corner = dpFloat(KEY_CORNER_DP)
        val shadow = dp(KEY_SHADOW_DP)

        fun obtainTile(): TextView =
            if (expandedCellPool.isEmpty()) TextView(ctx)
            else expandedCellPool.removeAt(expandedCellPool.lastIndex).apply {
                (parent as? ViewGroup)?.removeView(this)
            }

        fun addSectionHeader(title: String, topMarginDp: Int) {
            val header = TextView(ctx).apply {
                text = title
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(palette.keyPrimarySubText)
                setPadding(dp(4), dp(topMarginDp), dp(4), dp(4))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            box.addView(header)
        }

        fun bindCandidateInteractions(cell: TextView, cand: Candidate) {
            attachCrispDownHaptic(cell)
            cell.setOnClickListener {
                dismissCandidateActionBar()
                if (activeEditIndex != null) {
                    isCandidatesExpanded = false
                    expandedToneFilter = ZhuyinTone.ANY
                    applyInPlaceNodeOverride(cand)
                } else {
                    expandedToneFilter = ZhuyinTone.ANY
                    commitCandidate(cand)
                }
            }
            cell.setOnLongClickListener {
                performKeyTapHaptic(cell)
                showCandidateActionBar(cand.entry.word)
                true
            }
        }

        // 2. Section 1: Phrases (詞組) — wrapped rounded pills, minHeight 46dp, horizontal padding 14dp
        if (categorized.phrases.isNotEmpty()) {
            addSectionHeader(getString(R.string.expanded_section_phrases), topMarginDp = 2)
            val availWidthPx = (resources.displayMetrics.widthPixels - dp(24)).coerceAtLeast(dp(240))
            val gapPx = dp(6)
            val padH = dp(14)
            var currentRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
            }
            var rowUsedPx = 0
            for (cand in categorized.phrases) {
                val cell = obtainTile().apply {
                    text = cand.entry.word
                    gravity = Gravity.CENTER
                    isClickable = true
                    isFocusable = true
                    maxLines = 1
                    minHeight = dp(46)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                    setTextColor(palette.keyPrimaryText)
                    setPadding(padH, dp(6), padH, dp(6))
                    background = palette.buildPrimaryKeyDrawable(corner, shadow)
                }
                bindCandidateInteractions(cell, cand)
                val estWidth = (cell.paint.measureText(cand.entry.word).toInt() + padH * 2 + dp(4))
                    .coerceAtLeast(dp(64))
                if (rowUsedPx > 0 && rowUsedPx + gapPx + estWidth > availWidthPx) {
                    box.addView(currentRow)
                    currentRow = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(6) }
                    }
                    rowUsedPx = 0
                }
                cell.layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(46)
                ).apply { marginEnd = gapPx }
                currentRow.addView(cell)
                rowUsedPx += (if (rowUsedPx > 0) gapPx else 0) + estWidth
            }
            if (currentRow.childCount > 0) {
                box.addView(currentRow)
            }
        }

        // 3. Section 2: Single Characters (單字) — 5-col (6-col on wide screens), minHeight 48dp
        if (categorized.singleChars.isNotEmpty()) {
            addSectionHeader(
                getString(R.string.expanded_section_single_chars),
                topMarginDp = if (categorized.phrases.isNotEmpty()) 4 else 2
            )
            val cols = if (resources.configuration.screenWidthDp >= 440) 6 else 5
            val list = categorized.singleChars
            var idx = 0
            while (idx < list.size) {
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dp(48)
                    ).apply { bottomMargin = dp(5) }
                }
                for (c in 0 until cols) {
                    val cand = list.getOrNull(idx + c)
                    if (cand != null) {
                        val cell = obtainTile().apply {
                            text = cand.entry.word
                            gravity = Gravity.CENTER
                            isClickable = true
                            isFocusable = true
                            maxLines = 1
                            minHeight = dp(48)
                            setPadding(0, 0, 0, 0)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                            setTextColor(palette.keyPrimaryText)
                            background = palette.buildPrimaryKeyDrawable(corner, shadow)
                            layoutParams = LinearLayout.LayoutParams(
                                0,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                1f
                            ).apply {
                                if (c < cols - 1) marginEnd = dp(5)
                            }
                        }
                        bindCandidateInteractions(cell, cand)
                        row.addView(cell)
                    } else {
                        row.addView(
                            View(ctx).apply {
                                layoutParams = LinearLayout.LayoutParams(
                                    0,
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    1f
                                ).apply {
                                    if (c < cols - 1) marginEnd = dp(5)
                                }
                            }
                        )
                    }
                }
                box.addView(row)
                idx += cols
            }
        }

        scrollExpandedCandidates?.scrollTo(0, 0)
    }

    /**
     * Crisp hardware linear-motor tap feedback aligned with Xiaomi / Gboard stock feel.
     * Never uses Vibrator.vibrate(createOneShot) which causes mushy buzz on X-axis motors.
     */
    private fun showCandidateActionBar(word: String) {
        if (word.isBlank()) return
        pendingActionWord = word
        tvCandActionWord?.text = getString(R.string.cand_action_word_format, word)
        val isUserWord = ::userDictStore.isInitialized && userDictStore.hasUserWord(word)
        setVisibilityIfChanged(btnCandDeleteUser, if (isUserWord) View.VISIBLE else View.GONE)
        setVisibilityIfChanged(barCandidateAction, View.VISIBLE)
    }

    private fun dismissCandidateActionBar() {
        pendingActionWord = null
        setVisibilityIfChanged(barCandidateAction, View.GONE)
    }

    private fun selectEditPosition(charIndex: Int, sentence: Candidate) {
        dismissCandidateActionBar()
        activeEditIndex = charIndex
        activeEditSentence = sentence
        val snapshotTokens = inputTokens.toList()
        val useFull = prefs.useFullKeyboard
        serviceScope.launch {
            val options = withContext(queryDispatcher) {
                engine.queryCandidatesAtPosition(
                    tokens = snapshotTokens,
                    charIndex = charIndex,
                    activeSentence = sentence,
                    useFullKeyboard = useFull,
                    maxResults = CANDIDATE_POOL_SIZE
                )
            }
            if (activeEditIndex == charIndex && inputTokens == snapshotTokens) {
                editPositionCandidates = options
                renderTopBarsAndCandidates()
            }
        }
    }

    private fun applyInPlaceNodeOverride(optionIndex: Int) {
        val chosen = editPositionCandidates.getOrNull(optionIndex) ?: return
        applyInPlaceNodeOverride(chosen)
    }

    private fun applyInPlaceNodeOverride(chosen: Candidate) {
        val editIdx = activeEditIndex ?: return
        val sentence = activeEditSentence ?: lastQueryResult.candidates.firstOrNull() ?: return
        val applied = engine.overrideNode(
            charIndex = editIdx,
            spanChars = chosen.entry.syllables.size.coerceAtLeast(1),
            word = chosen.entry.word,
            tokens = inputTokens.toList(),
            useFullKeyboard = prefs.useFullKeyboard,
            activeSentence = sentence,
            chosenEntry = chosen.entry
        )
        activeEditIndex = null
        editPositionCandidates = emptyList()
        if (applied) {
            scheduleCandidatesRefresh(forceFullQuery = true)
        } else {
            renderTopBarsAndCandidates()
        }
    }

    private fun performKeyTapHaptic(view: View?) {
        if (!prefs.hapticEnabled) return
        view?.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
    }

    private fun performLongPressHaptic(view: View?) {
        if (!prefs.hapticEnabled) return
        view?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    private fun performCursorScrub(steps: Int) {
        if (steps == 0) return
        val keyCode = if (steps < 0) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT
        val count = kotlin.math.abs(steps).coerceAtMost(8)
        lastCommitUndo = null
        pendingInternalCursorEvents += count
        repeat(count) {
            sendDownUpKeyEvents(keyCode)
        }
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun attachSpacebarCursorScrub(
        spaceView: View,
        switchTargetMode: KeyboardMode = KeyboardMode.ABC,
        tapAction: () -> Unit
    ) {
        val touchSlop = android.view.ViewConfiguration.get(spaceView.context).scaledTouchSlop.toFloat()
        val density = resources.displayMetrics.density
        val stepPx = SPACE_SCRUB_STEP_DP * density
        val langSwitchThresholdPx = SPACE_LANG_SWITCH_THRESHOLD_DP * density
        val switchLabelRes = if (switchTargetMode == KeyboardMode.ABC) {
            R.string.key_switch_to_en
        } else {
            R.string.key_switch_to_zh
        }
        var downX = 0f
        var lastX = 0f
        var accumPx = 0f
        var isDown = false
        var isScrubbing = false
        var isLangSwitching = false
        var langSwitchArmed = false
        var activeMode = prefs.spacebarSwipeMode
        var savedText: CharSequence? = null
        var savedTextColor: Int = 0
        var savedBg: android.graphics.drawable.Drawable? = null
        var holdScrubRunnable: Runnable? = null

        fun applyHighlight(v: View, labelText: String) {
            if (v is TextView) {
                if (savedText == null) {
                    savedText = v.text
                    savedTextColor = v.currentTextColor
                    savedBg = v.background
                }
                val palette = currentPalette()
                v.text = labelText
                v.setTextColor(palette.keySelectedText)
                v.background = palette.buildSelectedKeyDrawable(dpFloat(KEY_CORNER_DP), dp(KEY_SHADOW_DP))
            }
        }

        fun restoreSpaceVisual(v: View) {
            if (v is TextView && savedText != null) {
                v.text = savedText
                v.setTextColor(savedTextColor)
                v.background = savedBg
                savedText = null
                savedBg = null
            }
        }

        fun handleLangSwitchMove(v: View, absDx: Float) {
            if (absDx >= langSwitchThresholdPx) {
                val wasArmed = langSwitchArmed
                isLangSwitching = true
                langSwitchArmed = true
                if (!wasArmed) {
                    if (prefs.hapticEnabled) {
                        v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    }
                    applyHighlight(v, getString(switchLabelRes))
                }
            } else if (langSwitchArmed && absDx < langSwitchThresholdPx * SPACE_LANG_SWITCH_DISARM_RATIO) {
                langSwitchArmed = false
                restoreSpaceVisual(v)
            }
        }

        fun handleScrubStep(v: View, curX: Float) {
            accumPx += (curX - lastX)
            val steps = (accumPx / stepPx).toInt()
            if (steps != 0) {
                accumPx -= steps * stepPx
                if (prefs.hapticEnabled) {
                    v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                }
                performCursorScrub(steps)
            }
        }

        fun cancelHoldRunnable() {
            holdScrubRunnable?.let { mainHandler.removeCallbacks(it) }
            holdScrubRunnable = null
        }

        spaceView.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    cancelHoldRunnable()
                    downX = event.rawX
                    lastX = downX
                    accumPx = 0f
                    isDown = true
                    isScrubbing = false
                    isLangSwitching = false
                    langSwitchArmed = false
                    activeMode = prefs.spacebarSwipeMode
                    savedText = null
                    savedBg = null
                    v.isPressed = true
                    if (prefs.hapticEnabled) {
                        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    }
                    if (activeMode == SpacebarSwipeMode.BOTH_LONG_PRESS) {
                        val r = Runnable {
                            if (isDown && !isLangSwitching && !isScrubbing) {
                                isScrubbing = true
                                accumPx = 0f
                                if (prefs.hapticEnabled) {
                                    v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                }
                                applyHighlight(v, getString(R.string.key_cursor_scrub))
                            }
                        }
                        holdScrubRunnable = r
                        mainHandler.postDelayed(r, SPACE_SCRUB_HOLD_MS)
                    }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val curX = event.rawX
                    val absDx = kotlin.math.abs(curX - downX)
                    when (activeMode) {
                        SpacebarSwipeMode.SWITCH_LANGUAGE -> {
                            handleLangSwitchMove(v, absDx)
                        }
                        SpacebarSwipeMode.CURSOR_SCRUB -> {
                            if (!isScrubbing && absDx > touchSlop) {
                                isScrubbing = true
                                accumPx = 0f
                                applyHighlight(v, getString(R.string.key_cursor_scrub))
                            }
                            if (isScrubbing) {
                                handleScrubStep(v, curX)
                            }
                        }
                        SpacebarSwipeMode.BOTH_LONG_PRESS -> {
                            if (isScrubbing) {
                                handleScrubStep(v, curX)
                            } else if (isLangSwitching || absDx >= langSwitchThresholdPx) {
                                cancelHoldRunnable()
                                handleLangSwitchMove(v, absDx)
                            } else if (absDx > touchSlop) {
                                cancelHoldRunnable()
                            }
                        }
                    }
                    lastX = curX
                    true
                }
                MotionEvent.ACTION_UP -> {
                    isDown = false
                    cancelHoldRunnable()
                    v.isPressed = false
                    when {
                        isLangSwitching -> {
                            restoreSpaceVisual(v)
                            if (langSwitchArmed) {
                                commitComposingTopIfNeeded()
                                switchMode(switchTargetMode)
                            }
                        }
                        isScrubbing -> {
                            restoreSpaceVisual(v)
                        }
                        else -> tapAction()
                    }
                    isScrubbing = false
                    isLangSwitching = false
                    langSwitchArmed = false
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    isDown = false
                    cancelHoldRunnable()
                    v.isPressed = false
                    restoreSpaceVisual(v)
                    isScrubbing = false
                    isLangSwitching = false
                    langSwitchArmed = false
                    true
                }
                else -> false
            }
        }
    }

    private fun dpFloat(value: Int): Float {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        )
    }

    companion object {
        private const val MAX_CACHED_CONTEXT_CHARS = 64
        private const val RERANK_DEBOUNCE_MS = 20L
        private const val RERANK_TIMEOUT_MS = 80L
        private const val SPACE_SCRUB_STEP_DP = 12f
        private const val SPACE_LANG_SWITCH_THRESHOLD_DP = 28f
        private const val SPACE_LANG_SWITCH_DISARM_RATIO = 0.65f
        private const val SPACE_SCRUB_HOLD_MS = 260L
        private const val CANVAS_ID_123 = "__123__"
        private const val CANVAS_ID_PUNCT = "__punct__"
        private const val CANVAS_ID_LANG = "__lang__"
        private const val CANVAS_ID_SPACE = "__space__"
        private const val CANVAS_ID_BACK = "__back__"
        private const val CANVAS_ID_ENTER = "__enter__"
        private const val TAG_ENTER_KEY = "enter_action_key"
        private const val KEY_CORNER_DP = 10
        private const val ENTER_PILL_CORNER_DP = 22
        private const val KEY_SHADOW_DP = 1
        private const val BASE_BOTTOM_PADDING_DP = 6
        private const val MIN_IME_SYSTEM_BAR_FLOOR_DP = 48
        private const val FLICK_THRESHOLD_DP = 26
        private const val LONG_PRESS_DELAY_MS = 380L
        private const val MAX_COMPOSING_TOKENS = 40
        private const val TRANSLATE_CONTEXT_CHAR_LIMIT = 200
        private const val CANDIDATE_POOL_SIZE = 22
        private const val PREFETCH_IDLE_MS = 150L
        private const val PREFETCH_MAX_NEXT = 16
        private val PREFETCH_TONES = listOf(
            ZhuyinTone.SECOND, ZhuyinTone.THIRD, ZhuyinTone.FOURTH, ZhuyinTone.NEUTRAL
        )
        private const val READING_POOL_SIZE = 32
        private const val REPEAT_DELETE_INITIAL_DELAY_MS = 420L
        private const val REPEAT_DELETE_INTERVAL_MS = 70L
        private const val DICTIONARY_LOAD_FALLBACK_MS = 500L
        private const val DERIVED_PREWARM_DELAY_MS = 250L
        private const val RAPID_TYPING_WINDOW_MS = 120L
        private const val FUZZY_FILL_IN_DELAY_MS = 200L

    }
}
