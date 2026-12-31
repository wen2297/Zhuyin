package com.zhuyin9grid.ime

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.radiobutton.MaterialRadioButton
import com.google.android.material.slider.Slider
import java.nio.charset.StandardCharsets

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: ImePreferences
    private lateinit var userDictStore: UserDictionaryStore
    private lateinit var tvImeStatus: TextView
    private lateinit var tvDictStatus: TextView
    private lateinit var tvLexiconStats: TextView
    private var tvLatencyReport: TextView? = null
    private val dictStatusListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == ImePreferences.KEY_DICT_LOADED_COUNT || key == ImePreferences.KEY_DICT_LAST_ERROR) {
                runOnUiThread { updateDictStatus() }
            }
        }
    private lateinit var tvLexiconActionStatus: TextView
    private lateinit var btnToggleLexiconList: MaterialButton
    private lateinit var containerLexiconExpanded: LinearLayout
    private lateinit var etLexiconSearch: EditText
    private lateinit var containerLexiconList: LinearLayout
    private lateinit var btnLoadMoreLexicon: MaterialButton
    private var toggleInputMode: MaterialButtonToggleGroup? = null

    private var isLexiconExpanded: Boolean = false
    private var lexiconSearchQuery: String = ""
    private var lexiconDisplayLimit: Int = LEXICON_PAGE_SIZE

    private val exportJsonLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri: Uri? ->
        if (uri != null) {
            handleExportToUri(uri)
        }
    }

    private val importJsonLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            handleImportFromUri(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)

        val isLightMode =
            (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) !=
                Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = isLightMode
            isAppearanceLightNavigationBars = isLightMode
        }

        val scrollView = findViewById<ScrollView>(R.id.main_scroll_view)
        val baseLeft = scrollView.paddingLeft
        val baseTop = scrollView.paddingTop
        val baseRight = scrollView.paddingRight
        val baseBottom = scrollView.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(scrollView) { v, windowInsets ->
            val topInsets = windowInsets.getInsets(
                WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val bottomInsets = windowInsets.getInsets(
                WindowInsetsCompat.Type.navigationBars() or WindowInsetsCompat.Type.ime()
            )
            v.setPadding(
                baseLeft + topInsets.left,
                baseTop + topInsets.top,
                baseRight + topInsets.right,
                baseBottom + bottomInsets.bottom
            )
            windowInsets
        }
        ViewCompat.requestApplyInsets(scrollView)

        prefs = ImePreferences(this)

        // Voice dictation permission route: the IME service cannot ask
        // for runtime permissions, so it opens this activity with the
        // flag; recognition itself is on-device only and audio is never
        // saved or uploaded (the app has no INTERNET permission).
        if (intent?.getBooleanExtra(EXTRA_REQUEST_MIC, false) == true &&
            checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(android.Manifest.permission.RECORD_AUDIO), REQ_MIC
            )
        }
        userDictStore = ZhuyinEngineHolder.getUserStore(this)
        tvImeStatus = findViewById(R.id.tv_ime_status)
        tvDictStatus = findViewById(R.id.tv_dict_status)
        prefs.registerOnPreferenceChangeListener(dictStatusListener)
        Thread {
            val store = ZhuyinEngineHolder.getDictStore(this)
            if (store.ensureDatabaseReady()) {
                prefs.dictLoadedCount = store.totalCount()
                prefs.dictLastError = store.lastError
            } else {
                prefs.dictLoadedCount = 0
                prefs.dictLastError = store.lastError ?: "SQLite 初始化失敗"
            }
        }.start()
        tvLexiconStats = findViewById(R.id.tv_lexicon_stats)
        tvLexiconActionStatus = findViewById(R.id.tv_lexicon_action_status)
        btnToggleLexiconList = findViewById(R.id.btn_toggle_lexicon_list)
        containerLexiconExpanded = findViewById(R.id.container_lexicon_expanded)
        etLexiconSearch = findViewById(R.id.et_lexicon_search)
        containerLexiconList = findViewById(R.id.container_lexicon_list)
        btnLoadMoreLexicon = findViewById(R.id.btn_load_more_lexicon)

        val btnEnableIme = findViewById<MaterialButton>(R.id.btn_enable_ime)
        val btnSwitchIme = findViewById<MaterialButton>(R.id.btn_switch_ime)
        val switchHaptic = findViewById<MaterialSwitch>(R.id.switch_haptic)
        val toggleHeight = findViewById<MaterialButtonToggleGroup>(R.id.toggle_keyboard_height)
        val sliderBottomInset = findViewById<Slider>(R.id.slider_bottom_inset)
        val tvBottomInsetValue = findViewById<TextView>(R.id.tv_bottom_inset_value)
        val etTestInput = findViewById<EditText>(R.id.et_test_input)
        val btnClearTest = findViewById<MaterialButton>(R.id.btn_clear_test)

        setupThemeSection()
        setupInputBehaviorSection()
        setupLayoutPresetSection()
        setupLexiconBackupSection()
        setupDiagnosticsSection()
        setupAdvancedSection()

        btnEnableIme.setOnClickListener {
            startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
        }

        btnSwitchIme.setOnClickListener {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showInputMethodPicker()
        }

        switchHaptic.isChecked = prefs.hapticEnabled
        switchHaptic.setOnCheckedChangeListener { _, isChecked ->
            prefs.hapticEnabled = isChecked
        }

        val toggleSpacebarMode = findViewById<MaterialButtonToggleGroup>(R.id.toggle_spacebar_swipe_mode)
        val initialSpacebarId = when (prefs.spacebarSwipeMode) {
            SpacebarSwipeMode.SWITCH_LANGUAGE -> R.id.btn_spacebar_lang
            SpacebarSwipeMode.CURSOR_SCRUB -> R.id.btn_spacebar_cursor
            SpacebarSwipeMode.BOTH_LONG_PRESS -> R.id.btn_spacebar_both
        }
        toggleSpacebarMode.check(initialSpacebarId)
        toggleSpacebarMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            prefs.spacebarSwipeMode = when (checkedId) {
                R.id.btn_spacebar_cursor -> SpacebarSwipeMode.CURSOR_SCRUB
                R.id.btn_spacebar_both -> SpacebarSwipeMode.BOTH_LONG_PRESS
                else -> SpacebarSwipeMode.SWITCH_LANGUAGE
            }
        }

        val initialHeightButtonId = when (prefs.keyboardHeightMode) {
            KeyboardHeightMode.COMPACT -> R.id.btn_height_compact
            KeyboardHeightMode.NORMAL -> R.id.btn_height_normal
            KeyboardHeightMode.TALL -> R.id.btn_height_tall
        }
        toggleHeight.check(initialHeightButtonId)
        toggleHeight.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            prefs.keyboardHeightMode = when (checkedId) {
                R.id.btn_height_compact -> KeyboardHeightMode.COMPACT
                R.id.btn_height_tall -> KeyboardHeightMode.TALL
                else -> KeyboardHeightMode.NORMAL
            }
        }

        val initialExtraDp = (prefs.extraBottomPaddingDp / 4) * 4
        sliderBottomInset.value = initialExtraDp.toFloat()
        tvBottomInsetValue.text = getString(R.string.bottom_inset_value_format, initialExtraDp)
        sliderBottomInset.addOnChangeListener { _, value, _ ->
            val dpVal = value.toInt()
            prefs.extraBottomPaddingDp = dpVal
            tvBottomInsetValue.text = getString(R.string.bottom_inset_value_format, dpVal)
        }

        btnClearTest.setOnClickListener {
            etTestInput.text?.clear()
        }

        updateImeStatus()
    }

    private fun setupDiagnosticsSection() {
        tvLatencyReport = findViewById(R.id.tv_latency_report)
        val switchLatency = findViewById<MaterialSwitch>(R.id.switch_latency_diagnostics)
        switchLatency.isChecked = prefs.latencyDiagnosticsEnabled
        LatencyRecorder.enabled = prefs.latencyDiagnosticsEnabled
        switchLatency.setOnCheckedChangeListener { _, isChecked ->
            prefs.latencyDiagnosticsEnabled = isChecked
            LatencyRecorder.enabled = isChecked
            if (!isChecked) LatencyRecorder.clear()
            refreshLatencyReport()
        }
        findViewById<MaterialButton>(R.id.btn_copy_latency).setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            clipboard?.setPrimaryClip(
                ClipData.newPlainText("Zhuyin latency", LatencyRecorder.buildReport())
            )
            Toast.makeText(this, R.string.latency_copied, Toast.LENGTH_SHORT).show()
        }
        findViewById<MaterialButton>(R.id.btn_clear_latency).setOnClickListener {
            LatencyRecorder.clear()
            refreshLatencyReport()
            Toast.makeText(this, R.string.latency_cleared, Toast.LENGTH_SHORT).show()
        }
        refreshLatencyReport()
    }

    private fun setupAdvancedSection() {
        val container = findViewById<LinearLayout>(R.id.container_advanced_expanded)
        val arrow = findViewById<ImageView>(R.id.iv_advanced_arrow)
        findViewById<LinearLayout>(R.id.row_advanced_header).setOnClickListener {
            val expand = container.visibility != View.VISIBLE
            container.visibility = if (expand) View.VISIBLE else View.GONE
            arrow.setImageResource(
                if (expand) R.drawable.ic_expand_less else R.drawable.ic_expand_more
            )
        }
    }

    private fun refreshLatencyReport() {
        tvLatencyReport?.text = LatencyRecorder.buildReport()
    }

    private fun setupThemeSection() {
        val radioGroup = findViewById<RadioGroup>(R.id.radio_group_theme)
        val themePairs = listOf(
            R.id.rb_theme_dynamic to KeyboardThemePreset.DYNAMIC,
            R.id.rb_theme_gboard_light to KeyboardThemePreset.GBOARD_LIGHT,
            R.id.rb_theme_warm_blush to KeyboardThemePreset.WARM_BLUSH,
            R.id.rb_theme_amoled to KeyboardThemePreset.AMOLED_BLACK
        )

        for ((id, theme) in themePairs) {
            findViewById<MaterialRadioButton>(id).text = "${theme.displayName}\n${theme.subtitle}"
        }

        val initialId = themePairs.firstOrNull { it.second == prefs.themePreset }?.first
            ?: R.id.rb_theme_dynamic
        radioGroup.check(initialId)

        radioGroup.setOnCheckedChangeListener { _, checkedId ->
            val selected = themePairs.firstOrNull { it.first == checkedId }?.second ?: return@setOnCheckedChangeListener
            prefs.themePreset = selected
        }
    }

    private fun setupInputBehaviorSection() {
        val toggleFontSize = findViewById<MaterialButtonToggleGroup>(R.id.toggle_key_font_size)
        val switchFiveTone = findViewById<MaterialSwitch>(R.id.switch_five_tone)
        val switchAutoSegment = findViewById<MaterialSwitch>(R.id.switch_auto_segment)

        val initialFontId = when (prefs.keyFontSizeMode) {
            KeyFontSizeMode.SMALL -> R.id.btn_font_small
            KeyFontSizeMode.MEDIUM -> R.id.btn_font_medium
            KeyFontSizeMode.LARGE -> R.id.btn_font_large
        }
        toggleFontSize.check(initialFontId)
        toggleFontSize.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            prefs.keyFontSizeMode = when (checkedId) {
                R.id.btn_font_small -> KeyFontSizeMode.SMALL
                R.id.btn_font_large -> KeyFontSizeMode.LARGE
                else -> KeyFontSizeMode.MEDIUM
            }
        }

        switchFiveTone.isChecked = prefs.showFiveToneBar
        switchFiveTone.setOnCheckedChangeListener { _, isChecked ->
            prefs.showFiveToneBar = isChecked
        }

        switchAutoSegment.isChecked = prefs.autoSegment
        switchAutoSegment.setOnCheckedChangeListener { _, isChecked ->
            prefs.autoSegment = isChecked
        }

        val switchUndoCommit = findViewById<MaterialSwitch>(R.id.switch_undo_commit_backspace)
        switchUndoCommit.isChecked = prefs.undoCommitOnBackspace
        switchUndoCommit.setOnCheckedChangeListener { _, isChecked ->
            prefs.undoCommitOnBackspace = isChecked
        }

        val switch41KeyAbbr = findViewById<MaterialSwitch>(R.id.switch_41key_abbreviation)
        switch41KeyAbbr.isChecked = prefs.enable41KeyAbbreviation
        switch41KeyAbbr.setOnCheckedChangeListener { _, isChecked ->
            prefs.enable41KeyAbbreviation = isChecked
        }

        val switchNextWordAssoc = findViewById<MaterialSwitch>(R.id.switch_next_word_assoc)
        switchNextWordAssoc.isChecked = prefs.showNextWordAssociations
        switchNextWordAssoc.setOnCheckedChangeListener { _, isChecked ->
            prefs.showNextWordAssociations = isChecked
        }

        val switchSwipeInput = findViewById<MaterialSwitch>(R.id.switch_swipe_input)
        switchSwipeInput.isChecked = prefs.swipeInputEnabled
        switchSwipeInput.setOnCheckedChangeListener { _, isChecked ->
            prefs.swipeInputEnabled = isChecked
        }

        val switchFuzzyCorrection = findViewById<MaterialSwitch>(R.id.switch_fuzzy_correction)
        switchFuzzyCorrection.isChecked = prefs.fuzzyCorrectionEnabled
        switchFuzzyCorrection.setOnCheckedChangeListener { _, isChecked ->
            prefs.fuzzyCorrectionEnabled = isChecked
        }

        val switchAdaptiveHitbox = findViewById<MaterialSwitch>(R.id.switch_adaptive_hitbox)
        switchAdaptiveHitbox.isChecked = prefs.adaptiveHitboxEnabled
        switchAdaptiveHitbox.setOnCheckedChangeListener { _, isChecked ->
            prefs.adaptiveHitboxEnabled = isChecked
        }

        val switchTouchOffset = findViewById<MaterialSwitch>(R.id.switch_touch_offset_calibration)
        switchTouchOffset.isChecked = prefs.touchOffsetCalibrationEnabled
        switchTouchOffset.setOnCheckedChangeListener { _, isChecked ->
            prefs.touchOffsetCalibrationEnabled = isChecked
        }

        findViewById<MaterialButton>(R.id.btn_reset_touch_offset).setOnClickListener {
            ZhuyinEngineHolder.getTouchOffsetCalibrator(this).reset()
            Toast.makeText(this, getString(R.string.touch_offset_reset_done), Toast.LENGTH_SHORT).show()
        }

        val sliderHitboxInset = findViewById<Slider>(R.id.slider_hitbox_inset)
        val tvHitboxInsetValue = findViewById<TextView>(R.id.tv_hitbox_inset_value)
        val initialInsetPct = prefs.hitboxInsetPercent
        sliderHitboxInset.value = initialInsetPct.toFloat()
        tvHitboxInsetValue.text = getString(R.string.hitbox_inset_value_format, initialInsetPct)
        sliderHitboxInset.addOnChangeListener { _, value, _ ->
            val pct = value.toInt().coerceIn(0, ImePreferences.MAX_HITBOX_INSET_PERCENT)
            prefs.hitboxInsetPercent = pct
            tvHitboxInsetValue.text = getString(R.string.hitbox_inset_value_format, pct)
        }

        val modeToggle = findViewById<MaterialButtonToggleGroup>(R.id.toggle_input_keyboard_mode)
        toggleInputMode = modeToggle
        val initialModeId = when (prefs.inputKeyboardMode) {
            InputKeyboardMode.NINE_GRID -> R.id.btn_mode_9grid
            InputKeyboardMode.FULL_41 -> R.id.btn_mode_41full
        }
        modeToggle.check(initialModeId)
        modeToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            prefs.inputKeyboardMode = when (checkedId) {
                R.id.btn_mode_41full -> InputKeyboardMode.FULL_41
                else -> InputKeyboardMode.NINE_GRID
            }
        }
    }

    private fun setupLayoutPresetSection() {
        val radioGroup = findViewById<RadioGroup>(R.id.radio_group_layout_preset)
        val buttonPresetPairs = listOf(
            R.id.rb_layout_ultra_low to ZhuyinLayoutPreset.ULTRA_LOW_COLLISION_11,
            R.id.rb_layout_traditional to ZhuyinLayoutPreset.TRADITIONAL_10,
            R.id.rb_layout_htc to ZhuyinLayoutPreset.HTC_TOUCHPAL_11,
            R.id.rb_layout_light to ZhuyinLayoutPreset.IMPROVED_11_LIGHT,
            R.id.rb_layout_medium to ZhuyinLayoutPreset.IMPROVED_11_MEDIUM,
            R.id.rb_layout_samsung to ZhuyinLayoutPreset.SAMSUNG_10
        )

        for ((id, preset) in buttonPresetPairs) {
            findViewById<MaterialRadioButton>(id).text = "${preset.displayName}\n${preset.subtitle}"
        }

        val initialCheckedId = buttonPresetPairs.firstOrNull { it.second == prefs.layoutPreset }?.first
            ?: R.id.rb_layout_htc
        radioGroup.check(initialCheckedId)

        radioGroup.setOnCheckedChangeListener { _, checkedId ->
            val selected = buttonPresetPairs.firstOrNull { it.first == checkedId }?.second ?: return@setOnCheckedChangeListener
            prefs.layoutPreset = selected
        }
    }

    private fun setupLexiconBackupSection() {
        val etCode = findViewById<EditText>(R.id.et_custom_code)
        val etPhrase = findViewById<EditText>(R.id.et_custom_phrase)
        val btnAdd = findViewById<MaterialButton>(R.id.btn_add_phrase)
        val btnExport = findViewById<MaterialButton>(R.id.btn_export_json)
        val btnImport = findViewById<MaterialButton>(R.id.btn_import_json)

        btnAdd.setOnClickListener {
            val code = etCode.text?.toString()?.trim().orEmpty()
            val phrase = etPhrase.text?.toString()?.trim().orEmpty()
            if (code.isNotEmpty() && phrase.isNotEmpty()) {
                userDictStore.addCustomPhrase(code, phrase)
                etCode.text?.clear()
                etPhrase.text?.clear()
                showLexiconStatus("已新增常用短語：$code → $phrase")
                refreshLexiconUi()
            }
        }

        btnExport.setOnClickListener {
            exportJsonLauncher.launch(UserDictionaryStore.DEFAULT_EXPORT_FILENAME)
        }

        btnImport.setOnClickListener {
            importJsonLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
        }

        findViewById<MaterialButton>(R.id.btn_request_cloud_backup).setOnClickListener {
            userDictStore.flushPendingSave()
            prefs.requestGoogleCloudBackup()
            showLexiconStatus(getString(R.string.lexicon_cloud_backup_scheduled))
        }

        findViewById<MaterialButton>(R.id.btn_clear_learning).setOnClickListener {
            userDictStore.clearAllLearning()
            showLexiconStatus(getString(R.string.lexicon_cleared))
            refreshLexiconUi()
        }

        btnToggleLexiconList.setOnClickListener {
            isLexiconExpanded = !isLexiconExpanded
            containerLexiconExpanded.visibility = if (isLexiconExpanded) View.VISIBLE else View.GONE
            btnToggleLexiconList.setText(
                if (isLexiconExpanded) R.string.btn_collapse_lexicon else R.string.btn_expand_lexicon
            )
            if (isLexiconExpanded) {
                refreshLexiconUi()
            }
        }

        etLexiconSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                lexiconSearchQuery = s?.toString()?.trim().orEmpty()
                lexiconDisplayLimit = LEXICON_PAGE_SIZE
                if (isLexiconExpanded) {
                    refreshLexiconUi()
                }
            }
        })

        btnLoadMoreLexicon.setOnClickListener {
            lexiconDisplayLimit += LEXICON_PAGE_SIZE
            refreshLexiconUi()
        }

        containerLexiconExpanded.visibility = View.GONE
        btnToggleLexiconList.setText(R.string.btn_expand_lexicon)
        refreshLexiconUi()
    }

    private fun handleExportToUri(uri: Uri) {
        runCatching {
            userDictStore.reloadFromDisk()
            val json = userDictStore.exportToJson()
            contentResolver.openOutputStream(uri)?.use { out ->
                out.write(json.toByteArray(StandardCharsets.UTF_8))
            } ?: error("無法寫入目標檔案")
            showLexiconStatus(getString(R.string.lexicon_export_success, userDictStore.totalRecordCount()))
        }.onFailure { err ->
            showLexiconStatus(getString(R.string.lexicon_export_failed, err.localizedMessage ?: "未知錯誤"))
        }
    }

    private fun handleImportFromUri(uri: Uri) {
        runCatching {
            val json = contentResolver.openInputStream(uri)?.use { input ->
                input.readBytes().toString(StandardCharsets.UTF_8)
            } ?: error("無法讀取所選檔案")
            val summary = userDictStore.importFromJson(json)
            showLexiconStatus(
                getString(
                    R.string.lexicon_import_success,
                    summary.addedOrUpdatedUnigrams,
                    summary.addedOrUpdatedBigrams,
                    summary.addedCustomPhrases
                )
            )
            refreshLexiconUi()
        }.onFailure { err ->
            showLexiconStatus(getString(R.string.lexicon_import_failed, err.localizedMessage ?: "JSON 格式錯誤"))
        }
    }

    private fun showLexiconStatus(msg: String) {
        tvLexiconActionStatus.text = msg
        tvLexiconActionStatus.visibility = View.VISIBLE
    }

    private data class DisplayLexiconEntry(
        val title: String,
        val badge: String,
        val onDelete: () -> Unit
    )

    private fun refreshLexiconUi() {
        userDictStore.reloadFromDisk()
        tvLexiconStats.text = getString(
            R.string.lexicon_stats_format,
            userDictStore.totalLearnedWordCount(),
            userDictStore.totalBigramCount(),
            userDictStore.totalCustomPhraseCount()
        )

        if (!isLexiconExpanded) return

        containerLexiconList.removeAllViews()
        val query = lexiconSearchQuery.lowercase()
        val allItems = ArrayList<DisplayLexiconEntry>()

        for (item in userDictStore.getCustomPhrases()) {
            if (query.isEmpty() ||
                item.phrase.lowercase().contains(query) ||
                item.code.lowercase().contains(query)
            ) {
                allItems.add(
                    DisplayLexiconEntry(
                        title = "${item.phrase}  (${item.code})",
                        badge = "自訂",
                        onDelete = {
                            userDictStore.removeCustomPhrase(item.code, item.phrase)
                            refreshLexiconUi()
                        }
                    )
                )
            }
        }

        val maxFetch = (lexiconDisplayLimit + 1).coerceAtLeast(userDictStore.totalLearnedWordCount().coerceAtLeast(100))
        for (item in userDictStore.getTopLearnedWords(limit = maxFetch)) {
            if (query.isEmpty() ||
                item.word.lowercase().contains(query) ||
                item.zhuyin.lowercase().contains(query)
            ) {
                allItems.add(
                    DisplayLexiconEntry(
                        title = "${item.word}  (${item.zhuyin})",
                        badge = "${item.count}次",
                        onDelete = {
                            userDictStore.removeLearnedWord(item.word, item.zhuyin)
                            refreshLexiconUi()
                        }
                    )
                )
            }
        }

        if (allItems.isEmpty()) {
            btnLoadMoreLexicon.visibility = View.GONE
            val emptyTv = TextView(this).apply {
                text = getString(
                    if (query.isNotEmpty()) R.string.lexicon_no_search_results else R.string.lexicon_empty_hint
                )
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.md_theme_on_surface_variant))
                setPadding(0, dp(4), 0, dp(4))
            }
            containerLexiconList.addView(emptyTv)
            return
        }

        val visibleCount = minOf(allItems.size, lexiconDisplayLimit)
        for (i in 0 until visibleCount) {
            val entry = allItems[i]
            containerLexiconList.addView(createLexiconRow(entry.title, entry.badge, entry.onDelete))
        }

        val remaining = allItems.size - visibleCount
        if (remaining > 0) {
            btnLoadMoreLexicon.text = getString(R.string.btn_load_more_lexicon, remaining)
            btnLoadMoreLexicon.visibility = View.VISIBLE
        } else {
            btnLoadMoreLexicon.visibility = View.GONE
        }
    }

    private fun createLexiconRow(title: String, badge: String, onDelete: () -> Unit): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(2)
                bottomMargin = dp(2)
            }
        }
        val tvTitle = TextView(this).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.md_theme_on_surface))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val tvBadge = TextView(this).apply {
            text = badge
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.md_theme_on_surface_variant))
            setPadding(dp(6), 0, dp(8), 0)
        }
        val btnDel = TextView(this).apply {
            text = getString(R.string.btn_delete_item)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.md_theme_primary))
            setPadding(dp(8), dp(6), dp(4), dp(6))
            isClickable = true
            isFocusable = true
            setOnClickListener { onDelete() }
        }
        row.addView(tvTitle)
        row.addView(tvBadge)
        row.addView(btnDel)
        return row
    }

    override fun onResume() {
        super.onResume()
        updateImeStatus()
        updateDictStatus()
        toggleInputMode?.check(
            when (prefs.inputKeyboardMode) {
                InputKeyboardMode.NINE_GRID -> R.id.btn_mode_9grid
                InputKeyboardMode.FULL_41 -> R.id.btn_mode_41full
            }
        )
        refreshLexiconUi()
        refreshLatencyReport()
    }

    override fun onDestroy() {
        prefs.unregisterOnPreferenceChangeListener(dictStatusListener)
        super.onDestroy()
    }

    private fun updateDictStatus() {
        val err = prefs.dictLastError
        val count = prefs.dictLoadedCount
        when {
            !err.isNullOrBlank() -> {
                tvDictStatus.text = getString(R.string.dict_status_error, err)
                tvDictStatus.isSelected = false
                tvDictStatus.setTextColor(ContextCompat.getColor(this, R.color.kb_chip_text))
            }
            count > 0 -> {
                tvDictStatus.text = getString(R.string.dict_status_loaded, count)
                tvDictStatus.isSelected = true
                tvDictStatus.setTextColor(ContextCompat.getColor(this, R.color.kb_chip_selected_text))
            }
            else -> {
                tvDictStatus.text = getString(R.string.dict_status_loading)
                tvDictStatus.isSelected = false
                tvDictStatus.setTextColor(ContextCompat.getColor(this, R.color.kb_chip_text))
            }
        }
    }

    private fun updateImeStatus() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
        val enabled = imm?.enabledInputMethodList?.any {
            it.packageName == packageName
        } == true

        if (enabled) {
            tvImeStatus.setText(R.string.ime_status_enabled)
            tvImeStatus.isSelected = true
            tvImeStatus.setTextColor(ContextCompat.getColor(this, R.color.kb_chip_selected_text))
        } else {
            tvImeStatus.setText(R.string.ime_status_disabled)
            tvImeStatus.isSelected = false
            tvImeStatus.setTextColor(ContextCompat.getColor(this, R.color.kb_chip_text))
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
        private const val LEXICON_PAGE_SIZE = 30
        const val EXTRA_REQUEST_MIC = "request_mic_permission"
        private const val REQ_MIC = 7101
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MIC) {
            val granted = grantResults.firstOrNull() ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
            android.widget.Toast.makeText(
                this,
                if (granted) {
                    "麥克風權限已開啟，回到輸入法按麥克風即可本機語音輸入"
                } else {
                    "麥克風權限未開啟，語音輸入無法使用（打字不受影響）"
                },
                android.widget.Toast.LENGTH_LONG
            ).show()
        }
    }
}
