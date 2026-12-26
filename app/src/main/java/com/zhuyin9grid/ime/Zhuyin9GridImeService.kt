package com.zhuyin9grid.ime

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Typeface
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
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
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
    private var activePalette: KeyboardThemePalette? = null
    private var rootView: View? = null

    private var barComposingStrip: HorizontalScrollView? = null
    private var containerComposingReadings: LinearLayout? = null
    private var barTopIdle: View? = null
    private var barTopComposing: View? = null
    private var containerIdlePuncts: LinearLayout? = null
    private var btnAiToggle: ImageView? = null
    private var btnOpenSettings: ImageView? = null
    private var btnHideKeyboard: ImageView? = null
    private var btnExpandCandidates: ImageView? = null
    private var barAiActions: View? = null
    private val aiActionButtons = mutableListOf<TextView>()

    private var scrollCandidates: HorizontalScrollView? = null
    private var containerCandidates: LinearLayout? = null
    private var panelExpandedCandidates: ScrollView? = null
    private var containerExpandedCandidates: LinearLayout? = null

    private var panelZhuyin: LinearLayout? = null
    private var panelSymbols: LinearLayout? = null
    private var panelAbc: LinearLayout? = null
    private val zhuyinRows = mutableListOf<View>()

    private var keyLeft0: TextView? = null
    private var keyLeft1: TextView? = null
    private var keyLeft2: TextView? = null
    private var keyBackspace: ImageView? = null
    private var keyRight2: View? = null
    private var iconRight2: ImageView? = null
    private var textRight2: TextView? = null
    private var keyRight3: TextView? = null
    private var keyMode123: TextView? = null
    private var keyModeAbc: ImageView? = null
    private var keySpace: TextView? = null
    private var keyEnter: ImageView? = null

    private val mainSlotButtons = mutableListOf<TextView>()
    private val enterIconButtons = mutableListOf<ImageView>()
    private val symbolRows = mutableListOf<View>()
    private val abcRows = mutableListOf<View>()
    private val abcLetterButtons = mutableListOf<TextView>()
    private var abcShiftButton: TextView? = null

    private var symbolPopup: PopupWindow? = null
    private var flickPreviewPopup: PopupWindow? = null
    private var activeLongPressRunnable: Runnable? = null
    private var activePressedKeyView: View? = null

    private var activeLayoutPreset: ZhuyinLayoutPreset = ZhuyinLayoutPreset.DEFAULT
    private var activeThemePreset: KeyboardThemePreset = KeyboardThemePreset.DEFAULT
    private var activeKeyCapStyle: KeyCapStyle = KeyCapStyle.DEFAULT
    private var currentMode: KeyboardMode = KeyboardMode.ZHUYIN
    private var symbolPageIndex: Int = 0
    private var shiftState: ShiftState = ShiftState.OFF
    private var lastNightModeMask: Int = Configuration.UI_MODE_NIGHT_UNDEFINED
    private var systemNavBarBottomInsetPx: Int = 0

    private var isPasswordMode: Boolean = false
    private var currentActionId: Int = EditorInfo.IME_ACTION_NONE
    private var lastCommittedWord: String? = null

    private var isAiBarExpanded: Boolean = false
    private var isCandidatesExpanded: Boolean = false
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

                ImePreferences.KEY_THEME_PRESET -> {
                    mainHandler.post {
                        applyThemeLive(prefs.themePreset)
                    }
                }

                ImePreferences.KEY_KEYCAP_STYLE -> {
                    mainHandler.post {
                        activeKeyCapStyle = prefs.keyCapStyle
                        bindMainGridSlots(activeLayoutPreset)
                        rootView?.requestLayout()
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
        activeThemePreset = prefs.themePreset
        activeKeyCapStyle = prefs.keyCapStyle
        prefs.registerOnPreferenceChangeListener(preferenceChangeListener)
        engine = ZhuyinEngine(prefs.createUserFrequencyStore(), initialLayout = activeLayoutPreset)
        lastNightModeMask = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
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

    private fun applyThemeLive(newPreset: KeyboardThemePreset) {
        activeThemePreset = newPreset
        val ctx = themedContext ?: this
        activePalette = KeyboardThemePalette.resolve(ctx, newPreset)
        configureImeWindow()
        applyThemeToAllViews(ctx)
        buildSymbolsPanel(ctx)
        buildAbcPanel(ctx)
        applyKeyboardHeight()
        updateEnterKeyIcons()
        updateDynamicSideKeys()
        renderTopBarsAndCandidates()
        rootView?.invalidate()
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
        activeLayoutPreset = prefs.layoutPreset
        activeThemePreset = prefs.themePreset
        activeKeyCapStyle = prefs.keyCapStyle
        activePalette = KeyboardThemePalette.resolve(ctx, activeThemePreset)

        val view = LayoutInflater.from(ctx).inflate(R.layout.keyboard_view, null)
        rootView = view

        enterIconButtons.clear()
        bindViews(view)
        configureImeWindow()
        setupBottomInsetsGuard(view)
        setupToolbarControls()
        setupZhuyinControls()
        applyThemeToAllViews(ctx)
        bindMainGridSlots(activeLayoutPreset)
        buildSymbolsPanel(ctx)
        buildAbcPanel(ctx)
        applyKeyboardHeight()
        applyBottomInsetPadding()
        updateEnterKeyIcons()
        updateDynamicSideKeys()
        switchMode(currentMode)
        renderTopBarsAndCandidates()
        return view
    }

    override fun onWindowShown() {
        super.onWindowShown()
        val desiredTheme = prefs.themePreset
        val desiredKeyStyle = prefs.keyCapStyle
        if (desiredTheme != activeThemePreset) {
            applyThemeLive(desiredTheme)
        } else {
            configureImeWindow()
        }
        if (desiredKeyStyle != activeKeyCapStyle) {
            activeKeyCapStyle = desiredKeyStyle
            bindMainGridSlots(activeLayoutPreset)
        }
        applyLayoutPresetLive(prefs.layoutPreset)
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
     * Keeps Xiaomi HyperOS / Android 15 bottom system bar (collapse ⌄, gesture pill, globe 🌐)
     * cleanly separated below the keyboard and color-matched to the active keyboard theme.
     */
    private fun configureImeWindow() {
        val win = window?.window ?: return
        val ctx = themedContext ?: this
        val palette = activePalette ?: KeyboardThemePalette.resolve(ctx, activeThemePreset)
        WindowCompat.setDecorFitsSystemWindows(win, true)
        @Suppress("DEPRECATION")
        win.navigationBarColor = palette.keyboardBg
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            win.isNavigationBarContrastEnforced = false
        }
        WindowCompat.getInsetsController(win, win.decorView).isAppearanceLightNavigationBars = palette.isLight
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
        isCandidatesExpanded = false
        lastCommittedWord = null
        lastClearedTokens = emptyList()

        val desiredTheme = prefs.themePreset
        val desiredKeyStyle = prefs.keyCapStyle
        if (desiredTheme != activeThemePreset) {
            applyThemeLive(desiredTheme)
        } else {
            configureImeWindow()
        }
        if (desiredKeyStyle != activeKeyCapStyle) {
            activeKeyCapStyle = desiredKeyStyle
            bindMainGridSlots(activeLayoutPreset)
        }
        applyLayoutPresetLive(prefs.layoutPreset)
        applyKeyboardHeight()
        applyBottomInsetPadding()
        clearComposingState(updateConnection = false)
        adaptToEditorInfo(info)
        renderTopBarsAndCandidates()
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
        val (iconRes, cdRes) = when (currentActionId) {
            EditorInfo.IME_ACTION_SEARCH -> R.drawable.ic_search to R.string.action_search
            EditorInfo.IME_ACTION_SEND -> R.drawable.ic_send to R.string.action_send
            EditorInfo.IME_ACTION_GO -> R.drawable.ic_arrow_forward to R.string.action_go
            EditorInfo.IME_ACTION_NEXT -> R.drawable.ic_arrow_forward to R.string.action_next
            EditorInfo.IME_ACTION_DONE -> R.drawable.ic_done to R.string.action_done
            else -> R.drawable.ic_enter to R.string.cd_action_enter
        }
        val cd = getString(cdRes)
        val palette = currentPalette()
        for (btn in enterIconButtons) {
            btn.setImageResource(iconRes)
            btn.imageTintList = ColorStateList.valueOf(palette.keyAccentIconTint)
            btn.contentDescription = cd
        }
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        resetAllKeyInteractions()
        cancelAiState()
        isCandidatesExpanded = false
        clearComposingState(updateConnection = false)
    }

    override fun onDestroy() {
        prefs.unregisterOnPreferenceChangeListener(preferenceChangeListener)
        resetAllKeyInteractions()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun bindViews(view: View) {
        barComposingStrip = view.findViewById(R.id.bar_composing_strip)
        containerComposingReadings = view.findViewById(R.id.container_composing_readings)
        barTopIdle = view.findViewById(R.id.bar_top_idle)
        barTopComposing = view.findViewById(R.id.bar_top_composing)
        containerIdlePuncts = view.findViewById(R.id.container_idle_puncts)
        btnAiToggle = view.findViewById(R.id.btn_ai_toggle)
        btnOpenSettings = view.findViewById(R.id.btn_open_settings)
        btnHideKeyboard = view.findViewById(R.id.btn_hide_keyboard)
        btnExpandCandidates = view.findViewById(R.id.btn_expand_candidates)
        barAiActions = view.findViewById(R.id.bar_ai_actions)

        aiActionButtons.clear()
        aiActionButtons.add(view.findViewById(R.id.btn_ai_proofread))
        aiActionButtons.add(view.findViewById(R.id.btn_ai_polish))
        aiActionButtons.add(view.findViewById(R.id.btn_ai_zh_to_en))
        aiActionButtons.add(view.findViewById(R.id.btn_ai_en_to_zh))

        scrollCandidates = view.findViewById(R.id.scroll_candidates)
        containerCandidates = view.findViewById(R.id.container_candidates)
        panelExpandedCandidates = view.findViewById(R.id.panel_expanded_candidates)
        containerExpandedCandidates = view.findViewById(R.id.container_expanded_candidates)

        panelZhuyin = view.findViewById(R.id.panel_zhuyin)
        panelSymbols = view.findViewById(R.id.panel_symbols)
        panelAbc = view.findViewById(R.id.panel_abc)

        zhuyinRows.clear()
        zhuyinRows.add(view.findViewById(R.id.row_zhuyin_1))
        zhuyinRows.add(view.findViewById(R.id.row_zhuyin_2))
        zhuyinRows.add(view.findViewById(R.id.row_zhuyin_3))
        zhuyinRows.add(view.findViewById(R.id.row_zhuyin_4))

        keyLeft0 = view.findViewById(R.id.key_left_0)
        keyLeft1 = view.findViewById(R.id.key_left_1)
        keyLeft2 = view.findViewById(R.id.key_left_2)
        keyBackspace = view.findViewById(R.id.key_backspace)
        keyRight2 = view.findViewById(R.id.key_right_2)
        iconRight2 = view.findViewById(R.id.icon_right_2)
        textRight2 = view.findViewById(R.id.text_right_2)
        keyRight3 = view.findViewById(R.id.key_right_3)
        keyMode123 = view.findViewById(R.id.key_mode_123)
        keyModeAbc = view.findViewById(R.id.key_mode_abc)
        keySpace = view.findViewById(R.id.key_space)
        keyEnter = view.findViewById(R.id.key_enter)
        keyEnter?.let { enterIconButtons.add(it) }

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

        rootView?.setBackgroundColor(palette.keyboardBg)
        barComposingStrip?.setBackgroundColor(palette.composingStripBg)
        panelExpandedCandidates?.setBackgroundColor(palette.keyboardBg)

        // Top toolbar buttons
        updateAiButtonVisual(palette, iconBtnCorner)
        btnOpenSettings?.apply {
            background = palette.buildToolbarButtonDrawable(false, iconBtnCorner)
            imageTintList = ColorStateList.valueOf(palette.toolbarIconTint)
        }
        btnHideKeyboard?.apply {
            background = palette.buildToolbarButtonDrawable(false, iconBtnCorner)
            imageTintList = ColorStateList.valueOf(palette.toolbarIconTint)
        }
        btnExpandCandidates?.apply {
            background = palette.buildToolbarButtonDrawable(isCandidatesExpanded, iconBtnCorner)
            imageTintList = ColorStateList.valueOf(
                if (isCandidatesExpanded) palette.toolbarActiveTint else palette.toolbarIconTint
            )
        }

        // Idle quick punctuations
        populateIdleToolbarPunctuations(ctx, palette)

        // AI strip pills
        val chipCorner = dpFloat(16)
        for (btn in aiActionButtons) {
            btn.background = palette.buildChipDrawable(false, chipCorner)
            btn.setTextColor(palette.keyFuncText)
        }

        // Main 9-grid primary keys
        for (btn in mainSlotButtons) {
            btn.background = palette.buildPrimaryKeyDrawable(keyCorner, shadowPx)
            btn.setTextColor(palette.keyPrimaryText)
        }

        // Function & bottom keys
        keyBackspace?.apply {
            background = palette.buildFunctionKeyDrawable(keyCorner, shadowPx)
            imageTintList = ColorStateList.valueOf(palette.keyFuncIconTint)
        }
        keyRight2?.background = palette.buildFunctionKeyDrawable(keyCorner, shadowPx)
        iconRight2?.imageTintList = ColorStateList.valueOf(palette.keyFuncIconTint)
        textRight2?.setTextColor(palette.keyFuncText)

        keyMode123?.apply {
            background = palette.buildFunctionKeyDrawable(keyCorner, shadowPx)
            setTextColor(palette.keyFuncText)
        }
        keyModeAbc?.apply {
            background = palette.buildFunctionKeyDrawable(keyCorner, shadowPx)
            imageTintList = ColorStateList.valueOf(palette.keyFuncIconTint)
        }
        keySpace?.apply {
            background = palette.buildPrimaryKeyDrawable(keyCorner, shadowPx)
            setTextColor(palette.keyPrimarySubText)
        }
        keyEnter?.apply {
            background = palette.buildAccentKeyDrawable(pillCorner, shadowPx)
            imageTintList = ColorStateList.valueOf(palette.keyAccentIconTint)
        }

        updateDynamicSideKeys()
    }

    private fun updateAiButtonVisual(palette: KeyboardThemePalette, cornerPx: Float = dpFloat(18)) {
        btnAiToggle?.apply {
            background = palette.buildToolbarButtonDrawable(isAiBarExpanded, cornerPx)
            imageTintList = ColorStateList.valueOf(
                if (isAiBarExpanded) palette.toolbarActiveTint else palette.toolbarIconTint
            )
        }
    }

    private fun populateIdleToolbarPunctuations(ctx: Context, palette: KeyboardThemePalette) {
        val box = containerIdlePuncts ?: return
        box.removeAllViews()
        val itemCorner = dpFloat(12)
        for (punct in IDLE_TOOLBAR_PUNCTS) {
            val tv = TextView(ctx).apply {
                text = punct
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                includeFontPadding = false
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                setTextColor(palette.keyPrimaryText)
                background = palette.buildToolbarButtonDrawable(false, itemCorner)
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    dp(34),
                    1f
                )
                setOnClickListener { v ->
                    performKeyFeedback(v, false)
                    lastCommittedWord = null
                    currentInputConnection?.commitText(punct, 1)
                }
            }
            box.addView(tv)
        }
    }

    private fun setupToolbarControls() {
        btnAiToggle?.setOnClickListener { v ->
            performKeyFeedback(v, false)
            isAiBarExpanded = !isAiBarExpanded
            if (!isAiBarExpanded && aiUiState !is AiUiState.Loading) {
                aiUiState = AiUiState.Idle
            }
            barAiActions?.visibility = if (isAiBarExpanded) View.VISIBLE else View.GONE
            updateAiButtonVisual(currentPalette())
            renderTopBarsAndCandidates()
        }

        btnOpenSettings?.setOnClickListener { v ->
            performKeyFeedback(v, false)
            openSettingsActivity()
        }

        btnHideKeyboard?.setOnClickListener { v ->
            performKeyFeedback(v, false)
            resetAllKeyInteractions()
            requestHideSelf(0)
        }

        btnExpandCandidates?.setOnClickListener { v ->
            performKeyFeedback(v, false)
            if (inputTokens.isEmpty()) return@setOnClickListener
            isCandidatesExpanded = !isCandidatesExpanded
            renderTopBarsAndCandidates()
        }

        aiActionButtons.getOrNull(0)?.setOnClickListener { v ->
            performKeyFeedback(v, false)
            triggerAiAction(AiAction.PROOFREAD)
        }
        aiActionButtons.getOrNull(1)?.setOnClickListener { v ->
            performKeyFeedback(v, false)
            triggerAiAction(AiAction.POLISH)
        }
        aiActionButtons.getOrNull(2)?.setOnClickListener { v ->
            performKeyFeedback(v, false)
            triggerAiAction(AiAction.ZH_TO_EN)
        }
        aiActionButtons.getOrNull(3)?.setOnClickListener { v ->
            performKeyFeedback(v, false)
            triggerAiAction(AiAction.EN_TO_ZH)
        }
    }

    private fun triggerAiAction(action: AiAction) {
        commitComposingTopIfNeeded()

        val config = prefs.getAiConfig()
        if (!config.isConfigured) {
            aiUiState = AiUiState.MissingApiKey(getString(R.string.ai_missing_key_prompt))
            renderTopBarsAndCandidates()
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
            renderTopBarsAndCandidates()
            return
        }

        aiRequestJob?.cancel()
        aiUiState = AiUiState.Loading(action.label)
        renderTopBarsAndCandidates()

        aiRequestJob = serviceScope.launch {
            val result = aiClient.processText(config, action, sourceText)
            result.onSuccess { output ->
                aiUiState = AiUiState.Preview(
                    actionLabel = action.label,
                    originalText = sourceText,
                    resultText = output,
                    wasSelection = wasSelection
                )
                renderTopBarsAndCandidates()
            }.onFailure { err ->
                aiUiState = AiUiState.Error(err.message ?: "AI 處理失敗")
                renderTopBarsAndCandidates()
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
        barAiActions?.visibility = View.GONE
        updateAiButtonVisual(currentPalette())
        renderTopBarsAndCandidates()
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

    private fun setupZhuyinControls() {
        // Left column: Idle (， / 。 / ？) <-> Composing (ˊ / ˇ / ˋ)
        keyLeft0?.setOnClickListener { v ->
            performKeyFeedback(v, false)
            if (inputTokens.isNotEmpty()) {
                onToneKeyTapped(ZhuyinTone.SECOND)
            } else {
                lastCommittedWord = null
                currentInputConnection?.commitText("，", 1)
            }
        }
        keyLeft1?.setOnClickListener { v ->
            performKeyFeedback(v, false)
            if (inputTokens.isNotEmpty()) {
                onToneKeyTapped(ZhuyinTone.THIRD)
            } else {
                lastCommittedWord = null
                currentInputConnection?.commitText("。", 1)
            }
        }
        keyLeft2?.setOnClickListener { v ->
            performKeyFeedback(v, false)
            if (inputTokens.isNotEmpty()) {
                onToneKeyTapped(ZhuyinTone.FOURTH)
            } else {
                lastCommittedWord = null
                currentInputConnection?.commitText("？", 1)
            }
        }

        // Right column: Row 1 Backspace, Row 2 Clear/Undo or 、, Row 3 ˙ or ！
        keyBackspace?.let { attachRepeatableBackspace(it) }

        keyRight2?.setOnClickListener { v ->
            performKeyFeedback(v, false)
            if (inputTokens.isNotEmpty()) {
                onRetypeOrUndoTapped()
            } else if (lastClearedTokens.isNotEmpty()) {
                onRetypeOrUndoTapped()
            } else {
                lastCommittedWord = null
                currentInputConnection?.commitText("、", 1)
            }
        }

        keyRight3?.setOnClickListener { v ->
            performKeyFeedback(v, false)
            if (inputTokens.isNotEmpty()) {
                onToneKeyTapped(ZhuyinTone.NEUTRAL)
            } else {
                lastCommittedWord = null
                currentInputConnection?.commitText("！", 1)
            }
        }

        // Row 4: ?123 | Globe (ABC) | Slot 9 (+ optional Slot 10) | Space | Enter
        keyMode123?.setOnClickListener { v ->
            performKeyFeedback(v, false)
            commitComposingTopIfNeeded()
            symbolPageIndex = 0
            themedContext?.let { buildSymbolsPanel(it) }
            applyKeyboardHeight()
            updateEnterKeyIcons()
            switchMode(KeyboardMode.SYMBOLS)
        }

        keyModeAbc?.setOnClickListener { v ->
            performKeyFeedback(v, false)
            commitComposingTopIfNeeded()
            switchMode(KeyboardMode.ABC)
        }

        keySpace?.setOnClickListener { v ->
            performKeyFeedback(v, false)
            onZhuyinSpaceTapped()
        }

        keyEnter?.setOnClickListener { v ->
            performKeyFeedback(v, false)
            onEnterKeyTapped()
        }
    }

    /**
     * Dynamically binds the 3x3 Zhuyin keys plus bottom Row-4 slot 9 (ㄧㄨㄩㄦ) and optional slot 10
     * for 11-group layouts (HTC / TouchPal / Improved 11-key).
     */
    private fun bindMainGridSlots(preset: ZhuyinLayoutPreset) {
        val isEleven = preset.isElevenKeyLayout
        val style = activeKeyCapStyle

        // Core 3x3 grid (slots 0..8)
        for (slotIdx in 0..8) {
            val btn = mainSlotButtons.getOrNull(slotIdx) ?: continue
            val spec = preset.gridSlots.getOrNull(slotIdx) ?: continue
            btn.text = ZhuyinLayoutPreset.formatKeyCapLabel(spec.symbols, style, forceSingleLine = false)
            btn.setTextSize(
                TypedValue.COMPLEX_UNIT_SP,
                if (style == KeyCapStyle.SINGLE_LINE) {
                    if (spec.symbols.length >= 4) 15.5f else 17.5f
                } else {
                    18f
                }
            )
            btn.setOnClickListener(null)
            attachFlickAndLongPressKey(btn, spec.keyCode, preset)
        }

        // Row 4 slot 9 (e.g., ㄧㄨㄩㄦ in Traditional 10, ㄈㄌㄝ in 11-group)
        val btn9 = mainSlotButtons.getOrNull(9)
        val spec9 = preset.gridSlots.getOrNull(9)
        if (btn9 != null && spec9 != null) {
            btn9.text = ZhuyinLayoutPreset.formatKeyCapLabel(spec9.symbols, style, forceSingleLine = true)
            btn9.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isEleven) 15.5f else 17f)
            btn9.setOnClickListener(null)
            attachFlickAndLongPressKey(btn9, spec9.keyCode, preset)
            (btn9.layoutParams as? LinearLayout.LayoutParams)?.weight = if (isEleven) 1.00f else 1.35f
        }

        // Row 4 optional slot 10 (only shown for 11-group layouts so all 37 symbols remain accessible)
        val btn10 = mainSlotButtons.getOrNull(10)
        val spec10 = preset.gridSlots.getOrNull(10)
        if (btn10 != null) {
            if (spec10 != null) {
                btn10.visibility = View.VISIBLE
                btn10.text = ZhuyinLayoutPreset.formatKeyCapLabel(spec10.symbols, style, forceSingleLine = true)
                btn10.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
                btn10.setOnClickListener(null)
                attachFlickAndLongPressKey(btn10, spec10.keyCode, preset)
                (btn10.layoutParams as? LinearLayout.LayoutParams)?.weight = 1.00f
            } else {
                btn10.visibility = View.GONE
                btn10.setOnTouchListener(null)
            }
        }

        // Adjust Space key weight cleanly when 11th key is shown
        (keySpace?.layoutParams as? LinearLayout.LayoutParams)?.weight = if (isEleven) 0.90f else 1.15f
        zhuyinRows.getOrNull(3)?.requestLayout()
    }

    /**
     * Updates dynamic left/right column keys & space hint between Idle (punctuation) and Composing (tones & clear).
     */
    private fun updateDynamicSideKeys() {
        val palette = currentPalette()
        val keyCorner = dpFloat(KEY_CORNER_DP)
        val shadowPx = dp(KEY_SHADOW_DP)
        val composing = inputTokens.isNotEmpty()
        val trailingTone = trailingToneAnchor()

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

        // Row 2 Right: Composing -> ic_refresh (Clear), Idle+undoable -> 復原, Idle -> 、
        if (composing) {
            iconRight2?.visibility = View.VISIBLE
            textRight2?.visibility = View.GONE
            keyRight2?.contentDescription = getString(R.string.key_retype)
        } else if (lastClearedTokens.isNotEmpty()) {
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

        // Space key hint: subtle 一聲 when composing, 空白 when idle
        keySpace?.let { sp ->
            if (!composing) {
                sp.text = getString(R.string.key_space)
                sp.setTextColor(palette.keyPrimarySubText)
                sp.background = palette.buildPrimaryKeyDrawable(keyCorner, shadowPx)
            } else if (trailingTone == ZhuyinTone.FIRST) {
                sp.text = getString(R.string.key_confirm_top)
                sp.setTextColor(palette.keySelectedText)
                sp.background = palette.buildSelectedKeyDrawable(keyCorner, shadowPx)
            } else {
                sp.text = getString(R.string.key_first_tone)
                sp.setTextColor(palette.keyPrimarySubText)
                sp.background = palette.buildPrimaryKeyDrawable(keyCorner, shadowPx)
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
        runCatching { flickPreviewPopup?.dismiss() }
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
        val btnPage = createThemedTextKey(ctx, pageToggleLabel, 1.3f, true, 4)
        btnPage.setOnClickListener { v ->
            performKeyFeedback(v, false)
            symbolPageIndex = if (symbolPageIndex == 0) 1 else 0
            buildSymbolsPanel(ctx)
            applyKeyboardHeight()
            updateEnterKeyIcons()
        }
        row4.addView(btnPage)

        for (sym in row4Mid) {
            val btn = createThemedTextKey(ctx, sym, 1f, false, 4)
            btn.setOnClickListener { v ->
                performKeyFeedback(v, false)
                cancelAiState()
                currentInputConnection?.commitText(sym, 1)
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
        btnZhuyin.setOnClickListener { v ->
            performKeyFeedback(v, false)
            switchMode(KeyboardMode.ZHUYIN)
        }
        val btnAbc = createThemedTextKey(ctx, getString(R.string.key_mode_abc), 1.1f, true, 5)
        btnAbc.setOnClickListener { v ->
            performKeyFeedback(v, false)
            switchMode(KeyboardMode.ABC)
        }
        val btnSpace = createThemedTextKey(ctx, getString(R.string.key_space), 2.5f, false, 5)
        btnSpace.setOnClickListener { v ->
            performKeyFeedback(v, false)
            currentInputConnection?.commitText(" ", 1)
        }
        val btnEnter = createThemedIconKey(
            ctx = ctx,
            iconRes = R.drawable.ic_enter,
            cd = getString(R.string.cd_action_enter),
            weight = 1.4f,
            isAccent = true,
            marginEndDp = 0
        ).apply {
            tag = TAG_ENTER_KEY
            setOnClickListener { v ->
                performKeyFeedback(v, false)
                onEnterKeyTapped()
            }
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
        btnZhuyin.setOnClickListener { v ->
            performKeyFeedback(v, false)
            switchMode(KeyboardMode.ZHUYIN)
        }
        val btnNum = createThemedTextKey(ctx, getString(R.string.key_mode_num_q), 1.0f, true, 5)
        btnNum.setOnClickListener { v ->
            performKeyFeedback(v, false)
            switchMode(KeyboardMode.SYMBOLS)
        }
        val btnComma = createThemedTextKey(ctx, ",", 0.75f, false, 5)
        btnComma.setOnClickListener { v ->
            performKeyFeedback(v, false)
            currentInputConnection?.commitText(",", 1)
        }
        val btnSpace = createThemedTextKey(ctx, getString(R.string.key_space), 2.3f, false, 5)
        btnSpace.setOnClickListener { v ->
            performKeyFeedback(v, false)
            currentInputConnection?.commitText(" ", 1)
        }
        val btnDot = createThemedTextKey(ctx, ".", 0.75f, false, 5)
        btnDot.setOnClickListener { v ->
            performKeyFeedback(v, false)
            currentInputConnection?.commitText(".", 1)
        }
        val btnEnter = createThemedIconKey(
            ctx = ctx,
            iconRes = R.drawable.ic_enter,
            cd = getString(R.string.cd_action_enter),
            weight = 1.35f,
            isAccent = true,
            marginEndDp = 0
        ).apply {
            tag = TAG_ENTER_KEY
            setOnClickListener { v ->
                performKeyFeedback(v, false)
                onEnterKeyTapped()
            }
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

    private fun applyKeyboardHeight() {
        val mode = prefs.keyboardHeightMode
        val mainRowPx = dp(mode.keyHeightDp)
        val bottomRowPx = dp((mode.keyHeightDp * 0.94f).toInt())
        val gapPx = dp(6)

        zhuyinRows.forEachIndexed { idx, row ->
            row.layoutParams = (row.layoutParams as LinearLayout.LayoutParams).apply {
                height = if (idx == 3) bottomRowPx else mainRowPx
                bottomMargin = if (idx == 3) 0 else gapPx
            }
        }

        val totalZhuyinHeight = mainRowPx * 3 + bottomRowPx + gapPx * 3
        panelExpandedCandidates?.let { expanded ->
            expanded.layoutParams = expanded.layoutParams.apply { height = totalZhuyinHeight }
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
        currentMode = mode
        isCandidatesExpanded = false
        resetAllKeyInteractions()
        updatePanelVisibilities()
        renderTopBarsAndCandidates()
    }

    private fun updatePanelVisibilities() {
        val showExpanded = isCandidatesExpanded && inputTokens.isNotEmpty() && currentMode == KeyboardMode.ZHUYIN
        panelExpandedCandidates?.visibility = if (showExpanded) View.VISIBLE else View.GONE
        panelZhuyin?.visibility = if (!showExpanded && currentMode == KeyboardMode.ZHUYIN) View.VISIBLE else View.GONE
        panelSymbols?.visibility = if (!showExpanded && currentMode == KeyboardMode.SYMBOLS) View.VISIBLE else View.GONE
        panelAbc?.visibility = if (!showExpanded && currentMode == KeyboardMode.ABC) View.VISIBLE else View.GONE
    }

    private fun onKeyCodeTapped(keyCode: Char) {
        if (inputTokens.size >= MAX_COMPOSING_TOKENS) return
        cancelAiState()
        lastClearedTokens = emptyList()
        isCandidatesExpanded = false
        inputTokens.add(InputToken.Digit(keyCode))
        lockedReading = null
        refreshCandidatesAndComposing()
    }

    private fun onExactSymbolChosen(symbol: Char) {
        if (inputTokens.size >= MAX_COMPOSING_TOKENS) return
        cancelAiState()
        lastClearedTokens = emptyList()
        isCandidatesExpanded = false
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
            refreshCandidatesAndComposing()
        }
    }

    private fun onClearToneOrReadingFilter() {
        if (inputTokens.isEmpty()) return
        val last = inputTokens.last()
        when {
            last is InputToken.ToneAnchor -> {
                inputTokens.removeAt(inputTokens.lastIndex)
                lockedReading = null
                refreshCandidatesAndComposing()
            }

            lockedReading != null -> {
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

        if (!lastIsDelimiter && lockedReading == null) {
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
                isCandidatesExpanded = false
                clearComposingState(updateConnection = true)
            } else {
                refreshCandidatesAndComposing()
            }
            return
        }
        lastCommittedWord = null
        lastClearedTokens = emptyList()
        updateDynamicSideKeys()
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

        updateDynamicSideKeys()
        renderTopBarsAndCandidates()
    }

    private fun commitCandidate(candidate: Candidate) {
        currentInputConnection?.commitText(candidate.entry.word, 1)
        if (!isPasswordMode) {
            engine.recordCandidateSelection(candidate, lastCommittedWord)
            lastCommittedWord = candidate.segments.lastOrNull()?.word ?: candidate.entry.word
        }
        lastClearedTokens = emptyList()
        isCandidatesExpanded = false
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
        isCandidatesExpanded = false
        lastQueryResult = QueryResult(emptyList(), emptyList(), false)
        if (updateConnection) {
            currentInputConnection?.setComposingText("", 1)
            currentInputConnection?.finishComposingText()
        }
        updateDynamicSideKeys()
        renderTopBarsAndCandidates()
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

    private fun renderTopBarsAndCandidates() {
        val ctx = themedContext ?: return
        val palette = currentPalette()
        val isComposing = inputTokens.isNotEmpty() && currentMode == KeyboardMode.ZHUYIN
        val hasAiBanner = aiUiState !is AiUiState.Idle && !isComposing

        // Minimal 24dp composing preview strip (strictly hidden when idle)
        barComposingStrip?.visibility = if (isComposing) View.VISIBLE else View.GONE
        if (isComposing) {
            renderComposingPreviewStrip(ctx, palette)
        }

        // Single 44dp top bar toggles cleanly between Idle toolbar and Composing / AI bar
        val showCandidateBar = isComposing || hasAiBanner
        barTopIdle?.visibility = if (showCandidateBar) View.GONE else View.VISIBLE
        barTopComposing?.visibility = if (showCandidateBar) View.VISIBLE else View.GONE

        // Expand chevron only relevant when composing with candidates
        btnExpandCandidates?.apply {
            visibility = if (isComposing) View.VISIBLE else View.GONE
            setImageResource(if (isCandidatesExpanded) R.drawable.ic_expand_less else R.drawable.ic_expand_more)
            background = palette.buildToolbarButtonDrawable(isCandidatesExpanded, dpFloat(18))
            imageTintList = ColorStateList.valueOf(
                if (isCandidatesExpanded) palette.toolbarActiveTint else palette.toolbarIconTint
            )
        }

        updatePanelVisibilities()

        val candidatesBox = containerCandidates ?: return
        candidatesBox.removeAllViews()

        if (hasAiBanner) {
            renderAiStatusInCandidateBar(ctx, palette, candidatesBox)
            scrollCandidates?.scrollTo(0, 0)
            return
        }

        if (!isComposing) return

        if (lastQueryResult.candidates.isEmpty()) {
            val emptyHint = TextView(ctx).apply {
                text = getString(R.string.no_candidates_hint)
                gravity = Gravity.CENTER_VERTICAL
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTextColor(palette.keyPrimarySubText)
                setPadding(dp(12), 0, dp(12), 0)
            }
            candidatesBox.addView(emptyHint)
        } else {
            lastQueryResult.candidates.forEachIndexed { idx, candidate ->
                if (idx > 0) candidatesBox.addView(createCandidateDivider(ctx, palette))
                val item = createCandidateItem(ctx, palette, candidate.entry.word, isTop = idx == 0)
                item.setOnClickListener { v ->
                    performKeyFeedback(v, false)
                    commitCandidate(candidate)
                }
                candidatesBox.addView(item)
            }
        }
        scrollCandidates?.scrollTo(0, 0)

        if (isCandidatesExpanded) {
            renderExpandedCandidateGrid(ctx, palette)
        }
    }

    private fun renderComposingPreviewStrip(ctx: Context, palette: KeyboardThemePalette) {
        val box = containerComposingReadings ?: return
        box.removeAllViews()

        val hasFilter = lockedReading != null || trailingToneAnchor() != ZhuyinTone.ANY
        if (hasFilter) {
            val resetChip = TextView(ctx).apply {
                text = getString(R.string.key_any_tone)
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                includeFontPadding = false
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setTextColor(palette.keySelectedText)
                background = palette.buildChipDrawable(false, dpFloat(10))
                setPadding(dp(8), dp(2), dp(8), dp(2))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(20)
                ).apply { marginEnd = dp(6) }
                setOnClickListener { v ->
                    performKeyFeedback(v, false)
                    onClearToneOrReadingFilter()
                }
            }
            box.addView(resetChip)
        }

        val readings = lastQueryResult.readings.ifEmpty { listOf(buildRawTokenDisplay()) }
        readings.forEachIndexed { idx, reading ->
            val isLocked = reading == lockedReading
            val isActive = isLocked || (lockedReading == null && idx == 0)
            val chip = TextView(ctx).apply {
                text = reading
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                includeFontPadding = false
                maxLines = 1
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTypeface(null, if (isActive) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(
                    when {
                        isLocked -> palette.keyAccentText
                        isActive -> palette.keyPrimaryText
                        else -> palette.keyPrimarySubText
                    }
                )
                background = if (isLocked) {
                    palette.buildChipDrawable(true, dpFloat(10))
                } else {
                    palette.buildToolbarButtonDrawable(false, dpFloat(8))
                }
                setPadding(dp(7), dp(1), dp(7), dp(1))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(20)
                ).apply { marginEnd = dp(4) }
                setOnClickListener { v ->
                    performKeyFeedback(v, false)
                    lockedReading = if (lockedReading == reading) null else reading
                    refreshCandidatesAndComposing()
                }
            }
            box.addView(chip)
        }
        barComposingStrip?.scrollTo(0, 0)
    }

    private fun renderExpandedCandidateGrid(ctx: Context, palette: KeyboardThemePalette) {
        val box = containerExpandedCandidates ?: return
        box.removeAllViews()
        val list = lastQueryResult.candidates
        val cols = 4
        var idx = 0
        while (idx < list.size) {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(46)
                ).apply { bottomMargin = dp(4) }
            }
            for (c in 0 until cols) {
                val cand = list.getOrNull(idx + c)
                if (cand != null) {
                    val cell = TextView(ctx).apply {
                        text = cand.entry.word
                        gravity = Gravity.CENTER
                        isClickable = true
                        isFocusable = true
                        maxLines = 1
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                        setTextColor(palette.keyPrimaryText)
                        background = palette.buildPrimaryKeyDrawable(dpFloat(KEY_CORNER_DP), dp(KEY_SHADOW_DP))
                        layoutParams = LinearLayout.LayoutParams(
                            0,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            1f
                        ).apply {
                            if (c < cols - 1) marginEnd = dp(5)
                        }
                        setOnClickListener { v ->
                            performKeyFeedback(v, false)
                            commitCandidate(cand)
                        }
                    }
                    row.addView(cell)
                } else {
                    val spacer = View(ctx).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            0,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            1f
                        ).apply {
                            if (c < cols - 1) marginEnd = dp(5)
                        }
                    }
                    row.addView(spacer)
                }
            }
            box.addView(row)
            idx += cols
        }
        panelExpandedCandidates?.scrollTo(0, 0)
    }

    private fun createCandidateItem(
        ctx: Context,
        palette: KeyboardThemePalette,
        label: String,
        isTop: Boolean
    ): TextView {
        return TextView(ctx).apply {
            text = label
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            maxLines = 1
            includeFontPadding = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18.5f)
            setTypeface(null, if (isTop) Typeface.BOLD else Typeface.NORMAL)
            setTextColor(palette.keyPrimaryText)
            background = palette.buildToolbarButtonDrawable(false, dpFloat(10))
            setPadding(dp(15), 0, dp(15), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
    }

    private fun createCandidateDivider(ctx: Context, palette: KeyboardThemePalette): View {
        return View(ctx).apply {
            setBackgroundColor(palette.dividerColor)
            layoutParams = LinearLayout.LayoutParams(dp(1), dp(18)).apply {
                gravity = Gravity.CENTER_VERTICAL
            }
        }
    }

    private fun renderAiStatusInCandidateBar(
        ctx: Context,
        palette: KeyboardThemePalette,
        candidatesBox: LinearLayout
    ) {
        when (val state = aiUiState) {
            is AiUiState.Loading -> {
                candidatesBox.addView(
                    createActionBannerChip(
                        ctx,
                        palette,
                        getString(R.string.ai_loading_prompt, state.actionLabel),
                        false
                    )
                )
            }

            is AiUiState.MissingApiKey -> {
                val promptChip = createActionBannerChip(ctx, palette, state.message, true)
                promptChip.setOnClickListener { v ->
                    performKeyFeedback(v, false)
                    openSettingsActivity()
                }
                candidatesBox.addView(promptChip)
            }

            is AiUiState.Error -> {
                val errChip = createActionBannerChip(ctx, palette, state.message, false)
                errChip.setOnClickListener { v ->
                    performKeyFeedback(v, false)
                    aiUiState = AiUiState.Idle
                    renderTopBarsAndCandidates()
                }
                candidatesBox.addView(errChip)
            }

            is AiUiState.Preview -> {
                val applyChip = createActionBannerChip(ctx, palette, "✓ ${state.resultText}", true)
                applyChip.setOnClickListener { v ->
                    performKeyFeedback(v, false)
                    applyAiPreview(state)
                }
                candidatesBox.addView(applyChip)
            }

            AiUiState.Idle -> Unit
        }

        val dismissChip = createActionBannerChip(ctx, palette, "✕", false)
        dismissChip.setOnClickListener { v ->
            performKeyFeedback(v, false)
            cancelAiState()
            renderTopBarsAndCandidates()
        }
        candidatesBox.addView(dismissChip)
    }

    private fun createActionBannerChip(
        ctx: Context,
        palette: KeyboardThemePalette,
        text: String,
        isPrimary: Boolean
    ): TextView {
        return TextView(ctx).apply {
            this.text = text
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            maxLines = 1
            includeFontPadding = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(if (isPrimary) palette.keyAccentText else palette.keyFuncText)
            background = palette.buildChipDrawable(isPrimary, dpFloat(16))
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

    private fun dpFloat(value: Int): Float {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        )
    }

    companion object {
        private const val DICTIONARY_ASSET_NAME = "zhuyin_dict.tsv"
        private const val TAG_ENTER_KEY = "enter_action_key"
        private const val KEY_CORNER_DP = 10
        private const val ENTER_PILL_CORNER_DP = 22
        private const val KEY_SHADOW_DP = 1
        private const val BASE_BOTTOM_PADDING_DP = 6
        private const val FLICK_THRESHOLD_DP = 26
        private const val LONG_PRESS_DELAY_MS = 380L
        private const val MAX_COMPOSING_TOKENS = 40
        private const val AI_CONTEXT_CHAR_LIMIT = 200
        private const val REPEAT_DELETE_INITIAL_DELAY_MS = 420L
        private const val REPEAT_DELETE_INTERVAL_MS = 70L

        private val IDLE_TOOLBAR_PUNCTS = listOf("，", "。", "？", "！", "、")
    }
}
