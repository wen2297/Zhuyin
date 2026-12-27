package com.zhuyin9grid.ime

import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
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

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: ImePreferences
    private lateinit var tvImeStatus: TextView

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
        tvImeStatus = findViewById(R.id.tv_ime_status)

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
        val toggleKeycapStyle = findViewById<MaterialButtonToggleGroup>(R.id.toggle_keycap_style)
        val switchFiveTone = findViewById<MaterialSwitch>(R.id.switch_five_tone)
        val switchAutoSegment = findViewById<MaterialSwitch>(R.id.switch_auto_segment)

        toggleKeycapStyle.check(
            if (prefs.keyCapStyle == KeyCapStyle.SINGLE_LINE) {
                R.id.btn_keycap_single
            } else {
                R.id.btn_keycap_grid
            }
        )
        toggleKeycapStyle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            prefs.keyCapStyle = if (checkedId == R.id.btn_keycap_single) {
                KeyCapStyle.SINGLE_LINE
            } else {
                KeyCapStyle.GRID_2X2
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
            ?: R.id.rb_layout_traditional
        radioGroup.check(initialCheckedId)

        radioGroup.setOnCheckedChangeListener { _, checkedId ->
            val selected = buttonPresetPairs.firstOrNull { it.first == checkedId }?.second ?: return@setOnCheckedChangeListener
            prefs.layoutPreset = selected
        }
    }

    override fun onResume() {
        super.onResume()
        updateImeStatus()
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
}
