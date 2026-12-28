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
import kotlin.math.max
import kotlin.math.roundToInt

enum class KeyboardThemePreset(
    val prefValue: String,
    val displayName: String,
    val subtitle: String
) {
    DYNAMIC(
        prefValue = "dynamic",
        displayName = "跟隨桌布 (Dynamic)",
        subtitle = "Android 12+ Material You 自動生成柔和現代配色"
    ),
    GBOARD_LIGHT(
        prefValue = "gboard_light",
        displayName = "Gboard 淺灰白",
        subtitle = "暖灰白底與柔和大圓角鍵帽，乾淨不刺眼"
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
            ripple = ColorUtils.setAlphaComponent(keyAccentText, 0x30),
            cornerPx = cornerPx,
            shadowPx = shadowPx
        )

    fun buildToolbarButtonDrawable(active: Boolean, cornerPx: Float): Drawable {
        // Rounder than the caller asked for: icon buttons read as soft pills
        // and candidate cells get a near-capsule silhouette.
        val radius = cornerPx * 1.35f
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(if (active) toolbarActiveBg else Color.TRANSPARENT)
            if (active) {
                setStroke(1, ColorUtils.setAlphaComponent(toolbarActiveTint, 0x2E))
            }
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(Color.WHITE)
        }
        return RippleDrawable(ColorStateList.valueOf(rippleColor), bg, mask)
    }

    fun buildChipDrawable(selected: Boolean, cornerPx: Float): Drawable {
        // Capsule chip: radius well past half the chip height, so the ends
        // are fully rounded regardless of the corner the caller passes in.
        val radius = cornerPx * 3f
        val fill = if (selected) keyAccentBg else keyFuncBg
        val bg = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(ColorUtils.blendARGB(fill, Color.WHITE, 0.05f), fill)
        ).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            if (!selected) {
                setStroke(1, dividerColor)
            }
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(Color.WHITE)
        }
        return RippleDrawable(ColorStateList.valueOf(rippleColor), bg, mask)
    }

    fun buildPopupContainerDrawable(cornerPx: Float, strokePx: Int): Drawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = cornerPx * 1.4f
            setColor(popupBg)
            if (strokePx > 0) {
                setStroke(strokePx, popupBorder)
            }
        }
    }

    fun buildFlickBubbleDrawable(cornerPx: Float): Drawable {
        return GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(ColorUtils.blendARGB(keyAccentBg, Color.WHITE, 0.10f), keyAccentBg)
        ).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = cornerPx * 1.3f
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
                // Soften the raw Material You tones toward white so the board
                // reads as a calm warm-gray surface instead of a tinted slab.
                val bg = ColorUtils.blendARGB(sysColor(android.R.color.system_neutral2_100), Color.WHITE, 0.30f)
                val keyBg = sysColor(android.R.color.system_neutral1_0)
                val keyPressed = ColorUtils.blendARGB(sysColor(android.R.color.system_neutral2_200), Color.WHITE, 0.25f)
                val shadow = ColorUtils.setAlphaComponent(sysColor(android.R.color.system_neutral2_400), 0x38)
                val textPrimary = sysColor(android.R.color.system_neutral1_900)
                val textSub = sysColor(android.R.color.system_neutral2_600)
                val funcBg = ColorUtils.blendARGB(sysColor(android.R.color.system_accent2_100), Color.WHITE, 0.20f)
                val funcPressed = ColorUtils.blendARGB(sysColor(android.R.color.system_accent2_200), Color.WHITE, 0.15f)
                val funcShadow = ColorUtils.setAlphaComponent(sysColor(android.R.color.system_accent2_400), 0x30)
                val funcText = sysColor(android.R.color.system_neutral1_800)
                val accentBg = sysColor(android.R.color.system_accent1_600)
                val accentPressed = sysColor(android.R.color.system_accent1_700)
                val accentShadow = ColorUtils.setAlphaComponent(sysColor(android.R.color.system_accent1_800), 0x38)
                val accentText = sysColor(android.R.color.system_neutral1_0)
                val selectedBg = ColorUtils.blendARGB(sysColor(android.R.color.system_accent1_200), Color.WHITE, 0.15f)
                val selectedText = sysColor(android.R.color.system_accent1_900)
                KeyboardThemePalette(
                    isLight = true,
                    keyboardBg = bg,
                    composingStripBg = ColorUtils.blendARGB(bg, keyBg, 0.45f),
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
                    dividerColor = ColorUtils.setAlphaComponent(sysColor(android.R.color.system_neutral2_400), 0x33),
                    popupBg = keyBg,
                    popupBorder = ColorUtils.setAlphaComponent(sysColor(android.R.color.system_neutral2_300), 0x7A),
                    rippleColor = ColorUtils.setAlphaComponent(accentBg, 0x20)
                )
            } else {
                val rawBg = sysColor(android.R.color.system_neutral1_900)
                val keyBg = sysColor(android.R.color.system_neutral1_800)
                // Lift the board slightly toward the key tone for a slate feel
                // with gentler key/board contrast.
                val bg = ColorUtils.blendARGB(rawBg, keyBg, 0.35f)
                val keyPressed = sysColor(android.R.color.system_neutral1_700)
                val shadow = 0x40000000
                val textPrimary = sysColor(android.R.color.system_neutral1_50)
                val textSub = sysColor(android.R.color.system_neutral2_300)
                val funcBg = ColorUtils.blendARGB(sysColor(android.R.color.system_neutral2_700), rawBg, 0.25f)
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
                    dividerColor = ColorUtils.setAlphaComponent(sysColor(android.R.color.system_neutral2_500), 0x33),
                    popupBg = ColorUtils.blendARGB(funcBg, keyBg, 0.40f),
                    popupBorder = ColorUtils.setAlphaComponent(sysColor(android.R.color.system_neutral2_400), 0x4D),
                    rippleColor = ColorUtils.setAlphaComponent(accentBg, 0x2A)
                )
            }
        }

        private fun gboardLight(): KeyboardThemePalette = KeyboardThemePalette(
            isLight = true,
            keyboardBg = 0xFFECE8E1.toInt(),
            composingStripBg = 0xFFF6F3EE.toInt(),
            keyPrimaryBg = 0xFFFFFEFB.toInt(),
            keyPrimaryPressed = 0xFFEAE4DA.toInt(),
            keyPrimaryShadow = 0x33A79C8C.toInt(),
            keyPrimaryText = 0xFF292524.toInt(),
            keyPrimarySubText = 0xFF7A736A.toInt(),
            keyFuncBg = 0xFFE4DDD2.toInt(),
            keyFuncPressed = 0xFFD8CFBF.toInt(),
            keyFuncShadow = 0x2E9C8F7C.toInt(),
            keyFuncText = 0xFF3F3A34.toInt(),
            keyFuncIconTint = 0xFF47413A.toInt(),
            keyAccentBg = 0xFF3568D4.toInt(),
            keyAccentPressed = 0xFF2B57B5.toInt(),
            keyAccentShadow = 0x33244E96.toInt(),
            keyAccentText = 0xFFFFFFFF.toInt(),
            keyAccentIconTint = 0xFFFFFFFF.toInt(),
            keySelectedBg = 0xFFDCE6FB.toInt(),
            keySelectedText = 0xFF1E3A6E.toInt(),
            toolbarIconTint = 0xFF6F6A63.toInt(),
            toolbarActiveBg = 0xFFDCE6FB.toInt(),
            toolbarActiveTint = 0xFF2B57B5.toInt(),
            dividerColor = 0x268A8174.toInt(),
            popupBg = 0xFFFFFEFB.toInt(),
            popupBorder = 0xFFDDD5C8.toInt(),
            rippleColor = 0x1F3568D4.toInt()
        )

        private fun gboardDarkFallback(): KeyboardThemePalette = KeyboardThemePalette(
            isLight = false,
            keyboardBg = 0xFF1A1F26.toInt(),
            composingStripBg = 0xFF20262F.toInt(),
            keyPrimaryBg = 0xFF2D343F.toInt(),
            keyPrimaryPressed = 0xFF3B4452.toInt(),
            keyPrimaryShadow = 0x40000000.toInt(),
            keyPrimaryText = 0xFFEEF2F7.toInt(),
            keyPrimarySubText = 0xFFA9B4C4.toInt(),
            keyFuncBg = 0xFF232A33.toInt(),
            keyFuncPressed = 0xFF303A46.toInt(),
            keyFuncShadow = 0x40000000.toInt(),
            keyFuncText = 0xFFD8E0EA.toInt(),
            keyFuncIconTint = 0xFFD8E0EA.toInt(),
            keyAccentBg = 0xFF8AB4F8.toInt(),
            keyAccentPressed = 0xFF6E9EF2.toInt(),
            keyAccentShadow = 0x40000000.toInt(),
            keyAccentText = 0xFF0B2547.toInt(),
            keyAccentIconTint = 0xFF0B2547.toInt(),
            keySelectedBg = 0xFF2E4468.toInt(),
            keySelectedText = 0xFFDCE6FB.toInt(),
            toolbarIconTint = 0xFFA3AEC0.toInt(),
            toolbarActiveBg = 0xFF2E4468.toInt(),
            toolbarActiveTint = 0xFFB9CFF5.toInt(),
            dividerColor = 0x2E94A3B8.toInt(),
            popupBg = 0xFF262D37.toInt(),
            popupBorder = 0xFF3A4452.toInt(),
            rippleColor = 0x268AB4F8.toInt()
        )

        private fun warmBlush(): KeyboardThemePalette = KeyboardThemePalette(
            isLight = true,
            keyboardBg = 0xFFF3E9E4.toInt(),
            composingStripBg = 0xFFFAF3EF.toInt(),
            keyPrimaryBg = 0xFFFFFBF8.toInt(),
            keyPrimaryPressed = 0xFFEDDFD8.toInt(),
            keyPrimaryShadow = 0x33B89F96.toInt(),
            keyPrimaryText = 0xFF3A2B27.toInt(),
            keyPrimarySubText = 0xFF7D655E.toInt(),
            keyFuncBg = 0xFFEAD9D2.toInt(),
            keyFuncPressed = 0xFFDEC7BE.toInt(),
            keyFuncShadow = 0x2EA68B82.toInt(),
            keyFuncText = 0xFF4A3732.toInt(),
            keyFuncIconTint = 0xFF533E38.toInt(),
            keyAccentBg = 0xFFB25A56.toInt(),
            keyAccentPressed = 0xFF9A4A47.toInt(),
            keyAccentShadow = 0x337A3734.toInt(),
            keyAccentText = 0xFFFFFFFF.toInt(),
            keyAccentIconTint = 0xFFFFFFFF.toInt(),
            keySelectedBg = 0xFFF2CBC8.toInt(),
            keySelectedText = 0xFF542220.toInt(),
            toolbarIconTint = 0xFF735B54.toInt(),
            toolbarActiveBg = 0xFFF2CBC8.toInt(),
            toolbarActiveTint = 0xFF8A3A37.toInt(),
            dividerColor = 0x268A6E65.toInt(),
            popupBg = 0xFFFFFBF8.toInt(),
            popupBorder = 0xFFE5D2CB.toInt(),
            rippleColor = 0x1FB25A56.toInt()
        )

        private fun amoledBlack(): KeyboardThemePalette = KeyboardThemePalette(
            isLight = false,
            keyboardBg = 0xFF000000.toInt(),
            composingStripBg = 0xFF0C0D0F.toInt(),
            keyPrimaryBg = 0xFF1C1D20.toInt(),
            keyPrimaryPressed = 0xFF2C2E33.toInt(),
            keyPrimaryShadow = 0x55000000.toInt(),
            keyPrimaryText = 0xFFF2F3F5.toInt(),
            keyPrimarySubText = 0xFF9EA4B0.toInt(),
            keyFuncBg = 0xFF131416.toInt(),
            keyFuncPressed = 0xFF23252A.toInt(),
            keyFuncShadow = 0x55000000.toInt(),
            keyFuncText = 0xFFD2D6DE.toInt(),
            keyFuncIconTint = 0xFFD2D6DE.toInt(),
            keyAccentBg = 0xFF7FA8F0.toInt(),
            keyAccentPressed = 0xFF6494E8.toInt(),
            keyAccentShadow = 0x55000000.toInt(),
            keyAccentText = 0xFF0A234E.toInt(),
            keyAccentIconTint = 0xFF0A234E.toInt(),
            keySelectedBg = 0xFF22355A.toInt(),
            keySelectedText = 0xFFD6E6FF.toInt(),
            toolbarIconTint = 0xFFA6ACB8.toInt(),
            toolbarActiveBg = 0xFF22355A.toInt(),
            toolbarActiveTint = 0xFFA9C6F5.toInt(),
            dividerColor = 0x26767D8A.toInt(),
            popupBg = 0xFF18191C.toInt(),
            popupBorder = 0xFF2D3038.toInt(),
            rippleColor = 0x267FA8F0.toInt()
        )

        private fun buildKeycapDrawable(
            fill: Int,
            pressed: Int,
            shadow: Int,
            ripple: Int,
            cornerPx: Float,
            shadowPx: Int
        ): Drawable {
            // Modern keycap silhouette: grow the caller's corner (10dp in the
            // service) to roughly 13-14dp, and make the drop shadow thinner
            // and more transparent so keys float instead of sitting on a slab.
            // Pill-shaped accent keys already exceed half their height, so the
            // same scale factor simply keeps them fully rounded.
            val radius = cornerPx * 1.35f
            val effectiveShadowPx = if (shadowPx <= 0) 0 else max(1, (shadowPx * 0.65f).roundToInt())
            val softShadow = ColorUtils.setAlphaComponent(
                shadow,
                (Color.alpha(shadow) * 0.60f).roundToInt()
            )
            // Hairline edge derived from the shadow tone replaces the heavy
            // shadow as the main source of key definition.
            val strokeColor = ColorUtils.setAlphaComponent(
                shadow,
                (Color.alpha(shadow) * 1.5f).roundToInt().coerceIn(0x2A, 0x70)
            )
            val shadowShape = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = radius
                setColor(softShadow)
            }
            // Barely-there top light: lighter at the top edge, flat fill below.
            val faceTop = ColorUtils.blendARGB(fill, Color.WHITE, 0.06f)
            val normalFace = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(faceTop, fill)
            ).apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = radius
                setStroke(1, strokeColor)
            }
            val pressedFace = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = radius
                setColor(pressed)
                setStroke(1, strokeColor)
            }
            val stateList = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_pressed), pressedFace)
                addState(intArrayOf(), normalFace)
            }
            val layered = LayerDrawable(arrayOf<Drawable>(shadowShape, stateList)).apply {
                // Pull the shadow in from the sides so only a soft lip shows
                // under the key instead of a full-width dark bar.
                val sideInset = if (effectiveShadowPx > 0) max(1, effectiveShadowPx) else 0
                setLayerInset(0, sideInset, 0, sideInset, 0)
                setLayerInset(1, 0, 0, 0, effectiveShadowPx)
            }
            // No RippleDrawable on keycaps: ripple runs a ~200ms enter/exit
            // animation with repeated redraws on every tap, which reads as
            // mushy/not-following-the-finger during fast bursts. Gboard-style
            // keycaps use an instant pressed-state color swap only.
            return layered
        }
    }
}
