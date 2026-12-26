package com.zhuyin9grid.ime

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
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
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.hypot

class Zhuyin9GridImeService : InputMethodService() {

    private enum class KeyboardMode {
        ZHUYIN,
        SYMBOLS,
        ABC
    }

    private enum class ShiftState {
        OFF,
        SINGLE_UPPER,
        CAPS_LOCK
    }

    private sealed class AiUiState {
        data object Idle : AiUiState()
        data class Loading(val actionLabel: String) : AiUiState()
        data class MissingApiKey(val message: String) : AiUiState()
        data class Error(val message: String) : AiUiState()
        data class Preview(
            val actionLabel: String,
            val originalText: String,
            val resultText: String,
            val wasSelection: Boolean
        ) : AiUiState()
    }

    private lateinit var prefs: ImePreferences
    private lateinit var engine: ZhuyinEngine
    private val aiClient = AiAssistantClient()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var aiRequestJob: Job? = null
    private var layoutRebuildJob: Job? = null

    private var themedContext: Context? = null
    private var rootView: View? = null
    private var btnAiToggle: TextView? = null
    private var btnEmojiToggle: TextView? = null
    private var barAiActions: View? = null
    private var barEmojiPanel: View? = null
    private var containerEmojis: LinearLayout? = null
    private var containerCandidates: LinearLayout? = null
    private var scrollCandidates: HorizontalScrollView? = null
    private var rowFiveTones: View? = null

    private var panelZhuyin: LinearLayout? = null
    private var panelSymbols: LinearLayout? = null
    private var panelAbc: LinearLayout? = null

    private var leftFuncColumn: View? = null
    private var leftReadingScroll: ScrollView? = null
    private var containerLeftReadings: LinearLayout? = null

    private var btnTone1: TextView? = null
    private var btnTone2: TextView? = null
    private var btnTone3: TextView? = null
    private var btnTone4: TextView? = null
    private var btnTone5: TextView? = null
    private var keySpace: TextView? = null
    private var keyRetype: TextView? = null
    private var keyAnyTone: TextView? = null

    private val mainSlotButtons = mutableListOf<TextView>()
    private val enterButtons = mutableListOf<TextView>()
    private val symbolRows = mutableListOf<View>()
    private val abcRows = mutableListOf<View>()
    private val abcLetterButtons = mutableListOf<TextView>()
    private var abcShiftButton: TextView? = null

    private var symbolPopup: PopupWindow? = null
    private var flickPreviewPopup: PopupWindow? = null
    private var activeLongPressRunnable: Runnable? = null
    private var activePressedKeyView: View? = null

    private var activeLayoutPreset: ZhuyinLayoutPreset = ZhuyinLayoutPreset.DEFAULT
    private var currentMode: KeyboardMode = KeyboardMode.ZHUYIN
    private var symbolPageIndex: Int = 0
    private var shiftState: ShiftState = ShiftState.OFF
    private var lastNightModeMask: Int = Configuration.UI_MODE_NIGHT_UNDEFINED
    private var systemNavBarBottomInsetPx: Int = 0

    private var isPasswordMode: Boolean = false
    private var currentActionId: Int = EditorInfo.IME_ACTION_NONE
    private var currentActionLabel: String = ""
    private var lastCommittedWord: String? = null

    private var isAiBarExpanded: Boolean = false
    private var isEmojiBarExpanded: Boolean = false
    private var aiUiState: AiUiState = AiUiState.Idle

    private val inputTokens = mutableListOf<InputToken>()
    private var lastClearedTokens: List<InputToken> = emptyList()
    private var lockedReading: String? = null
    private var lastQueryResult: QueryResult = QueryResult(emptyList(), emptyList(), false)

    private var repeatDeleteRunnable: Runnable? = null

    // Strong reference required because SharedPreferences stores listeners weakly
    private val preferenceChangeListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            when (key) {
                ImePreferences.KEY_LAYOUT_PRESET -> {
                    mainHandler.post {
                        applyLayoutPresetLive(prefs.layoutPreset)
                    }
                }

                ImePreferences.KEY_SHOW_FIVE_TONE_BAR -> {
                    mainHandler.post {
                        applyFiveToneBarVisibility()
                        rootView?.requestLayout()
                        window?.window?.decorView?.requestLayout()
                    }
                }

                ImePreferences.KEY_AUTO_SEGMENT -> {
                    mainHandler.post {
                        if (inputTokens.isNotEmpty()) {
                            refreshCandidatesAndComposing()
                        }
                    }
                }

                ImePreferences.KEY_HEIGHT_MODE,
                ImePreferences.KEY_EXTRA_BOTTOM_PADDING_DP,
                ImePreferences.KEY_HAPTIC_ENABLED -> {
                    mainHandler.post {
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
        super.onCreate()
        prefs = ImePreferences(this)
        activeLayoutPreset = prefs.layoutPreset
        prefs.registerOnPreferenceChangeListener(preferenceChangeListener)
        engine = ZhuyinEngine(prefs.createUserFrequencyStore(), initialLayout = activeLayoutPreset)
        lastNightModeMask = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        currentActionLabel = getString(R.string.action_newline)
        loadDictionaryAsync(activeLayoutPreset)
    }

    private fun loadDictionaryAsync(initialLayout: ZhuyinLayoutPreset) {
        serviceScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    assets.open(DICTIONARY_ASSET_NAME).use { stream ->
                        engine.loadFromStream(stream, initialLayout)
                    }
                }.isSuccess
            }
            if (loaded) {
                // If layout changed while dictionary was loading, rebuild immediately
                val desired = prefs.layoutPreset
                if (engine.currentLayout != desired) {
                    rebuildEngineIndexAsync(desired)
                } else if (inputTokens.isNotEmpty()) {
                    refreshCandidatesAndComposing()
                }
            }
        }
    }

    private fun rebuildEngineIndexAsync(newPreset: ZhuyinLayoutPreset) {
        layoutRebuildJob?.cancel()
        layoutRebuildJob = serviceScope.launch {
            withContext(Dispatchers.IO) {
                engine.rebuildForLayout(newPreset)
            }
            if (inputTokens.isNotEmpty()) {
                refreshCandidatesAndComposing()
            }
        }
    }

    private fun applyLayoutPresetLive(newPreset: ZhuyinLayoutPreset) {
        if (newPreset == activeLayoutPreset && engine.currentLayout == newPreset) {
            bindMainGridSlots(newPreset)
            return
        }
        activeLayoutPreset = newPreset
        resetAllKeyInteractions()
        lastClearedTokens = emptyList()
        clearComposingState(updateConnection = true)
        bindMainGridSlots(newPreset)
        rebuildEngineIndexAsync(newPreset)
        rootView?.requestLayout()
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
        val ctx = ContextThemeWrapper(this, R.style.Theme_Zhuyin9GridIME)
        themedContext = ctx
        val view = LayoutInflater.from(ctx).inflate(R.layout.keyboard_view, null)
        rootView = view

        activeLayoutPreset = prefs.layoutPreset
        enterButtons.clear()
        bindViews(view)
        configureImeWindow()
        setupBottomInsetsGuard(view)
        setupAiAndEmojiToolbars(ctx, view)
        setupZhuyinPanelControls(view)
        bindMainGridSlots(activeLayoutPreset)
        buildSymbolsPanel(ctx)
        buildAbcPanel(ctx)
        applyFiveToneBarVisibility()
        applyKeyboardHeight()
        applyBottomInsetPadding()
        updateEnterKeyLabels()
        updateToolbarToggleVisuals()
        switchMode(currentMode)
        renderCandidateAndReadingViews()
        return view
    }

    override fun onWindowShown() {
        super.onWindowShown()
        configureImeWindow()
        applyLayoutPresetLive(prefs.layoutPreset)
        applyFiveToneBarVisibility()
        applyKeyboardHeight()
        applyBottomInsetPadding()
        rootView?.let { ViewCompat.requestApplyInsets(it) }
    }

    override fun onWindowHidden() {
        super.onWindowHidden()
        resetAllKeyInteractions()
    }

    override fun onComputeInsets(outInsets: Insets) {
        super.onComputeInsets(outInsets)
        if (!isFullscreenMode) {
            outInsets.contentTopInsets = outInsets.visibleTopInsets
        }
        outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_CONTENT
    }

    /**
     * Keeps the IME system bar (collapse chevron ⌄, gesture bar, globe 🌐) on HyperOS / Android 15
     * cleanly separated below the keyboard with a matching opaque background color like Gboard.
     */
    private fun configureImeWindow() {
        val win = window?.window ?: return
        val ctx = themedContext ?: this
        WindowCompat.setDecorFitsSystemWindows(win, true)
        @Suppress("DEPRECATION")
        win.navigationBarColor = ContextCompat.getColor(ctx, R.color.kb_background)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            win.isNavigationBarContrastEnforced = false
        }
        val isLightMode =
            (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) !=
                Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(win, win.decorView).isAppearanceLightNavigationBars = isLightMode
    }

    private fun setupBottomInsetsGuard(view: View) {
        ViewCompat.setOnApplyWindowInsetsListener(view) { v, windowInsets ->
            val navBarBottom = windowInsets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            val ancestorReservedBottom = computeAncestorBottomPadding(v)
            val unreservedBottom = (navBarBottom - ancestorReservedBottom).coerceAtLeast(0)
            if (unreservedBottom != systemNavBarBottomInsetPx) {
                systemNavBarBottomInsetPx = unreservedBottom
                applyBottomInsetPadding()
            }
            windowInsets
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
        val root = rootView ?: return
        val bottomPadding = dp(BASE_BOTTOM_PADDING_DP) +
            systemNavBarBottomInsetPx +
            dp(prefs.extraBottomPaddingDp)
        if (root.paddingBottom != bottomPadding) {
            root.setPadding(
                root.paddingLeft,
                root.paddingTop,
                root.paddingRight,
                bottomPadding
            )
        }
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        resetAllKeyInteractions()
        cancelAiState()
        lastCommittedWord = null
        lastClearedTokens = emptyList()
        configureImeWindow()
        applyLayoutPresetLive(prefs.layoutPreset)
        applyFiveToneBarVisibility()
        applyKeyboardHeight()
        applyBottomInsetPadding()
        clearComposingState(updateConnection = false)
        adaptToEditorInfo(info)
        renderCandidateAndReadingViews()
        rootView?.let { ViewCompat.requestApplyInsets(it) }
    }

    private fun adaptToEditorInfo(info: EditorInfo?) {
        val inputType = info?.inputType ?: 0
        val inputClass = inputType and InputType.TYPE_MASK_CLASS
        val variation = inputType and InputType.TYPE_MASK_VARIATION

        isPasswordMode = isPasswordInputType(inputClass, variation)

        val targetMode = when {
            isPasswordMode -> KeyboardMode.ABC
            inputClass == InputType.TYPE_CLASS_NUMBER ||
                inputClass == InputType.TYPE_CLASS_PHONE ||
                inputClass == InputType.TYPE_CLASS_DATETIME -> KeyboardMode.SYMBOLS
            else -> KeyboardMode.ZHUYIN
        }
        if (targetMode == KeyboardMode.SYMBOLS) {
            symbolPageIndex = 0
            themedContext?.let { buildSymbolsPanel(it) }
            applyKeyboardHeight()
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

        currentActionLabel = when (currentActionId) {
            EditorInfo.IME_ACTION_SEARCH -> getString(R.string.action_search)
            EditorInfo.IME_ACTION_SEND -> getString(R.string.action_send)
            EditorInfo.IME_ACTION_GO -> getString(R.string.action_go)
            EditorInfo.IME_ACTION_NEXT -> getString(R.string.action_next)
            EditorInfo.IME_ACTION_DONE -> getString(R.string.action_done)
            else -> getString(R.string.action_newline)
        }

        updateEnterKeyLabels()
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

    private fun updateEnterKeyLabels() {
        val label = currentActionLabel.ifEmpty { getString(R.string.action_newline) }
        for (btn in enterButtons) {
            btn.text = label
        }
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        resetAllKeyInteractions()
        cancelAiState()
        clearComposingState(updateConnection = false)
    }

    override fun onDestroy() {
        prefs.unregisterOnPreferenceChangeListener(preferenceChangeListener)
        resetAllKeyInteractions()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun bindViews(view: View) {
        btnAiToggle = view.findViewById(R.id.btn_ai_toggle)
        btnEmojiToggle = view.findViewById(R.id.btn_emoji_toggle)
        barAiActions = view.findViewById(R.id.bar_ai_actions)
        barEmojiPanel = view.findViewById(R.id.bar_emoji_panel)
        containerEmojis = view.findViewById(R.id.container_emojis)
        containerCandidates = view.findViewById(R.id.container_candidates)
        scrollCandidates = view.findViewById(R.id.scroll_candidates)
        rowFiveTones = view.findViewById(R.id.row_five_tones)

        panelZhuyin = view.findViewById(R.id.panel_zhuyin)
        panelSymbols = view.findViewById(R.id.panel_symbols)
        panelAbc = view.findViewById(R.id.panel_abc)

        leftFuncColumn = view.findViewById(R.id.left_func_column)
        leftReadingScroll = view.findViewById(R.id.left_reading_scroll)
        containerLeftReadings = view.findViewById(R.id.container_left_readings)

        btnTone1 = view.findViewById(R.id.btn_tone_1)
        btnTone2 = view.findViewById(R.id.btn_tone_2)
        btnTone3 = view.findViewById(R.id.btn_tone_3)
        btnTone4 = view.findViewById(R.id.btn_tone_4)
        btnTone5 = view.findViewById(R.id.btn_tone_5)
        keySpace = view.findViewById(R.id.key_space)
        keyRetype = view.findViewById(R.id.key_retype)
        keyAnyTone = view.findViewById(R.id.key_any_tone)

        mainSlotButtons.clear()
        val slotIds = intArrayOf(
            R.id.key_slot_0,
            R.id.key_slot_1,
            R.id.key_slot_2,
            R.id.key_slot_3,
            R.id.key_slot_4,
            R.id.key_slot_5,
            R.id.key_slot_6,
            R.id.key_slot_7,
            R.id.key_slot_8,
            R.id.key_slot_9,
            R.id.key_slot_10
        )
        for (id in slotIds) {
            mainSlotButtons.add(view.findViewById(id))
        }
    }

    private fun setupAiAndEmojiToolbars(ctx: Context, root: View) {
        btnAiToggle?.setOnClickListener { v ->
            performKeyFeedback(v, false)
            isAiBarExpanded = !isAiBarExpanded
            if (isAiBarExpanded) {
                isEmojiBarExpanded = false
            } else if (aiUiState !is AiUiState.Loading) {
                aiUiState = AiUiState.Idle
            }
            updateToolbarToggleVisuals()
            renderCandidateAndReadingViews()
        }

        btnEmojiToggle?.setOnClickListener { v ->
            performKeyFeedback(v, false)
            toggleEmojiStrip()
        }

        root.findViewById<View>(R.id.btn_ai_proofread).setOnClickListener { v ->
            performKeyFeedback(v, false)
            triggerAiAction(AiAction.PROOFREAD)
        }
        root.findViewById<View>(R.id.btn_ai_polish).setOnClickListener { v ->
            performKeyFeedback(v, false)
            triggerAiAction(AiAction.POLISH)
        }
        root.findViewById<View>(R.id.btn_ai_zh_to_en).setOnClickListener { v ->
            performKeyFeedback(v, false)
            triggerAiAction(AiAction.ZH_TO_EN)
        }
        root.findViewById<View>(R.id.btn_ai_en_to_zh).setOnClickListener { v ->
            performKeyFeedback(v, false)
            triggerAiAction(AiAction.EN_TO_ZH)
        }

        containerEmojis?.let { box ->
            box.removeAllViews()
            for (emoji in QUICK_EMOJIS) {
                val tv = TextView(ctx).apply {
                    text = emoji
                    gravity = Gravity.CENTER
                    isClickable = true
                    isFocusable = true
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                    setPadding(dp(8), dp(2), dp(8), dp(2))
                    setOnClickListener { v ->
                        performKeyFeedback(v, false)
                        commitComposingTopIfNeeded()
                        currentInputConnection?.commitText(emoji, 1)
                    }
                }
                box.addView(tv)
            }
        }
    }

    private fun toggleEmojiStrip() {
        isEmojiBarExpanded = !isEmojiBarExpanded
        if (isEmojiBarExpanded) {
            isAiBarExpanded = false
            if (aiUiState !is AiUiState.Loading) {
                aiUiState = AiUiState.Idle
            }
        }
        updateToolbarToggleVisuals()
        renderCandidateAndReadingViews()
    }

    private fun updateToolbarToggleVisuals() {
        val ctx = themedContext ?: this
        barAiActions?.visibility = if (isAiBarExpanded) View.VISIBLE else View.GONE
        barEmojiPanel?.visibility = if (isEmojiBarExpanded) View.VISIBLE else View.GONE
        btnAiToggle?.let { btn ->
            btn.isSelected = isAiBarExpanded
            btn.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    if (isAiBarExpanded) R.color.kb_chip_selected_text else R.color.kb_chip_text
                )
            )
        }
    }

    private fun applyFiveToneBarVisibility() {
        val show = currentMode == KeyboardMode.ZHUYIN && prefs.showFiveToneBar
        rowFiveTones?.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun triggerAiAction(action: AiAction) {
        commitComposingTopIfNeeded()

        val config = prefs.getAiConfig()
        if (!config.isConfigured) {
            aiUiState = AiUiState.MissingApiKey(getString(R.string.ai_missing_key_prompt))
            renderCandidateAndReadingViews()
            return
        }

        val ic = currentInputConnection
        val selected = ic?.getSelectedText(0)?.toString().orEmpty()
        val wasSelection = selected.isNotBlank()
        val sourceText = if (wasSelection) {
            selected
        } else {
            ic?.getTextBeforeCursor(AI_CONTEXT_CHAR_LIMIT, 0)?.toString().orEmpty()
        }

        if (sourceText.isBlank()) {
            aiUiState = AiUiState.Error(getString(R.string.ai_no_text_prompt))
            renderCandidateAndReadingViews()
            return
        }

        aiRequestJob?.cancel()
        aiUiState = AiUiState.Loading(action.label)
        renderCandidateAndReadingViews()

        aiRequestJob = serviceScope.launch {
            val result = aiClient.processText(config, action, sourceText)
            result.onSuccess { output ->
                aiUiState = AiUiState.Preview(
                    actionLabel = action.label,
                    originalText = sourceText,
                    resultText = output,
                    wasSelection = wasSelection
                )
                renderCandidateAndReadingViews()
            }.onFailure { err ->
                aiUiState = AiUiState.Error(err.message ?: "AI 處理失敗")
                renderCandidateAndReadingViews()
            }
        }
    }

    private fun applyAiPreview(preview: AiUiState.Preview) {
        val ic = currentInputConnection ?: return
        if (preview.wasSelection) {
            ic.commitText(preview.resultText, 1)
        } else {
            ic.beginBatchEdit()
            ic.deleteSurroundingText(preview.originalText.length, 0)
            ic.commitText(preview.resultText, 1)
            ic.endBatchEdit()
        }
        aiUiState = AiUiState.Idle
        isAiBarExpanded = false
        updateToolbarToggleVisuals()
        renderCandidateAndReadingViews()
    }

    private fun cancelAiState() {
        aiRequestJob?.cancel()
        aiRequestJob = null
        if (aiUiState !is AiUiState.Idle) {
            aiUiState = AiUiState.Idle
        }
    }

    private fun openSettingsActivity() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { startActivity(intent) }
    }

    private fun setupZhuyinPanelControls(root: View) {
        // Persistent five-tone row
        btnTone1?.setOnClickListener { v ->
            performKeyFeedback(v, false)
            onToneKeyTapped(ZhuyinTone.FIRST)
        }
        btnTone2?.setOnClickListener { v ->
            performKeyFeedback(v, false)
            onToneKeyTapped(ZhuyinTone.SECOND)
        }
        btnTone3?.setOnClickListener { v ->
            performKeyFeedback(v, false)
            onToneKeyTapped(ZhuyinTone.THIRD)
        }
        btnTone4?.setOnClickListener { v ->
            performKeyFeedback(v, false)
            onToneKeyTapped(ZhuyinTone.FOURTH)
        }
        btnTone5?.setOnClickListener { v ->
            performKeyFeedback(v, false)
            onToneKeyTapped(ZhuyinTone.NEUTRAL)
        }

        // Left idle column: 123 / #@& / 。， / 中/英
        root.findViewById<View>(R.id.key_left_123).setOnClickListener { v ->
            performKeyFeedback(v, false)
            commitComposingTopIfNeeded()
            symbolPageIndex = 0
            themedContext?.let { buildSymbolsPanel(it) }
            applyKeyboardHeight()
            switchMode(KeyboardMode.SYMBOLS)
        }
        root.findViewById<View>(R.id.key_left_sym).setOnClickListener { v ->
            performKeyFeedback(v, false)
            commitComposingTopIfNeeded()
            symbolPageIndex = 1
            themedContext?.let { buildSymbolsPanel(it) }
            applyKeyboardHeight()
            switchMode(KeyboardMode.SYMBOLS)
        }
        val leftPunct = root.findViewById<View>(R.id.key_left_punct)
        leftPunct.setOnClickListener { v ->
            performKeyFeedback(v, false)
            commitComposingTopIfNeeded()
            lastCommittedWord = null
            currentInputConnection?.commitText("，", 1)
        }
        leftPunct.setOnLongClickListener { v ->
            performKeyFeedback(v, true)
            commitComposingTopIfNeeded()
            lastCommittedWord = null
            currentInputConnection?.commitText("。", 1)
            true
        }
        root.findViewById<View>(R.id.key_left_lang).setOnClickListener { v ->
            performKeyFeedback(v, false)
            commitComposingTopIfNeeded()
            switchMode(KeyboardMode.ABC)
        }

        // Center bottom Space key
        keySpace?.setOnClickListener { v ->
            performKeyFeedback(v, false)
            onZhuyinSpaceTapped()
        }

        // Right function column: ⌫ / 重輸(復原) / 不限 / ↵
        attachRepeatableBackspace(root.findViewById(R.id.key_backspace))

        keyRetype?.setOnClickListener { v ->
            performKeyFeedback(v, false)
            onRetypeOrUndoTapped()
        }

        keyAnyTone?.setOnClickListener { v ->
            performKeyFeedback(v, false)
            onAnyToneTapped()
        }

        val zhuyinEnter = root.findViewById<TextView>(R.id.key_enter)
        enterButtons.add(zhuyinEnter)
        zhuyinEnter.setOnClickListener { v ->
            performKeyFeedback(v, false)
            onEnterKeyTapped()
        }
    }

    /**
     * Dynamically binds all 11 center keypad slots to the active [ZhuyinLayoutPreset].
     * For 10-group presets (Samsung / Traditional), slot 10 turns into an emoji shortcut key.
     */
    private fun bindMainGridSlots(preset: ZhuyinLayoutPreset) {
        val ctx = themedContext ?: return
        for (slotIdx in mainSlotButtons.indices) {
            val btn = mainSlotButtons[slotIdx]
            val slotSpec = preset.gridSlots.getOrNull(slotIdx)
            if (slotSpec != null) {
                btn.text = slotSpec.symbols
                btn.setBackgroundResource(R.drawable.bg_key_primary)
                btn.setTextColor(ContextCompat.getColor(ctx, R.color.kb_key_text))
                btn.setTextSize(
                    TypedValue.COMPLEX_UNIT_SP,
                    if (slotSpec.symbols.length >= 4) 15.5f else 17f
                )
                btn.setOnClickListener(null)
                attachFlickAndLongPressKey(btn, slotSpec.keyCode, preset)
            } else {
                btn.text = "☺"
                btn.setBackgroundResource(R.drawable.bg_key_function)
                btn.setTextColor(ContextCompat.getColor(ctx, R.color.kb_func_text))
                btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
                btn.setOnTouchListener(null)
                btn.setOnClickListener { v ->
                    performKeyFeedback(v, false)
                    toggleEmojiStrip()
                }
            }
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

        keyView.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    resetAllKeyInteractions()
                    activePressedKeyView = v
                    v.isPressed = true
                    downX = event.x
                    downY = event.y
                    flickTriggered = false
                    flickSymbol = null
                    longPressTriggered = false

                    val runnable = Runnable {
                        activeLongPressRunnable = null
                        longPressTriggered = true
                        clearPressedView(v)
                        dismissFlickPreviewPopup()
                        performKeyFeedback(v, isLongPress = true)
                        showSymbolPickerPopup(v, keyCode, preset)
                    }
                    activeLongPressRunnable = runnable
                    mainHandler.postDelayed(runnable, LONG_PRESS_DELAY_MS)
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    if (longPressTriggered) return@setOnTouchListener true
                    val dx = event.x - downX
                    val dy = event.y - downY
                    val distance = hypot(dx.toDouble(), dy.toDouble()).toFloat()

                    if (distance >= flickThresholdPx) {
                        cancelActiveLongPress()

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

                MotionEvent.ACTION_UP -> {
                    cancelActiveLongPress()
                    clearPressedView(v)
                    dismissFlickPreviewPopup()

                    if (!longPressTriggered) {
                        val chosen = flickSymbol
                        if (flickTriggered && chosen != null) {
                            performKeyFeedback(v, isLongPress = false)
                            onExactSymbolChosen(chosen)
                        } else {
                            performKeyFeedback(v, isLongPress = false)
                            onKeyCodeTapped(keyCode)
                            v.performClick()
                        }
                    }
                    flickTriggered = false
                    flickSymbol = null
                    longPressTriggered = false
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    cancelActiveLongPress()
                    clearPressedView(v)
                    dismissFlickPreviewPopup()
                    flickTriggered = false
                    flickSymbol = null
                    longPressTriggered = false
                    true
                }

                else -> false
            }
        }
    }

    private fun cancelActiveLongPress() {
        activeLongPressRunnable?.let { mainHandler.removeCallbacks(it) }
        activeLongPressRunnable = null
    }

    private fun clearPressedView(view: View? = activePressedKeyView) {
        view?.let {
            it.isPressed = false
            it.jumpDrawablesToCurrentState()
        }
        if (view == null || view == activePressedKeyView) {
            activePressedKeyView = null
        }
    }

    private fun resetAllKeyInteractions() {
        cancelActiveLongPress()
        clearPressedView()
        stopContinuousDelete()
        dismissAllPopups()
    }

    private fun showFlickPreviewPopup(anchor: View, symbol: Char) {
        if (!anchor.isAttachedToWindow) return
        val ctx = themedContext ?: this
        val existing = flickPreviewPopup
        if (existing != null && existing.isShowing) {
            (existing.contentView as? TextView)?.text = symbol.toString()
            return
        }
        dismissFlickPreviewPopup()

        val bubble = TextView(ctx).apply {
            text = symbol.toString()
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            setTextColor(ContextCompat.getColor(ctx, R.color.kb_accent_text))
            setBackgroundResource(R.drawable.bg_key_accent)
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
        runCatching { flickPreviewPopup?.dismiss() }
        flickPreviewPopup = null
    }

    private fun dismissAllPopups() {
        dismissSymbolPopup()
        dismissFlickPreviewPopup()
    }

    private fun buildSymbolsPanel(ctx: Context) {
        val panel = panelSymbols ?: return
        val existingSymEnter = panel.findViewWithTag<TextView>(TAG_ENTER_KEY)
        if (existingSymEnter != null) {
            enterButtons.remove(existingSymEnter)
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

        for (symbols in topRows) {
            val row = createHorizontalRow(ctx)
            symbols.forEachIndexed { index, sym ->
                val btn = createFlatKeyView(
                    ctx = ctx,
                    text = sym,
                    weight = 1f,
                    isFunction = false,
                    isAccent = false,
                    marginEndDp = if (index < symbols.lastIndex) 4 else 0
                )
                btn.setOnClickListener { v ->
                    performKeyFeedback(v, false)
                    cancelAiState()
                    currentInputConnection?.commitText(sym, 1)
                }
                row.addView(btn)
            }
            symbolRows.add(row)
            panel.addView(row)
        }

        val row4 = createHorizontalRow(ctx)
        val pageToggleLabel = if (symbolPageIndex == 0) "1/2" else "2/2"
        val btnPage = createFlatKeyView(ctx, pageToggleLabel, 1.3f, true, false, 4)
        btnPage.setOnClickListener { v ->
            performKeyFeedback(v, false)
            symbolPageIndex = if (symbolPageIndex == 0) 1 else 0
            buildSymbolsPanel(ctx)
            applyKeyboardHeight()
            updateEnterKeyLabels()
        }
        row4.addView(btnPage)

        for (sym in row4Mid) {
            val btn = createFlatKeyView(ctx, sym, 1f, false, false, 4)
            btn.setOnClickListener { v ->
                performKeyFeedback(v, false)
                cancelAiState()
                currentInputConnection?.commitText(sym, 1)
            }
            row4.addView(btn)
        }

        val btnBack = createFlatKeyView(ctx, "⌫", 1.3f, true, false, 0)
        btnBack.contentDescription = getString(R.string.cd_backspace)
        attachRepeatableBackspace(btnBack)
        row4.addView(btnBack)
        symbolRows.add(row4)
        panel.addView(row4)

        val bottomRow = createHorizontalRow(ctx, marginBottomDp = 0)
        val btnZhuyin = createFlatKeyView(ctx, getString(R.string.key_mode_zhuyin), 1.3f, true, false, 5)
        btnZhuyin.setOnClickListener { v ->
            performKeyFeedback(v, false)
            switchMode(KeyboardMode.ZHUYIN)
        }
        val btnAbc = createFlatKeyView(ctx, getString(R.string.key_mode_abc), 1.1f, true, false, 5)
        btnAbc.setOnClickListener { v ->
            performKeyFeedback(v, false)
            switchMode(KeyboardMode.ABC)
        }
        val btnSpace = createFlatKeyView(ctx, getString(R.string.key_space), 2.5f, false, false, 5)
        btnSpace.setOnClickListener { v ->
            performKeyFeedback(v, false)
            currentInputConnection?.commitText(" ", 1)
        }
        val btnEnter = createFlatKeyView(
            ctx,
            currentActionLabel.ifEmpty { getString(R.string.action_newline) },
            1.4f,
            false,
            true,
            0
        ).apply {
            tag = TAG_ENTER_KEY
            setOnClickListener { v ->
                performKeyFeedback(v, false)
                onEnterKeyTapped()
            }
        }
        enterButtons.add(btnEnter)

        bottomRow.addView(btnZhuyin)
        bottomRow.addView(btnAbc)
        bottomRow.addView(btnSpace)
        bottomRow.addView(btnEnter)
        symbolRows.add(bottomRow)
        panel.addView(bottomRow)
    }

    private fun buildAbcPanel(ctx: Context) {
        val panel = panelAbc ?: return
        val existingAbcEnter = panel.findViewWithTag<TextView>(TAG_ENTER_KEY)
        if (existingAbcEnter != null) {
            enterButtons.remove(existingAbcEnter)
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
        val shiftBtn = createFlatKeyView(ctx, "⇧", 1.45f, true, false, 4)
        shiftBtn.contentDescription = getString(R.string.cd_shift)
        shiftBtn.setOnClickListener { v ->
            performKeyFeedback(v, false)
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

        val backBtn = createFlatKeyView(ctx, "⌫", 1.45f, true, false, 0)
        backBtn.contentDescription = getString(R.string.cd_backspace)
        attachRepeatableBackspace(backBtn)
        row3.addView(backBtn)

        abcRows.add(row3)
        panel.addView(row3)

        val row4 = createHorizontalRow(ctx, marginBottomDp = 0)
        val btnZhuyin = createFlatKeyView(ctx, getString(R.string.key_mode_zhuyin), 1.3f, true, false, 5)
        btnZhuyin.setOnClickListener { v ->
            performKeyFeedback(v, false)
            switchMode(KeyboardMode.ZHUYIN)
        }
        val btnNum = createFlatKeyView(ctx, getString(R.string.key_mode_num), 1.0f, true, false, 5)
        btnNum.setOnClickListener { v ->
            performKeyFeedback(v, false)
            switchMode(KeyboardMode.SYMBOLS)
        }
        val btnComma = createFlatKeyView(ctx, ",", 0.75f, false, false, 5)
        btnComma.setOnClickListener { v ->
            performKeyFeedback(v, false)
            currentInputConnection?.commitText(",", 1)
        }
        val btnSpace = createFlatKeyView(ctx, getString(R.string.key_space), 2.3f, false, false, 5)
        btnSpace.setOnClickListener { v ->
            performKeyFeedback(v, false)
            currentInputConnection?.commitText(" ", 1)
        }
        val btnDot = createFlatKeyView(ctx, ".", 0.75f, false, false, 5)
        btnDot.setOnClickListener { v ->
            performKeyFeedback(v, false)
            currentInputConnection?.commitText(".", 1)
        }
        val btnEnter = createFlatKeyView(
            ctx,
            currentActionLabel.ifEmpty { getString(R.string.action_newline) },
            1.35f,
            false,
            true,
            0
        ).apply {
            tag = TAG_ENTER_KEY
            setOnClickListener { v ->
                performKeyFeedback(v, false)
                onEnterKeyTapped()
            }
        }
        enterButtons.add(btnEnter)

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
        val btn = createFlatKeyView(ctx, lowerLetter, 1f, false, false, marginEndDp)
        btn.tag = lowerLetter
        btn.setOnClickListener { v ->
            performKeyFeedback(v, false)
            cancelAiState()
            val base = v.tag as String
            val out = if (shiftState == ShiftState.OFF) base else base.uppercase()
            currentInputConnection?.commitText(out, 1)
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
        abcShiftButton?.let { shiftBtn ->
            shiftBtn.text = if (shiftState == ShiftState.CAPS_LOCK) "⇪" else "⇧"
            shiftBtn.isSelected = shiftState != ShiftState.OFF
            val ctx = themedContext ?: this
            shiftBtn.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    if (shiftBtn.isSelected) R.color.kb_accent_text else R.color.kb_func_text
                )
            )
        }
    }

    private fun createHorizontalRow(ctx: Context, marginBottomDp: Int = 5): LinearLayout {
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

    private fun createFlatKeyView(
        ctx: Context,
        text: String,
        weight: Float,
        isFunction: Boolean,
        isAccent: Boolean,
        marginEndDp: Int
    ): TextView {
        return TextView(ctx).apply {
            this.text = text
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            includeFontPadding = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (text.length > 1) 14f else 17f)
            setBackgroundResource(
                when {
                    isAccent -> R.drawable.bg_key_accent
                    isFunction -> R.drawable.bg_key_function
                    else -> R.drawable.bg_key_primary
                }
            )
            setTextColor(
                ContextCompat.getColor(
                    ctx,
                    when {
                        isAccent -> R.color.kb_accent_text
                        isFunction -> R.color.kb_func_text
                        else -> R.color.kb_key_text
                    }
                )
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

    private fun applyKeyboardHeight() {
        val mode = prefs.keyboardHeightMode
        val rowPx = dp(mode.keyHeightDp)
        val totalZhuyinHeight = rowPx * 4 + dp(5) * 3 + dp(6)
        panelZhuyin?.let { panel ->
            panel.layoutParams = panel.layoutParams.apply { height = totalZhuyinHeight }
        }
        val symHeight = dp((mode.keyHeightDp * 0.86f).toInt())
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
        currentMode = mode
        resetAllKeyInteractions()
        panelZhuyin?.visibility = if (mode == KeyboardMode.ZHUYIN) View.VISIBLE else View.GONE
        panelSymbols?.visibility = if (mode == KeyboardMode.SYMBOLS) View.VISIBLE else View.GONE
        panelAbc?.visibility = if (mode == KeyboardMode.ABC) View.VISIBLE else View.GONE
        applyFiveToneBarVisibility()
        renderCandidateAndReadingViews()
    }

    private fun onKeyCodeTapped(keyCode: Char) {
        if (inputTokens.size >= MAX_COMPOSING_TOKENS) return
        cancelAiState()
        lastClearedTokens = emptyList()
        inputTokens.add(InputToken.Digit(keyCode))
        lockedReading = null
        refreshCandidatesAndComposing()
    }

    private fun onExactSymbolChosen(symbol: Char) {
        if (inputTokens.size >= MAX_COMPOSING_TOKENS) return
        cancelAiState()
        lastClearedTokens = emptyList()
        inputTokens.add(InputToken.ExactSymbol(symbol))
        lockedReading = null
        refreshCandidatesAndComposing()
    }

    private fun onToneKeyTapped(tone: ZhuyinTone) {
        cancelAiState()
        if (inputTokens.isEmpty()) {
            if (tone == ZhuyinTone.FIRST) {
                currentInputConnection?.commitText(" ", 1)
            } else {
                tone.mark?.let { currentInputConnection?.commitText(it.toString(), 1) }
            }
            return
        }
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
        refreshCandidatesAndComposing()
    }

    private fun onRetypeOrUndoTapped() {
        cancelAiState()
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
            refreshCandidatesAndComposing()
        }
    }

    private fun onAnyToneTapped() {
        cancelAiState()
        if (inputTokens.isEmpty()) return
        val last = inputTokens.last()
        when {
            last is InputToken.ToneAnchor -> {
                if (!prefs.autoSegment) {
                    inputTokens[inputTokens.lastIndex] = InputToken.SyllableBreak
                } else {
                    inputTokens.removeAt(inputTokens.lastIndex)
                }
                lockedReading = null
                refreshCandidatesAndComposing()
            }

            lockedReading != null -> {
                lockedReading = null
                refreshCandidatesAndComposing()
            }

            !prefs.autoSegment && last !is InputToken.SyllableBreak -> {
                inputTokens.add(InputToken.SyllableBreak)
                lockedReading = null
                refreshCandidatesAndComposing()
            }
        }
    }

    private fun onZhuyinSpaceTapped() {
        cancelAiState()
        if (inputTokens.isEmpty()) {
            currentInputConnection?.commitText(" ", 1)
            return
        }

        val last = inputTokens.lastOrNull()
        val lastIsDelimiter = last is InputToken.ToneAnchor || last is InputToken.SyllableBreak
        if (!prefs.autoSegment && !lastIsDelimiter) {
            if (lastQueryResult.hasFirstToneMatches) {
                inputTokens.add(InputToken.ToneAnchor(ZhuyinTone.FIRST))
            } else {
                inputTokens.add(InputToken.SyllableBreak)
            }
            refreshCandidatesAndComposing()
            return
        }

        if (!prefs.showFiveToneBar && !lastIsDelimiter && lockedReading == null) {
            val hasMultipleTones = lastQueryResult.candidates.any { it.entry.lastTone != ZhuyinTone.FIRST }
            if (lastQueryResult.hasFirstToneMatches && hasMultipleTones) {
                inputTokens.add(InputToken.ToneAnchor(ZhuyinTone.FIRST))
                refreshCandidatesAndComposing()
                return
            }
        }

        commitComposingTopIfNeeded()
    }

    private fun onEnterKeyTapped() {
        cancelAiState()
        if (inputTokens.isNotEmpty()) {
            commitComposingTopIfNeeded()
            return
        }
        lastCommittedWord = null
        lastClearedTokens = emptyList()
        updateRetypeButtonLabel()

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
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    resetAllKeyInteractions()
                    activePressedKeyView = v
                    v.isPressed = true
                    performKeyFeedback(v, false)
                    handleBackspaceStep()
                    startContinuousDelete(v)
                    true
                }

                MotionEvent.ACTION_UP -> {
                    clearPressedView(v)
                    stopContinuousDelete()
                    v.performClick()
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    clearPressedView(v)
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
                performKeyFeedback(anchor, false)
                handleBackspaceStep()
                mainHandler.postDelayed(this, REPEAT_DELETE_INTERVAL_MS)
            }
        }
        repeatDeleteRunnable = runnable
        mainHandler.postDelayed(runnable, REPEAT_DELETE_INITIAL_DELAY_MS)
    }

    private fun stopContinuousDelete() {
        repeatDeleteRunnable?.let { mainHandler.removeCallbacks(it) }
        repeatDeleteRunnable = null
    }

    private fun handleBackspaceStep() {
        cancelAiState()
        if (inputTokens.isNotEmpty()) {
            lastClearedTokens = emptyList()
            inputTokens.removeAt(inputTokens.lastIndex)
            lockedReading = null
            if (inputTokens.isEmpty()) {
                clearComposingState(updateConnection = true)
            } else {
                refreshCandidatesAndComposing()
            }
            return
        }
        lastCommittedWord = null
        lastClearedTokens = emptyList()
        updateRetypeButtonLabel()
        val ic = currentInputConnection ?: return
        val selected = ic.getSelectedText(0)
        if (!selected.isNullOrEmpty()) {
            ic.commitText("", 1)
        } else {
            ic.deleteSurroundingText(1, 0)
        }
    }

    private fun showSymbolPickerPopup(anchor: View, keyCode: Char, preset: ZhuyinLayoutPreset) {
        if (!anchor.isAttachedToWindow) return
        val symbols = preset.keyToSymbols[keyCode] ?: return
        val ctx = themedContext ?: this
        dismissSymbolPopup()

        val popupRoot = LayoutInflater.from(ctx).inflate(R.layout.popup_symbol_picker, null) as LinearLayout
        for (symbol in symbols) {
            val btn = TextView(ctx).apply {
                text = symbol.toString()
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                setBackgroundResource(R.drawable.bg_key_primary)
                setTextColor(ContextCompat.getColor(ctx, R.color.kb_key_text))
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                    marginStart = dp(3)
                    marginEnd = dp(3)
                }
                setOnClickListener { v ->
                    performKeyFeedback(v, false)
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

    private fun dismissSymbolPopup() {
        runCatching { symbolPopup?.dismiss() }
        symbolPopup = null
    }

    private fun refreshCandidatesAndComposing() {
        if (inputTokens.isEmpty()) {
            clearComposingState(updateConnection = true)
            return
        }

        val prevContext = if (isPasswordMode) null else lastCommittedWord
        val result = engine.query(
            tokens = inputTokens,
            toneFilter = ZhuyinTone.ANY,
            lockedReading = lockedReading,
            maxResults = 80,
            previousCommittedWord = prevContext,
            autoSegment = prefs.autoSegment
        )
        if (lockedReading != null && lockedReading !in result.readings) {
            lockedReading = null
        }
        lastQueryResult = result

        val composingPreview = when {
            lockedReading != null -> lockedReading!!
            result.readings.isNotEmpty() -> result.readings.first()
            else -> buildRawTokenDisplay()
        }
        currentInputConnection?.setComposingText(composingPreview, 1)

        updateToneVisuals()
        updateRetypeButtonLabel()
        renderCandidateAndReadingViews()
    }

    private fun commitCandidate(candidate: Candidate) {
        currentInputConnection?.commitText(candidate.entry.word, 1)
        if (!isPasswordMode) {
            engine.recordCandidateSelection(candidate, lastCommittedWord)
            lastCommittedWord = candidate.segments.lastOrNull()?.word ?: candidate.entry.word
        }
        lastClearedTokens = emptyList()
        val remaining = ZhuyinEngine.consumeCandidateTokens(inputTokens, candidate)
        if (remaining.isEmpty()) {
            clearComposingState(updateConnection = false)
        } else {
            inputTokens.clear()
            inputTokens.addAll(remaining)
            lockedReading = null
            refreshCandidatesAndComposing()
        }
    }

    private fun commitComposingTopIfNeeded() {
        if (inputTokens.isEmpty()) return
        val top = lastQueryResult.candidates.firstOrNull()
        if (top != null) {
            commitCandidate(top)
        } else {
            currentInputConnection?.commitText(buildRawTokenDisplay(), 1)
            clearComposingState(updateConnection = false)
        }
    }

    private fun clearComposingState(updateConnection: Boolean) {
        inputTokens.clear()
        lockedReading = null
        lastQueryResult = QueryResult(emptyList(), emptyList(), false)
        if (updateConnection) {
            currentInputConnection?.setComposingText("", 1)
            currentInputConnection?.finishComposingText()
        }
        updateToneVisuals()
        updateRetypeButtonLabel()
        renderCandidateAndReadingViews()
    }

    private fun buildRawTokenDisplay(): String {
        val sb = StringBuilder(inputTokens.size)
        for (token in inputTokens) {
            sb.append(token.displayText)
        }
        return sb.toString()
    }

    private fun trailingToneAnchor(): ZhuyinTone {
        val last = inputTokens.lastOrNull()
        return if (last is InputToken.ToneAnchor) last.tone else ZhuyinTone.ANY
    }

    private fun updateToneVisuals() {
        val ctx = themedContext ?: this
        val trailingTone = trailingToneAnchor()
        val toneButtons = listOf(
            btnTone1 to ZhuyinTone.FIRST,
            btnTone2 to ZhuyinTone.SECOND,
            btnTone3 to ZhuyinTone.THIRD,
            btnTone4 to ZhuyinTone.FOURTH,
            btnTone5 to ZhuyinTone.NEUTRAL
        )
        for ((btn, tone) in toneButtons) {
            if (btn == null) continue
            val selected = inputTokens.isNotEmpty() && trailingTone == tone
            btn.isSelected = selected
            btn.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    if (selected) R.color.kb_accent_text else R.color.kb_tone_text
                )
            )
        }
    }

    private fun updateRetypeButtonLabel() {
        keyRetype?.text = if (inputTokens.isEmpty() && lastClearedTokens.isNotEmpty()) {
            getString(R.string.key_undo_clear)
        } else {
            getString(R.string.key_retype)
        }
    }

    private fun renderCandidateAndReadingViews() {
        val ctx = themedContext ?: return
        val candidatesBox = containerCandidates ?: return
        val readingsBox = containerLeftReadings ?: return

        candidatesBox.removeAllViews()
        readingsBox.removeAllViews()

        val isComposing = inputTokens.isNotEmpty() && currentMode == KeyboardMode.ZHUYIN
        leftFuncColumn?.visibility = if (isComposing) View.GONE else View.VISIBLE
        leftReadingScroll?.visibility = if (isComposing) View.VISIBLE else View.GONE

        // Priority 1: On-demand AI state/preview inside the single candidate bar
        if (aiUiState !is AiUiState.Idle && inputTokens.isEmpty()) {
            renderAiStatusInCandidateBar(ctx, candidatesBox)
            scrollCandidates?.scrollTo(0, 0)
            return
        }

        // Idle: show clean borderless common punctuations separated by thin | dividers
        if (inputTokens.isEmpty()) {
            ZhuyinLayout.QUICK_PUNCTUATIONS.forEachIndexed { idx, punct ->
                if (idx > 0) candidatesBox.addView(createCandidateDivider(ctx))
                val item = createBorderlessCandidateItem(ctx, punct)
                item.setOnClickListener { v ->
                    performKeyFeedback(v, false)
                    lastCommittedWord = null
                    currentInputConnection?.commitText(punct, 1)
                }
                candidatesBox.addView(item)
            }
            scrollCandidates?.scrollTo(0, 0)
            return
        }

        // Composing: populate Left Vertical Scrollable Reading Filter Column
        for (reading in lastQueryResult.readings) {
            val isLocked = reading == lockedReading
            val readingItem = TextView(ctx).apply {
                text = reading
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                maxLines = 1
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (reading.length > 4) 11.5f else 13.5f)
                setTextColor(
                    ContextCompat.getColor(
                        ctx,
                        if (isLocked) R.color.kb_chip_selected_text else R.color.kb_func_text
                    )
                )
                setBackgroundResource(
                    if (isLocked) R.drawable.bg_key_accent else android.R.color.transparent
                )
                setPadding(dp(4), dp(8), dp(4), dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginStart = dp(2)
                    marginEnd = dp(2)
                    topMargin = dp(1)
                    bottomMargin = dp(1)
                }
                setOnClickListener { v ->
                    performKeyFeedback(v, false)
                    lockedReading = if (lockedReading == reading) null else reading
                    refreshCandidatesAndComposing()
                }
            }
            readingsBox.addView(readingItem)

            val sep = View(ctx).apply {
                setBackgroundColor(ContextCompat.getColor(ctx, R.color.kb_divider))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(1)
                ).apply {
                    marginStart = dp(6)
                    marginEnd = dp(6)
                }
            }
            readingsBox.addView(sep)
        }
        leftReadingScroll?.scrollTo(0, 0)

        // Composing: populate top clean borderless candidates separated by thin | dividers
        if (lastQueryResult.candidates.isEmpty()) {
            val emptyHint = TextView(ctx).apply {
                text = "無符合候選（可點「不限」或「重輸」）"
                gravity = Gravity.CENTER_VERTICAL
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTextColor(ContextCompat.getColor(ctx, R.color.kb_key_subtext))
                setPadding(dp(10), 0, dp(10), 0)
            }
            candidatesBox.addView(emptyHint)
        } else {
            lastQueryResult.candidates.forEachIndexed { idx, candidate ->
                if (idx > 0) candidatesBox.addView(createCandidateDivider(ctx))
                val item = createBorderlessCandidateItem(ctx, candidate.entry.word)
                item.setOnClickListener { v ->
                    performKeyFeedback(v, false)
                    commitCandidate(candidate)
                }
                candidatesBox.addView(item)
            }
        }
        scrollCandidates?.scrollTo(0, 0)
    }

    private fun createBorderlessCandidateItem(ctx: Context, label: String): TextView {
        val outValue = TypedValue()
        ctx.theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)
        return TextView(ctx).apply {
            text = label
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            maxLines = 1
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTextColor(ContextCompat.getColor(ctx, R.color.kb_key_text))
            setBackgroundResource(outValue.resourceId)
            setPadding(dp(13), 0, dp(13), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
    }

    private fun createCandidateDivider(ctx: Context): View {
        return View(ctx).apply {
            setBackgroundColor(ContextCompat.getColor(ctx, R.color.kb_divider))
            layoutParams = LinearLayout.LayoutParams(dp(1), dp(18)).apply {
                gravity = Gravity.CENTER_VERTICAL
            }
        }
    }

    private fun renderAiStatusInCandidateBar(ctx: Context, candidatesBox: LinearLayout) {
        when (val state = aiUiState) {
            is AiUiState.Loading -> {
                candidatesBox.addView(
                    createActionBannerChip(ctx, getString(R.string.ai_loading_prompt, state.actionLabel), false)
                )
            }

            is AiUiState.MissingApiKey -> {
                val promptChip = createActionBannerChip(ctx, state.message, true)
                promptChip.setOnClickListener { v ->
                    performKeyFeedback(v, false)
                    openSettingsActivity()
                }
                candidatesBox.addView(promptChip)
            }

            is AiUiState.Error -> {
                val errChip = createActionBannerChip(ctx, state.message, false)
                errChip.setOnClickListener { v ->
                    performKeyFeedback(v, false)
                    aiUiState = AiUiState.Idle
                    renderCandidateAndReadingViews()
                }
                candidatesBox.addView(errChip)
            }

            is AiUiState.Preview -> {
                val applyChip = createActionBannerChip(ctx, "✓ ${state.resultText}", true)
                applyChip.setOnClickListener { v ->
                    performKeyFeedback(v, false)
                    applyAiPreview(state)
                }
                candidatesBox.addView(applyChip)
            }

            AiUiState.Idle -> Unit
        }

        val dismissChip = createActionBannerChip(ctx, "✕", false)
        dismissChip.setOnClickListener { v ->
            performKeyFeedback(v, false)
            cancelAiState()
            renderCandidateAndReadingViews()
        }
        candidatesBox.addView(dismissChip)
    }

    private fun createActionBannerChip(ctx: Context, text: String, isPrimary: Boolean): TextView {
        return TextView(ctx).apply {
            this.text = text
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            maxLines = 1
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(
                ContextCompat.getColor(
                    ctx,
                    if (isPrimary) R.color.kb_accent_text else R.color.kb_key_text
                )
            )
            setBackgroundResource(
                if (isPrimary) R.drawable.bg_key_accent else R.drawable.bg_chip_candidate
            )
            setPadding(dp(12), dp(4), dp(12), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(32)
            ).apply {
                marginEnd = dp(6)
            }
        }
    }

    private fun performKeyFeedback(view: View?, isLongPress: Boolean) {
        if (!prefs.hapticEnabled) return
        view?.performHapticFeedback(
            if (isLongPress) HapticFeedbackConstants.LONG_PRESS else HapticFeedbackConstants.KEYBOARD_TAP
        )
        runCatching {
            val durationMs = if (isLongPress) 24L else 12L
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(VibratorManager::class.java)
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (vibrator?.hasVibrator() == true) {
                vibrator.vibrate(
                    VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE)
                )
            }
        }
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    companion object {
        private const val DICTIONARY_ASSET_NAME = "zhuyin_dict.tsv"
        private const val TAG_ENTER_KEY = "enter_action_key"
        private const val BASE_BOTTOM_PADDING_DP = 6
        private const val FLICK_THRESHOLD_DP = 26
        private const val LONG_PRESS_DELAY_MS = 380L
        private const val MAX_COMPOSING_TOKENS = 40
        private const val AI_CONTEXT_CHAR_LIMIT = 200
        private const val REPEAT_DELETE_INITIAL_DELAY_MS = 420L
        private const val REPEAT_DELETE_INTERVAL_MS = 70L

        private val QUICK_EMOJIS = listOf(
            "😀", "😂", "😊", "😍", "🥰", "🤔", "😅", "👍",
            "❤️", "🎉", "🔥", "🙏", "😭", "🤣", "😎", "✨"
        )
    }
}
