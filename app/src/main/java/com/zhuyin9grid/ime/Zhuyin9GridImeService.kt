package com.zhuyin9grid.ime

import android.annotation.SuppressLint
import android.content.Context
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
import android.widget.TextView
import androidx.core.content.ContextCompat
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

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

    private lateinit var prefs: ImePreferences
    private lateinit var engine: ZhuyinEngine

    private val mainHandler = Handler(Looper.getMainLooper())
    private val dictExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    private var themedContext: Context? = null
    private var rootView: View? = null
    private var containerReadings: LinearLayout? = null
    private var containerCandidates: LinearLayout? = null
    private var scrollReadings: HorizontalScrollView? = null
    private var scrollCandidates: HorizontalScrollView? = null

    private var panelZhuyin: LinearLayout? = null
    private var panelSymbols: LinearLayout? = null
    private var panelAbc: LinearLayout? = null

    private var btnTone2: TextView? = null
    private var btnTone3: TextView? = null
    private var btnTone4: TextView? = null
    private var btnTone5: TextView? = null
    private var keySpace: TextView? = null

    private val zhuyinRows = mutableListOf<View>()
    private val symbolRows = mutableListOf<View>()
    private val abcRows = mutableListOf<View>()
    private val abcLetterButtons = mutableListOf<TextView>()
    private var abcShiftButton: TextView? = null

    private var symbolPopup: PopupWindow? = null

    private var currentMode: KeyboardMode = KeyboardMode.ZHUYIN
    private var shiftState: ShiftState = ShiftState.OFF
    private var lastNightModeMask: Int = Configuration.UI_MODE_NIGHT_UNDEFINED

    private val inputTokens = mutableListOf<InputToken>()
    private var activeTone: ZhuyinTone = ZhuyinTone.ANY
    private var lockedReading: String? = null
    private var lastQueryResult: QueryResult = QueryResult(emptyList(), emptyList(), false)

    private var repeatDeleteRunnable: Runnable? = null

    override fun onCreate() {
        super.onCreate()
        prefs = ImePreferences(this)
        engine = ZhuyinEngine(prefs.createUserFrequencyStore())
        lastNightModeMask = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        loadDictionaryAsync()
    }

    private fun loadDictionaryAsync() {
        dictExecutor.execute {
            runCatching {
                assets.open(DICTIONARY_ASSET_NAME).use { stream ->
                    engine.loadFromStream(stream)
                }
            }.onSuccess {
                mainHandler.post {
                    if (inputTokens.isNotEmpty()) {
                        refreshCandidatesAndComposing()
                    }
                }
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val nightMask = newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK
        if (nightMask != lastNightModeMask) {
            lastNightModeMask = nightMask
            dismissSymbolPopup()
            setInputView(onCreateInputView())
        }
    }

    override fun onCreateInputView(): View {
        val ctx = ContextThemeWrapper(this, R.style.Theme_Zhuyin9GridIME)
        themedContext = ctx
        val view = LayoutInflater.from(ctx).inflate(R.layout.keyboard_view, null)
        rootView = view

        bindViews(view)
        setupZhuyinKeys(view)
        buildSymbolsPanel(ctx)
        buildAbcPanel(ctx)
        applyKeyboardHeight()
        switchMode(currentMode)
        renderBars()
        return view
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        dismissSymbolPopup()
        applyKeyboardHeight()
        clearComposingState(updateConnection = false)
        renderBars()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        stopContinuousDelete()
        dismissSymbolPopup()
        clearComposingState(updateConnection = false)
    }

    override fun onDestroy() {
        stopContinuousDelete()
        dismissSymbolPopup()
        dictExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun bindViews(view: View) {
        containerReadings = view.findViewById(R.id.container_readings)
        containerCandidates = view.findViewById(R.id.container_candidates)
        scrollReadings = view.findViewById(R.id.scroll_readings)
        scrollCandidates = view.findViewById(R.id.scroll_candidates)

        panelZhuyin = view.findViewById(R.id.panel_zhuyin)
        panelSymbols = view.findViewById(R.id.panel_symbols)
        panelAbc = view.findViewById(R.id.panel_abc)

        btnTone2 = view.findViewById(R.id.btn_tone_2)
        btnTone3 = view.findViewById(R.id.btn_tone_3)
        btnTone4 = view.findViewById(R.id.btn_tone_4)
        btnTone5 = view.findViewById(R.id.btn_tone_5)
        keySpace = view.findViewById(R.id.key_space)

        zhuyinRows.clear()
        zhuyinRows.add(view.findViewById(R.id.row_zhuyin_1))
        zhuyinRows.add(view.findViewById(R.id.row_zhuyin_2))
        zhuyinRows.add(view.findViewById(R.id.row_zhuyin_3))
        zhuyinRows.add(view.findViewById(R.id.row_zhuyin_4))
    }

    private fun setupZhuyinKeys(root: View) {
        val digitKeyIds = mapOf(
            '1' to R.id.key_1,
            '2' to R.id.key_2,
            '3' to R.id.key_3,
            '4' to R.id.key_4,
            '5' to R.id.key_5,
            '6' to R.id.key_6,
            '7' to R.id.key_7,
            '8' to R.id.key_8,
            '9' to R.id.key_9,
            '0' to R.id.key_0
        )

        for ((digit, id) in digitKeyIds) {
            val keyView = root.findViewById<View>(id)
            keyView.setOnClickListener { v ->
                performKeyFeedback(v, isLongPress = false)
                onDigitKeyTapped(digit)
            }
            keyView.setOnLongClickListener { v ->
                performKeyFeedback(v, isLongPress = true)
                showSymbolPickerPopup(v, digit)
                true
            }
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

        root.findViewById<View>(R.id.btn_clear).setOnClickListener { v ->
            performKeyFeedback(v, false)
            clearComposingState(updateConnection = true)
        }

        attachRepeatableBackspace(root.findViewById(R.id.key_backspace))

        root.findViewById<View>(R.id.key_comma).setOnClickListener { v ->
            performKeyFeedback(v, false)
            commitComposingTopIfNeeded()
            currentInputConnection?.commitText("，", 1)
        }

        root.findViewById<View>(R.id.key_period).setOnClickListener { v ->
            performKeyFeedback(v, false)
            commitComposingTopIfNeeded()
            currentInputConnection?.commitText("。", 1)
        }

        keySpace?.setOnClickListener { v ->
            performKeyFeedback(v, false)
            onZhuyinSpaceTapped()
        }

        root.findViewById<View>(R.id.key_enter).setOnClickListener { v ->
            performKeyFeedback(v, false)
            onEnterKeyTapped()
        }

        root.findViewById<View>(R.id.key_mode_num).setOnClickListener { v ->
            performKeyFeedback(v, false)
            commitComposingTopIfNeeded()
            switchMode(KeyboardMode.SYMBOLS)
        }

        root.findViewById<View>(R.id.key_mode_abc).setOnClickListener { v ->
            performKeyFeedback(v, false)
            commitComposingTopIfNeeded()
            switchMode(KeyboardMode.ABC)
        }
    }

    private fun buildSymbolsPanel(ctx: Context) {
        val panel = panelSymbols ?: return
        panel.removeAllViews()
        symbolRows.clear()

        val rowsData = listOf(
            listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0"),
            listOf("@", "#", "$", "%", "&", "-", "+", "(", ")", "/"),
            listOf("!", "?", ":", ";", "\"", "'", "~", "_", "=", "*"),
            listOf("「", "」", "『", "』", "《", "》", "…", "—", "[", "]")
        )

        for (symbols in rowsData) {
            val row = createHorizontalRow(ctx)
            symbols.forEachIndexed { index, sym ->
                val btn = createFlatKeyView(
                    ctx = ctx,
                    text = sym,
                    weight = 1f,
                    isFunction = false,
                    isAccent = false,
                    marginEndDp = if (index < symbols.lastIndex) 3 else 0
                )
                btn.setOnClickListener { v ->
                    performKeyFeedback(v, false)
                    currentInputConnection?.commitText(sym, 1)
                }
                row.addView(btn)
            }
            symbolRows.add(row)
            panel.addView(row)
        }

        // Bottom control row for symbols panel
        val bottomRow = createHorizontalRow(ctx, marginBottomDp = 0)
        val btnZhuyin = createFlatKeyView(ctx, getString(R.string.key_mode_zhuyin), 1.2f, true, false, 4)
        btnZhuyin.setOnClickListener { v ->
            performKeyFeedback(v, false)
            switchMode(KeyboardMode.ZHUYIN)
        }
        val btnAbc = createFlatKeyView(ctx, getString(R.string.key_mode_abc), 1.0f, true, false, 4)
        btnAbc.setOnClickListener { v ->
            performKeyFeedback(v, false)
            switchMode(KeyboardMode.ABC)
        }
        val btnSpace = createFlatKeyView(ctx, getString(R.string.key_space), 2.1f, false, false, 4)
        btnSpace.setOnClickListener { v ->
            performKeyFeedback(v, false)
            currentInputConnection?.commitText(" ", 1)
        }
        val btnBack = createFlatKeyView(ctx, "⌫", 1.1f, true, false, 4)
        btnBack.contentDescription = getString(R.string.cd_backspace)
        attachRepeatableBackspace(btnBack)

        val btnEnter = createFlatKeyView(ctx, getString(R.string.key_enter), 1.3f, false, true, 0)
        btnEnter.setOnClickListener { v ->
            performKeyFeedback(v, false)
            onEnterKeyTapped()
        }

        bottomRow.addView(btnZhuyin)
        bottomRow.addView(btnAbc)
        bottomRow.addView(btnSpace)
        bottomRow.addView(btnBack)
        bottomRow.addView(btnEnter)
        symbolRows.add(bottomRow)
        panel.addView(bottomRow)
    }

    private fun buildAbcPanel(ctx: Context) {
        val panel = panelAbc ?: return
        panel.removeAllViews()
        abcRows.clear()
        abcLetterButtons.clear()

        val row1Keys = listOf("q", "w", "e", "r", "t", "y", "u", "i", "o", "p")
        val row2Keys = listOf("a", "s", "d", "f", "g", "h", "j", "k", "l")
        val row3Keys = listOf("z", "x", "c", "v", "b", "n", "m")

        // Row 1
        val row1 = createHorizontalRow(ctx)
        row1Keys.forEachIndexed { idx, letter ->
            val btn = createAbcLetterButton(ctx, letter, if (idx < row1Keys.lastIndex) 3 else 0)
            row1.addView(btn)
        }
        abcRows.add(row1)
        panel.addView(row1)

        // Row 2 (centered slightly with side padding)
        val row2 = createHorizontalRow(ctx)
        row2.setPadding(dp(14), 0, dp(14), 0)
        row2Keys.forEachIndexed { idx, letter ->
            val btn = createAbcLetterButton(ctx, letter, if (idx < row2Keys.lastIndex) 3 else 0)
            row2.addView(btn)
        }
        abcRows.add(row2)
        panel.addView(row2)

        // Row 3: Shift + z..m + Backspace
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
            val btn = createAbcLetterButton(ctx, letter, 3)
            row3.addView(btn)
        }

        val backBtn = createFlatKeyView(ctx, "⌫", 1.45f, true, false, 0)
        backBtn.contentDescription = getString(R.string.cd_backspace)
        attachRepeatableBackspace(backBtn)
        row3.addView(backBtn)

        abcRows.add(row3)
        panel.addView(row3)

        // Row 4: 注音 | 123 | , | 空白 | . | 送出
        val row4 = createHorizontalRow(ctx, marginBottomDp = 0)
        val btnZhuyin = createFlatKeyView(ctx, getString(R.string.key_mode_zhuyin), 1.3f, true, false, 4)
        btnZhuyin.setOnClickListener { v ->
            performKeyFeedback(v, false)
            switchMode(KeyboardMode.ZHUYIN)
        }
        val btnNum = createFlatKeyView(ctx, getString(R.string.key_mode_num), 1.0f, true, false, 4)
        btnNum.setOnClickListener { v ->
            performKeyFeedback(v, false)
            switchMode(KeyboardMode.SYMBOLS)
        }
        val btnComma = createFlatKeyView(ctx, ",", 0.75f, false, false, 4)
        btnComma.setOnClickListener { v ->
            performKeyFeedback(v, false)
            currentInputConnection?.commitText(",", 1)
        }
        val btnSpace = createFlatKeyView(ctx, getString(R.string.key_space), 2.3f, false, false, 4)
        btnSpace.setOnClickListener { v ->
            performKeyFeedback(v, false)
            currentInputConnection?.commitText(" ", 1)
        }
        val btnDot = createFlatKeyView(ctx, ".", 0.75f, false, false, 4)
        btnDot.setOnClickListener { v ->
            performKeyFeedback(v, false)
            currentInputConnection?.commitText(".", 1)
        }
        val btnEnter = createFlatKeyView(ctx, getString(R.string.key_enter), 1.35f, false, true, 0)
        btnEnter.setOnClickListener { v ->
            performKeyFeedback(v, false)
            onEnterKeyTapped()
        }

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

    private fun createHorizontalRow(ctx: Context, marginBottomDp: Int = 4): LinearLayout {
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
        val zhuyinRowHeight = dp(mode.keyHeightDp)
        for (row in zhuyinRows) {
            row.layoutParams = row.layoutParams.apply { height = zhuyinRowHeight }
        }
        val symHeight = dp((mode.keyHeightDp * 0.88f).toInt())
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
        dismissSymbolPopup()
        panelZhuyin?.visibility = if (mode == KeyboardMode.ZHUYIN) View.VISIBLE else View.GONE
        panelSymbols?.visibility = if (mode == KeyboardMode.SYMBOLS) View.VISIBLE else View.GONE
        panelAbc?.visibility = if (mode == KeyboardMode.ABC) View.VISIBLE else View.GONE
        renderBars()
    }

    private fun onDigitKeyTapped(digit: Char) {
        if (inputTokens.size >= MAX_COMPOSING_TOKENS) return
        inputTokens.add(InputToken.Digit(digit))
        activeTone = ZhuyinTone.ANY
        lockedReading = null
        refreshCandidatesAndComposing()
    }

    private fun onExactSymbolChosen(symbol: Char) {
        if (inputTokens.size >= MAX_COMPOSING_TOKENS) return
        inputTokens.add(InputToken.ExactSymbol(symbol))
        activeTone = ZhuyinTone.ANY
        lockedReading = null
        refreshCandidatesAndComposing()
    }

    private fun onToneKeyTapped(tone: ZhuyinTone) {
        if (inputTokens.isEmpty()) {
            tone.mark?.let { currentInputConnection?.commitText(it.toString(), 1) }
            return
        }
        activeTone = if (activeTone == tone) ZhuyinTone.ANY else tone
        lockedReading = null
        refreshCandidatesAndComposing()
    }

    private fun onZhuyinSpaceTapped() {
        if (inputTokens.isEmpty()) {
            currentInputConnection?.commitText(" ", 1)
            return
        }

        // First press of space while composing without an explicit tone filter:
        // filter to 1st tone if both 1st tone and other tones exist; otherwise commit top candidate.
        val hasMultipleTones = lastQueryResult.candidates.any { it.entry.lastTone != ZhuyinTone.FIRST }
        if (activeTone == ZhuyinTone.ANY &&
            lockedReading == null &&
            lastQueryResult.hasFirstToneMatches &&
            hasMultipleTones
        ) {
            activeTone = ZhuyinTone.FIRST
            refreshCandidatesAndComposing()
            return
        }

        commitComposingTopIfNeeded()
    }

    private fun onEnterKeyTapped() {
        if (inputTokens.isNotEmpty()) {
            commitComposingTopIfNeeded()
            return
        }

        val ic = currentInputConnection ?: return
        val editorInfo = currentInputEditorInfo
        val isMultiLine = editorInfo != null &&
            (editorInfo.inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0
        val actionId = editorInfo?.imeOptions?.and(EditorInfo.IME_MASK_ACTION)
            ?: EditorInfo.IME_ACTION_NONE

        if (!isMultiLine &&
            actionId != EditorInfo.IME_ACTION_NONE &&
            actionId != EditorInfo.IME_ACTION_UNSPECIFIED
        ) {
            ic.performEditorAction(actionId)
        } else {
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachRepeatableBackspace(view: View) {
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    performKeyFeedback(v, false)
                    handleBackspaceStep()
                    startContinuousDelete(v)
                    true
                }

                MotionEvent.ACTION_UP -> {
                    v.isPressed = false
                    stopContinuousDelete()
                    v.performClick()
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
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
        if (activeTone != ZhuyinTone.ANY) {
            activeTone = ZhuyinTone.ANY
            lockedReading = null
            refreshCandidatesAndComposing()
            return
        }
        if (inputTokens.isNotEmpty()) {
            inputTokens.removeAt(inputTokens.lastIndex)
            lockedReading = null
            if (inputTokens.isEmpty()) {
                clearComposingState(updateConnection = true)
            } else {
                refreshCandidatesAndComposing()
            }
            return
        }
        val ic = currentInputConnection ?: return
        val selected = ic.getSelectedText(0)
        if (!selected.isNullOrEmpty()) {
            ic.commitText("", 1)
        } else {
            ic.deleteSurroundingText(1, 0)
        }
    }

    private fun showSymbolPickerPopup(anchor: View, digit: Char) {
        val symbols = ZhuyinLayout.KEY_TO_SYMBOLS[digit] ?: return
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
        popup.showAsDropDown(anchor, xOffset, yOffset)
        symbolPopup = popup
    }

    private fun dismissSymbolPopup() {
        symbolPopup?.dismiss()
        symbolPopup = null
    }

    private fun refreshCandidatesAndComposing() {
        if (inputTokens.isEmpty()) {
            clearComposingState(updateConnection = true)
            return
        }

        val result = engine.query(
            tokens = inputTokens,
            toneFilter = activeTone,
            lockedReading = lockedReading,
            maxResults = 80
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

        updateToneAndSpaceVisuals()
        renderBars()
    }

    private fun commitCandidate(candidate: Candidate) {
        currentInputConnection?.commitText(candidate.entry.word, 1)
        engine.recordSelection(candidate.entry)
        clearComposingState(updateConnection = false)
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
        activeTone = ZhuyinTone.ANY
        lockedReading = null
        lastQueryResult = QueryResult(emptyList(), emptyList(), false)
        if (updateConnection) {
            currentInputConnection?.setComposingText("", 1)
            currentInputConnection?.finishComposingText()
        }
        updateToneAndSpaceVisuals()
        renderBars()
    }

    private fun buildRawTokenDisplay(): String {
        val sb = StringBuilder(inputTokens.size + 1)
        for (token in inputTokens) {
            sb.append(token.displayText)
        }
        activeTone.mark?.let { sb.append(it) }
        return sb.toString()
    }

    private fun updateToneAndSpaceVisuals() {
        val ctx = themedContext ?: this
        val toneButtons = listOf(
            btnTone2 to ZhuyinTone.SECOND,
            btnTone3 to ZhuyinTone.THIRD,
            btnTone4 to ZhuyinTone.FOURTH,
            btnTone5 to ZhuyinTone.NEUTRAL
        )
        for ((btn, tone) in toneButtons) {
            if (btn == null) continue
            val selected = inputTokens.isNotEmpty() && activeTone == tone
            btn.isSelected = selected
            btn.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    if (selected) R.color.kb_accent_text else R.color.kb_func_text
                )
            )
        }

        keySpace?.let { space ->
            val tone1Selected = inputTokens.isNotEmpty() && activeTone == ZhuyinTone.FIRST
            space.isSelected = tone1Selected
            space.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    if (tone1Selected) R.color.kb_accent_text else R.color.kb_func_text
                )
            )
            space.text = when {
                inputTokens.isEmpty() -> getString(R.string.key_space)
                tone1Selected -> "一聲·確認"
                else -> getString(R.string.key_space_tone1)
            }
        }
    }

    private fun renderBars() {
        val ctx = themedContext ?: return
        val readingsBox = containerReadings ?: return
        val candidatesBox = containerCandidates ?: return

        readingsBox.removeAllViews()
        candidatesBox.removeAllViews()

        if (inputTokens.isEmpty()) {
            val hintLabel = TextView(ctx).apply {
                text = when (currentMode) {
                    KeyboardMode.ZHUYIN -> "九宮格注音 · 單擊模糊連打 · 長按精準選符"
                    KeyboardMode.SYMBOLS -> "123 數字與符號模式"
                    KeyboardMode.ABC -> "ABC 英文模式"
                }
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(ContextCompat.getColor(ctx, R.color.kb_key_subtext))
                setPadding(dp(6), 0, dp(6), 0)
            }
            readingsBox.addView(hintLabel)

            // Quick full-width punctuation bar when not composing
            for (punct in ZhuyinLayout.QUICK_PUNCTUATIONS) {
                val chip = TextView(ctx).apply {
                    text = punct
                    gravity = Gravity.CENTER
                    isClickable = true
                    isFocusable = true
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                    setTextColor(ContextCompat.getColor(ctx, R.color.kb_key_text))
                    setBackgroundResource(R.drawable.bg_chip_candidate)
                    setPadding(dp(12), dp(4), dp(12), dp(4))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        dp(34)
                    ).apply {
                        marginEnd = dp(6)
                    }
                    setOnClickListener { v ->
                        performKeyFeedback(v, false)
                        currentInputConnection?.commitText(punct, 1)
                    }
                }
                candidatesBox.addView(chip)
            }
            scrollReadings?.scrollTo(0, 0)
            scrollCandidates?.scrollTo(0, 0)
            return
        }

        // Upper bar: raw token indicator + clickable reading filter chips
        val rawBadge = TextView(ctx).apply {
            val toneTag = if (activeTone == ZhuyinTone.FIRST) " [一聲]" else ""
            text = "${buildRawTokenDisplay()}$toneTag"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(ContextCompat.getColor(ctx, R.color.kb_key_subtext))
            setPadding(dp(4), 0, dp(8), 0)
        }
        readingsBox.addView(rawBadge)

        for (reading in lastQueryResult.readings) {
            val isLocked = reading == lockedReading
            val chip = TextView(ctx).apply {
                text = reading
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                isSelected = isLocked
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(
                    ContextCompat.getColor(
                        ctx,
                        if (isLocked) R.color.kb_chip_selected_text else R.color.kb_chip_text
                    )
                )
                setBackgroundResource(R.drawable.bg_chip_reading)
                setPadding(dp(10), dp(3), dp(10), dp(3))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(26)
                ).apply {
                    marginEnd = dp(6)
                }
                setOnClickListener { v ->
                    performKeyFeedback(v, false)
                    lockedReading = if (lockedReading == reading) null else reading
                    refreshCandidatesAndComposing()
                }
            }
            readingsBox.addView(chip)
        }

        // Lower bar: horizontally scrollable candidate word chips
        if (lastQueryResult.candidates.isEmpty()) {
            val emptyHint = TextView(ctx).apply {
                text = "無符合候選字（可按「清除」或調整聲調）"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(ContextCompat.getColor(ctx, R.color.kb_key_subtext))
                setPadding(dp(8), 0, dp(8), 0)
            }
            candidatesBox.addView(emptyHint)
        } else {
            for (candidate in lastQueryResult.candidates) {
                val chip = TextView(ctx).apply {
                    text = candidate.entry.word
                    gravity = Gravity.CENTER
                    isClickable = true
                    isFocusable = true
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                    setTextColor(ContextCompat.getColor(ctx, R.color.kb_key_text))
                    setBackgroundResource(R.drawable.bg_chip_candidate)
                    setPadding(dp(14), dp(4), dp(14), dp(4))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        dp(34)
                    ).apply {
                        marginEnd = dp(6)
                    }
                    setOnClickListener { v ->
                        performKeyFeedback(v, false)
                        commitCandidate(candidate)
                    }
                }
                candidatesBox.addView(chip)
            }
        }

        scrollReadings?.scrollTo(0, 0)
        scrollCandidates?.scrollTo(0, 0)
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
        private const val MAX_COMPOSING_TOKENS = 24
        private const val REPEAT_DELETE_INITIAL_DELAY_MS = 420L
        private const val REPEAT_DELETE_INTERVAL_MS = 70L
    }
}
