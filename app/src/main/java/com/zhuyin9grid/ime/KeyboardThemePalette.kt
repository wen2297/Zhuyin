package com.zhuyin9grid.ime

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils

enum class KeyboardThemePreset(
    val prefValue: String,
    val displayName: String,
    val subtitle: String
) {
    DYNAMIC(
        prefValue = "dynamic",
        displayName = "跟隨桌布 (Dynamic)",
        subtitle = "Android 12+ Material You 自動生成莫蘭迪柔和配色"
    ),
    GBOARD_LIGHT(
        prefValue = "gboard_light",
        displayName = "Gboard 淺灰白",
        subtitle = "經典柔和中性灰底與純白立體鍵帽"
    ),
    WARM_BLUSH(
        prefValue = "warm_blush",
        displayName = "柔和暖粉米",
        subtitle = "低飽和暖米玫瑰粉調，自然溫潤不刺眼"
    ),
    AMOLED_BLACK(
        prefValue = "amoled_black",
        displayName = "極簡純黑 (AMOLED)",
        subtitle = "深邃純黑底色與柔灰鍵帽，夜間省電護眼"
    );

    companion object {
        val DEFAULT: KeyboardThemePreset = DYNAMIC

        fun fromPrefValue(value: String?): KeyboardThemePreset =
            entries.firstOrNull { it.prefValue == value } ?: DEFAULT
    }
}

enum class KeyCapStyle(
    val prefValue: String,
    val displayName: String
) {
    GRID_2X2("grid_2x2", "2×2 雙行"),
    SINGLE_LINE("single_line", "單行寬鬆");

    companion object {
        val DEFAULT: KeyCapStyle = GRID_2X2

        fun fromPrefValue(value: String?): KeyCapStyle =
            entries.firstOrNull { it.prefValue == value } ?: DEFAULT
    }
}

data class KeyboardThemePalette(
    val isLight: Boolean,
    val keyboardBg: Int,
    val composingStripBg: Int,
    val keyPrimaryBg: Int,
    val keyPrimaryPressed: Int,
    val keyPrimaryShadow: Int,
    val keyPrimaryText: Int,
    val keyPrimarySubText: Int,
    val keyFuncBg: Int,
    val keyFuncPressed: Int,
    val keyFuncShadow: Int,
    val keyFuncText: Int,
    val keyFuncIconTint: Int,
    val keyAccentBg: Int,
    val keyAccentPressed: Int,
    val keyAccentShadow: Int,
    val keyAccentText: Int,
    val keyAccentIconTint: Int,
    val keySelectedBg: Int,
    val keySelectedText: Int,
    val toolbarIconTint: Int,
    val toolbarActiveBg: Int,
    val toolbarActiveTint: Int,
    val dividerColor: Int,
    val popupBg: Int,
    val popupBorder: Int,
    val rippleColor: Int
) {
    fun buildPrimaryKeyDrawable(cornerPx: Float, shadowPx: Int): Drawable =
        buildKeycapDrawable(
            fill = keyPrimaryBg,
            pressed = keyPrimaryPressed,
            shadow = keyPrimaryShadow,
            ripple = rippleColor,
            cornerPx = cornerPx,
            shadowPx = shadowPx
        )

    fun buildFunctionKeyDrawable(cornerPx: Float, shadowPx: Int): Drawable =
        buildKeycapDrawable(
            fill = keyFuncBg,
            pressed = keyFuncPressed,
            shadow = keyFuncShadow,
            ripple = rippleColor,
            cornerPx = cornerPx,
            shadowPx = shadowPx
        )

    fun buildSelectedKeyDrawable(cornerPx: Float, shadowPx: Int): Drawable =
        buildKeycapDrawable(
            fill = keySelectedBg,
            pressed = keyAccentBg,
            shadow = keyFuncShadow,
            ripple = rippleColor,
            cornerPx = cornerPx,
            shadowPx = shadowPx
        )

    fun buildAccentKeyDrawable(cornerPx: Float, shadowPx: Int): Drawable =
        buildKeycapDrawable(
            fill = keyAccentBg,
            pressed = keyAccentPressed,
            shadow = keyAccentShadow,
            ripple = ColorUtils.setAlphaComponent(keyAccentText, 0x38),
            cornerPx = cornerPx,
            shadowPx = shadowPx
        )

    fun buildToolbarButtonDrawable(active: Boolean, cornerPx: Float): Drawable {
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = cornerPx
            setColor(if (active) toolbarActiveBg else Color.TRANSPARENT)
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = cornerPx
            setColor(Color.WHITE)
        }
        return RippleDrawable(ColorStateList.valueOf(rippleColor), bg, mask)
    }

    fun buildChipDrawable(selected: Boolean, cornerPx: Float): Drawable {
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = cornerPx
            setColor(if (selected) keyAccentBg else keyFuncBg)
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = cornerPx
            setColor(Color.WHITE)
        }
        return RippleDrawable(ColorStateList.valueOf(rippleColor), bg, mask)
    }

    fun buildPopupContainerDrawable(cornerPx: Float, strokePx: Int): Drawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = cornerPx
            setColor(popupBg)
            if (strokePx > 0) {
                setStroke(strokePx, popupBorder)
            }
        }
    }

    fun buildFlickBubbleDrawable(cornerPx: Float): Drawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = cornerPx
            setColor(keyAccentBg)
        }
    }

    companion object {
        fun resolve(context: Context, preset: KeyboardThemePreset): KeyboardThemePalette {
            val isNight = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
            return when (preset) {
                KeyboardThemePreset.DYNAMIC -> resolveDynamic(context, isNight)
                KeyboardThemePreset.GBOARD_LIGHT -> gboardLight()
                KeyboardThemePreset.WARM_BLUSH -> warmBlush()
                KeyboardThemePreset.AMOLED_BLACK -> amoledBlack()
            }
        }

        private fun resolveDynamic(context: Context, isNight: Boolean): KeyboardThemePalette {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                return if (isNight) gboardDarkFallback() else gboardLight()
            }
            fun sysColor(resId: Int): Int = ContextCompat.getColor(context, resId)

            return if (!isNight) {
                val bg = sysColor(android.R.color.system_neutral2_100)
                val keyBg = sysColor(android.R.color.system_neutral1_0)
                val keyPressed = sysColor(android.R.color.system_neutral2_200)
                val shadow = ColorUtils.setAlphaComponent(sysColor(android.R.color.system_neutral2_400), 0x6E)
                val textPrimary = sysColor(android.R.color.system_neutral1_900)
                val textSub = sysColor(android.R.color.system_neutral2_600)
                val funcBg = sysColor(android.R.color.system_accent2_100)
                val funcPressed = sysColor(android.R.color.system_accent2_200)
                val funcShadow = ColorUtils.setAlphaComponent(sysColor(android.R.color.system_accent2_400), 0x5A)
                val funcText = sysColor(android.R.color.system_neutral1_800)
                val accentBg = sysColor(android.R.color.system_accent1_600)
                val accentPressed = sysColor(android.R.color.system_accent1_700)
                val accentShadow = ColorUtils.setAlphaComponent(sysColor(android.R.color.system_accent1_800), 0x60)
                val accentText = sysColor(android.R.color.system_neutral1_0)
                val selectedBg = sysColor(android.R.color.system_accent1_200)
                val selectedText = sysColor(android.R.color.system_accent1_900)
                KeyboardThemePalette(
                    isLight = true,
                    keyboardBg = bg,
                    composingStripBg = ColorUtils.blendARGB(bg, keyBg, 0.35f),
                    keyPrimaryBg = keyBg,
                    keyPrimaryPressed = keyPressed,
                    keyPrimaryShadow = shadow,
                    keyPrimaryText = textPrimary,
                    keyPrimarySubText = textSub,
                    keyFuncBg = funcBg,
                    keyFuncPressed = funcPressed,
                    keyFuncShadow = funcShadow,
                    keyFuncText = funcText,
                    keyFuncIconTint = funcText,
                    keyAccentBg = accentBg,
                    keyAccentPressed = accentPressed,
                    keyAccentShadow = accentShadow,
                    keyAccentText = accentText,
                    keyAccentIconTint = accentText,
                    keySelectedBg = selectedBg,
                    keySelectedText = selectedText,
                    toolbarIconTint = textSub,
                    toolbarActiveBg = selectedBg,
                    toolbarActiveTint = selectedText,
                    dividerColor = ColorUtils.setAlphaComponent(sysColor(android.R.color.system_neutral2_400), 0x55),
                    popupBg = keyBg,
                    popupBorder = ColorUtils.setAlphaComponent(sysColor(android.R.color.system_neutral2_300), 0xAA),
                    rippleColor = ColorUtils.setAlphaComponent(accentBg, 0x26)
                )
            } else {
                val bg = sysColor(android.R.color.system_neutral1_900)
                val keyBg = sysColor(android.R.color.system_neutral1_800)
                val keyPressed = sysColor(android.R.color.system_neutral1_700)
                val shadow = 0x66000000
                val textPrimary = sysColor(android.R.color.system_neutral1_50)
                val textSub = sysColor(android.R.color.system_neutral2_300)
                val funcBg = sysColor(android.R.color.system_neutral2_700)
                val funcPressed = sysColor(android.R.color.system_neutral2_600)
                val funcText = sysColor(android.R.color.system_neutral1_100)
                val accentBg = sysColor(android.R.color.system_accent1_200)
                val accentPressed = sysColor(android.R.color.system_accent1_300)
                val accentText = sysColor(android.R.color.system_accent1_900)
                val selectedBg = sysColor(android.R.color.system_accent1_700)
                val selectedText = sysColor(android.R.color.system_accent1_100)
                KeyboardThemePalette(
                    isLight = false,
                    keyboardBg = bg,
                    composingStripBg = ColorUtils.blendARGB(bg, keyBg, 0.45f),
                    keyPrimaryBg = keyBg,
                    keyPrimaryPressed = keyPressed,
                    keyPrimaryShadow = shadow,
                    keyPrimaryText = textPrimary,
                    keyPrimarySubText = textSub,
                    keyFuncBg = funcBg,
                    keyFuncPressed = funcPressed,
                    keyFuncShadow = shadow,
                    keyFuncText = funcText,
                    keyFuncIconTint = funcText,
                    keyAccentBg = accentBg,
                    keyAccentPressed = accentPressed,
                    keyAccentShadow = shadow,
                    keyAccentText = accentText,
                    keyAccentIconTint = accentText,
                    keySelectedBg = selectedBg,
                    keySelectedText = selectedText,
                    toolbarIconTint = textSub,
                    toolbarActiveBg = selectedBg,
                    toolbarActiveTint = selectedText,
                    dividerColor = ColorUtils.setAlphaComponent(sysColor(android.R.color.system_neutral2_500), 0x55),
                    popupBg = funcBg,
                    popupBorder = ColorUtils.setAlphaComponent(sysColor(android.R.color.system_neutral2_400), 0x66),
                    rippleColor = ColorUtils.setAlphaComponent(accentBg, 0x33)
                )
            }
        }

        private fun gboardLight(): KeyboardThemePalette = KeyboardThemePalette(
            isLight = true,
            keyboardBg = 0xFFECEFF4.toInt(),
            composingStripBg = 0xFFF3F6FA.toInt(),
            keyPrimaryBg = 0xFFFFFFFF.toInt(),
            keyPrimaryPressed = 0xFFE2E7F0.toInt(),
            keyPrimaryShadow = 0x529AA5B8.toInt(),
            keyPrimaryText = 0xFF1F242D.toInt(),
            keyPrimarySubText = 0xFF606A7B.toInt(),
            keyFuncBg = 0xFFD9E1EE.toInt(),
            keyFuncPressed = 0xFFC8D3E6.toInt(),
            keyFuncShadow = 0x4D8E9CB3.toInt(),
            keyFuncText = 0xFF283244.toInt(),
            keyFuncIconTint = 0xFF2E384B.toInt(),
            keyAccentBg = 0xFF1A73E8.toInt(),
            keyAccentPressed = 0xFF1557B0.toInt(),
            keyAccentShadow = 0x550F4A9A.toInt(),
            keyAccentText = 0xFFFFFFFF.toInt(),
            keyAccentIconTint = 0xFFFFFFFF.toInt(),
            keySelectedBg = 0xFFD3E3FD.toInt(),
            keySelectedText = 0xFF041E49.toInt(),
            toolbarIconTint = 0xFF525D70.toInt(),
            toolbarActiveBg = 0xFFD3E3FD.toInt(),
            toolbarActiveTint = 0xFF0B57D0.toInt(),
            dividerColor = 0x336C778B.toInt(),
            popupBg = 0xFFFFFFFF.toInt(),
            popupBorder = 0xFFD4DCE8.toInt(),
            rippleColor = 0x261A73E8.toInt()
        )

        private fun gboardDarkFallback(): KeyboardThemePalette = KeyboardThemePalette(
            isLight = false,
            keyboardBg = 0xFF1B1C1F.toInt(),
            composingStripBg = 0xFF23252A.toInt(),
            keyPrimaryBg = 0xFF2E3136.toInt(),
            keyPrimaryPressed = 0xFF3E424A.toInt(),
            keyPrimaryShadow = 0x70000000.toInt(),
            keyPrimaryText = 0xFFF1F3F6.toInt(),
            keyPrimarySubText = 0xFFAAB2BF.toInt(),
            keyFuncBg = 0xFF26292E.toInt(),
            keyFuncPressed = 0xFF353941.toInt(),
            keyFuncShadow = 0x70000000.toInt(),
            keyFuncText = 0xFFD8DEE9.toInt(),
            keyFuncIconTint = 0xFFD8DEE9.toInt(),
            keyAccentBg = 0xFF8AB4F8.toInt(),
            keyAccentPressed = 0xFF669DF6.toInt(),
            keyAccentShadow = 0x66000000.toInt(),
            keyAccentText = 0xFF08224A.toInt(),
            keyAccentIconTint = 0xFF08224A.toInt(),
            keySelectedBg = 0xFF2D4569.toInt(),
            keySelectedText = 0xFFD3E3FD.toInt(),
            toolbarIconTint = 0xFFB6BECB.toInt(),
            toolbarActiveBg = 0xFF2D4569.toInt(),
            toolbarActiveTint = 0xFFD3E3FD.toInt(),
            dividerColor = 0x389AA3B2.toInt(),
            popupBg = 0xFF2A2D33.toInt(),
            popupBorder = 0xFF3F444E.toInt(),
            rippleColor = 0x308AB4F8.toInt()
        )

        private fun warmBlush(): KeyboardThemePalette = KeyboardThemePalette(
            isLight = true,
            keyboardBg = 0xFFF5ECE9.toInt(),
            composingStripBg = 0xFFFAF4F1.toInt(),
            keyPrimaryBg = 0xFFFFFBF9.toInt(),
            keyPrimaryPressed = 0xFFEDE0DB.toInt(),
            keyPrimaryShadow = 0x52B89F96.toInt(),
            keyPrimaryText = 0xFF3A2B27.toInt(),
            keyPrimarySubText = 0xFF7D655E.toInt(),
            keyFuncBg = 0xFFE9D8D2.toInt(),
            keyFuncPressed = 0xFFDDC6BE.toInt(),
            keyFuncShadow = 0x4DA68B82.toInt(),
            keyFuncText = 0xFF4A3732.toInt(),
            keyFuncIconTint = 0xFF533E38.toInt(),
            keyAccentBg = 0xFFC06C68.toInt(),
            keyAccentPressed = 0xFFA45551.toInt(),
            keyAccentShadow = 0x52803E3B.toInt(),
            keyAccentText = 0xFFFFFFFF.toInt(),
            keyAccentIconTint = 0xFFFFFFFF.toInt(),
            keySelectedBg = 0xFFF2CBC8.toInt(),
            keySelectedText = 0xFF542220.toInt(),
            toolbarIconTint = 0xFF735B54.toInt(),
            toolbarActiveBg = 0xFFF2CBC8.toInt(),
            toolbarActiveTint = 0xFF7C3230.toInt(),
            dividerColor = 0x338A6E65.toInt(),
            popupBg = 0xFFFFFBF9.toInt(),
            popupBorder = 0xFFE5D2CB.toInt(),
            rippleColor = 0x26C06C68.toInt()
        )

        private fun amoledBlack(): KeyboardThemePalette = KeyboardThemePalette(
            isLight = false,
            keyboardBg = 0xFF000000.toInt(),
            composingStripBg = 0xFF0B0B0D.toInt(),
            keyPrimaryBg = 0xFF1A1B1E.toInt(),
            keyPrimaryPressed = 0xFF2B2D33.toInt(),
            keyPrimaryShadow = 0x80000000.toInt(),
            keyPrimaryText = 0xFFF2F3F5.toInt(),
            keyPrimarySubText = 0xFF9EA4B0.toInt(),
            keyFuncBg = 0xFF111215.toInt(),
            keyFuncPressed = 0xFF22242A.toInt(),
            keyFuncShadow = 0x80000000.toInt(),
            keyFuncText = 0xFFD2D6DE.toInt(),
            keyFuncIconTint = 0xFFD2D6DE.toInt(),
            keyAccentBg = 0xFF4C8DF6.toInt(),
            keyAccentPressed = 0xFF3373DC.toInt(),
            keyAccentShadow = 0x80000000.toInt(),
            keyAccentText = 0xFFFFFFFF.toInt(),
            keyAccentIconTint = 0xFFFFFFFF.toInt(),
            keySelectedBg = 0xFF1D3557.toInt(),
            keySelectedText = 0xFFD6E6FF.toInt(),
            toolbarIconTint = 0xFFA6ACB8.toInt(),
            toolbarActiveBg = 0xFF1D3557.toInt(),
            toolbarActiveTint = 0xFF8AB4F8.toInt(),
            dividerColor = 0x33767D8A.toInt(),
            popupBg = 0xFF17181B.toInt(),
            popupBorder = 0xFF2D3038.toInt(),
            rippleColor = 0x338AB4F8.toInt()
        )

        private fun buildKeycapDrawable(
            fill: Int,
            pressed: Int,
            shadow: Int,
            ripple: Int,
            cornerPx: Float,
            shadowPx: Int
        ): Drawable {
            val shadowShape = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = cornerPx
                setColor(shadow)
            }
            val normalFace = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = cornerPx
                setColor(fill)
            }
            val pressedFace = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = cornerPx
                setColor(pressed)
            }
            val stateList = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_pressed), pressedFace)
                addState(intArrayOf(), normalFace)
            }
            val layered = LayerDrawable(arrayOf<Drawable>(shadowShape, stateList)).apply {
                setLayerInset(1, 0, 0, 0, shadowPx)
            }
            val mask = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = cornerPx
                setColor(Color.WHITE)
            }
            return RippleDrawable(ColorStateList.valueOf(ripple), layered, mask)
        }
    }
}
