package com.zhuyin9grid.ime

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import com.google.android.material.textfield.TextInputEditText

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: ImePreferences
    private lateinit var tvImeStatus: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = ImePreferences(this)
        tvImeStatus = findViewById(R.id.tv_ime_status)

        val btnEnableIme = findViewById<MaterialButton>(R.id.btn_enable_ime)
        val btnSwitchIme = findViewById<MaterialButton>(R.id.btn_switch_ime)
        val switchHaptic = findViewById<MaterialSwitch>(R.id.switch_haptic)
        val toggleHeight = findViewById<MaterialButtonToggleGroup>(R.id.toggle_keyboard_height)
        val sliderBottomInset = findViewById<Slider>(R.id.slider_bottom_inset)
        val tvBottomInsetValue = findViewById<TextView>(R.id.tv_bottom_inset_value)
        val etTestInput = findViewById<TextInputEditText>(R.id.et_test_input)
        val btnClearTest = findViewById<MaterialButton>(R.id.btn_clear_test)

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
