package com.zhuyin9grid.ime

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration

/**
 * High-refresh (120Hz) single-View Canvas keyboard with:
 * - Offscreen static bitmap caching (`offscreenBitmap`) for zero layout passes on press/release.
 * - Independent multi-touch pointer tracking (`ACTION_POINTER_DOWN` / `ACTION_POINTER_UP`).
 * - Adaptive invisible hitboxes (4dp bias toward `predictedNextKeyIds`, visual caps unchanged).
 * - Spacebar horizontal cursor scrubbing (every 12dp triggers DPAD left/right + CLOCK_TICK).
 */
class KeyboardCanvasView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    enum class KeyRole {
        PRIMARY,
        FUNCTION,
        ACCENT,
        SELECTED
    }

    data class CanvasKey(
        val id: String,
        val label: String,
        val rect: RectF,
        val role: KeyRole,
        val textSizeSp: Float,
        val isSpacebar: Boolean = false,
        val flickSymbols: String? = null,
        val iconRes: Int = 0,
        val isRepeatable: Boolean = false,
        val subLabel: String? = null,
        val isCalibratable: Boolean = false
    ) {
        fun toBounds(): KeyBounds = KeyBounds(id, rect.left, rect.top, rect.right, rect.bottom)
    }

    interface Listener {
        fun onKeyTap(key: CanvasKey)
        fun onSoftKeyTap(key: CanvasKey, softKeystroke: SoftKeystroke) {
            onKeyTap(key)
        }
        fun onKeyRepeat(key: CanvasKey) {}
        fun onKeyFlick(key: CanvasKey, direction: ZhuyinLayout.FlickDirection, symbol: Char)
        fun onKeyLongPress(key: CanvasKey)
        fun onCursorScrub(steps: Int) // negative = left, positive = right
        /** Glide typing finished: Zhuyin key ids in path order (>= 2). */
        fun onSwipeKeys(keyIds: List<String>) {}
        fun onSpaceScrubStateChanged(active: Boolean)
        fun onSpaceLanguageSwitch() {}
    }

    var listener: Listener? = null
    var hapticEnabled: Boolean = true
    var swipeInputEnabled: Boolean = true
    var adaptiveHitboxEnabled: Boolean = true
    var fuzzyCorrectionEnabled: Boolean = true
    var touchOffsetEnabled: Boolean = true
    var hitboxInsetPercent: Int = ImePreferences.DEFAULT_HITBOX_INSET_PERCENT
    var touchOffsetCalibrator: TouchOffsetCalibrator? = null
    var learningAllowedProvider: () -> Boolean = { true }
    var canvasModeTag: String = InputKeyboardMode.FULL_41.badgeLabel
    var spacebarSwipeMode: SpacebarSwipeMode = SpacebarSwipeMode.DEFAULT
    var spacebarSwitchTargetLabel: String = "⇄ 切換英文"
    var predictedNextKeyIds: Set<String> = emptySet()

    private var palette: KeyboardThemePalette = KeyboardThemePalette.resolve(
        context,
        KeyboardThemePreset.DEFAULT
    )
    private var keys: List<CanvasKey> = emptyList()
    private var keyBounds: List<KeyBounds> = emptyList()
    private var keyById: Map<String, CanvasKey> = emptyMap()
    private var layoutProvider: ((width: Int, height: Int) -> List<CanvasKey>)? = null

    private var offscreenBitmap: Bitmap? = null
    private var offscreenCanvas: Canvas? = null
    private var bitmapDirty: Boolean = true
    private val iconCache = HashMap<Long, android.graphics.drawable.Drawable>()

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val flickThresholdPx = 26f * density
    private val scrubStepPx = 12f * density
    private val langSwitchThresholdPx = 28f * density
    private val adaptiveMarginPx = 4f * density
    private val keyCornerPx = 13.5f * density
    private val shadowOffsetPx = 1.5f * density

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = (0.75f * density).coerceAtLeast(1f)
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT
    }
    private val subTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.RIGHT
        typeface = Typeface.DEFAULT
    }
    private val swipeTrailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val previewBgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val previewTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }

    private data class PointerState(
        val key: CanvasKey,
        val downX: Float,
        val downY: Float,
        val calibratedDownX: Float,
        val calibratedDownY: Float,
        var lastX: Float,
        var lastY: Float,
        var isScrubbing: Boolean = false,
        var isLangSwitching: Boolean = false,
        var langSwitchArmed: Boolean = false,
        var scrubAccumPx: Float = 0f,
        var flickDirection: ZhuyinLayout.FlickDirection? = null,
        var longPressFired: Boolean = false,
        var repeatStarted: Boolean = false,
        var longPressRunnable: Runnable? = null,
        var repeatRunnable: Runnable? = null,
        val swipeTracker: SwipeGestureTracker? = null,
        val swipeTrail: ArrayList<Float> = ArrayList()
    )

    private val activePointers = LinkedHashMap<Int, PointerState>()

    init {
        isClickable = true
        isFocusable = true
    }

    fun setThemePalette(newPalette: KeyboardThemePalette) {
        if (palette == newPalette) return
        palette = newPalette
        iconCache.clear()
        bitmapDirty = true
        invalidate()
    }

    fun setKeys(newKeys: List<CanvasKey>) {
        if (keys == newKeys) return
        keys = newKeys
        keyBounds = newKeys.map { it.toBounds() }
        keyById = newKeys.associateBy { it.id }
        bitmapDirty = true
        invalidate()
    }

    fun setLayoutProvider(provider: (width: Int, height: Int) -> List<CanvasKey>) {
        layoutProvider = provider
        if (width > 0 && height > 0) {
            setKeys(provider(width, height))
        }
    }

    fun rebuildLayout() {
        val provider = layoutProvider ?: return
        if (width > 0 && height > 0) {
            setKeys(provider(width, height))
        }
    }

    fun clearPressedStates() {
        for (state in activePointers.values) {
            state.longPressRunnable?.let { removeCallbacks(it) }
            state.repeatRunnable?.let { removeCallbacks(it) }
        }
        if (activePointers.isNotEmpty()) {
            activePointers.clear()
            invalidate()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w != oldw || h != oldh) {
            releaseBitmap()
            layoutProvider?.let { provider ->
                if (w > 0 && h > 0) {
                    keys = provider(w, h)
                    keyBounds = keys.map { it.toBounds() }
                    keyById = keys.associateBy { it.id }
                }
            }
            bitmapDirty = true
        }
    }

    override fun onDetachedFromWindow() {
        clearPressedStates()
        iconCache.clear()
        releaseBitmap()
        super.onDetachedFromWindow()
    }

    private fun releaseBitmap() {
        offscreenBitmap?.recycle()
        offscreenBitmap = null
        offscreenCanvas = null
    }

    private fun ensureOffscreenBitmap() {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return

        var bmp = offscreenBitmap
        if (bmp == null || bmp.width != w || bmp.height != h) {
            releaseBitmap()
            bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            offscreenBitmap = bmp
            offscreenCanvas = Canvas(bmp)
            bitmapDirty = true
        }
        if (!bitmapDirty) return

        val c = offscreenCanvas ?: return
        c.drawColor(palette.keyboardBg)
        for (key in keys) {
            drawKeyCap(c, key, pressed = false)
        }
        bitmapDirty = false
    }

    private fun drawKeyCap(
        canvas: Canvas,
        key: CanvasKey,
        pressed: Boolean,
        labelOverride: String? = null,
        highlightSelected: Boolean = false
    ) {
        val r = key.rect
        val shadowColor = when (key.role) {
            KeyRole.PRIMARY -> palette.keyPrimaryShadow
            KeyRole.FUNCTION, KeyRole.SELECTED -> palette.keyFuncShadow
            KeyRole.ACCENT -> palette.keyAccentShadow
        }
        val fillColor = when {
            highlightSelected -> palette.keySelectedBg
            key.role == KeyRole.PRIMARY -> if (pressed) palette.keyPrimaryPressed else palette.keyPrimaryBg
            key.role == KeyRole.FUNCTION -> if (pressed) palette.keyFuncPressed else palette.keyFuncBg
            key.role == KeyRole.SELECTED -> if (pressed) palette.keyAccentBg else palette.keySelectedBg
            else -> if (pressed) palette.keyAccentPressed else palette.keyAccentBg
        }
        val textColor = when {
            highlightSelected -> palette.keySelectedText
            key.role == KeyRole.PRIMARY -> palette.keyPrimaryText
            key.role == KeyRole.FUNCTION -> palette.keyFuncText
            key.role == KeyRole.SELECTED -> palette.keySelectedText
            else -> palette.keyAccentText
        }

        // Subtle drop shadow
        if (!pressed) {
            shadowPaint.color = shadowColor
            canvas.drawRoundRect(
                r.left,
                r.top + shadowOffsetPx,
                r.right,
                r.bottom + shadowOffsetPx,
                keyCornerPx,
                keyCornerPx,
                shadowPaint
            )
        }

        // Rounded fill
        fillPaint.color = fillColor
        val topOffset = if (pressed) shadowOffsetPx * 0.5f else 0f
        canvas.drawRoundRect(
            r.left,
            r.top + topOffset,
            r.right,
            r.bottom + topOffset,
            keyCornerPx,
            keyCornerPx,
            fillPaint
        )

        // Hairline border
        borderPaint.color = palette.popupBorder
        borderPaint.alpha = if (palette.isLight) 42 else 28
        canvas.drawRoundRect(
            r.left,
            r.top + topOffset,
            r.right,
            r.bottom + topOffset,
            keyCornerPx,
            keyCornerPx,
            borderPaint
        )

        // Centered vector icon or text label
        if (key.iconRes != 0) {
            val iconTint = when (key.role) {
                KeyRole.ACCENT -> palette.keyAccentIconTint
                KeyRole.SELECTED -> palette.keySelectedText
                KeyRole.FUNCTION -> palette.keyFuncIconTint
                KeyRole.PRIMARY -> palette.keyPrimaryText
            }
            val cacheKey = (key.iconRes.toLong() shl 32) or (iconTint.toLong() and 0xffffffffL)
            val drawable = iconCache[cacheKey] ?: androidx.core.content.ContextCompat
                .getDrawable(context, key.iconRes)
                ?.mutate()
                ?.also {
                    it.setTint(iconTint)
                    iconCache[cacheKey] = it
                }
            if (drawable != null) {
                val iconSize = (22f * density).toInt()
                    .coerceAtMost(((r.height() * 0.56f).toInt()).coerceAtLeast(1))
                val cx = r.centerX().toInt()
                val cy = (r.centerY() + topOffset).toInt()
                val half = iconSize / 2
                drawable.setBounds(cx - half, cy - half, cx + half, cy + half)
                drawable.draw(canvas)
                return
            }
        }
        val textToDraw = labelOverride ?: key.label
        textPaint.color = textColor
        textPaint.textSize = spToPx(if (labelOverride != null) 12.5f else key.textSizeSp)
        val hasSub = labelOverride == null && !key.subLabel.isNullOrEmpty()
        val fm = textPaint.fontMetrics
        val mainX = if (hasSub) r.centerX() - 4f * density else r.centerX()
        val mainY = if (hasSub) r.centerY() + 2f * density + topOffset else r.centerY() + topOffset
        val baseline = mainY - (fm.ascent + fm.descent) * 0.5f
        canvas.drawText(textToDraw, mainX, baseline, textPaint)
        if (hasSub) {
            subTextPaint.textAlign = Paint.Align.RIGHT
            subTextPaint.color = palette.keyPrimarySubText
            subTextPaint.textSize = spToPx((key.textSizeSp * 0.66f).coerceIn(11f, 14f))
            val sfm = subTextPaint.fontMetrics
            val subX = r.right - 7f * density
            val subY = r.top + 5f * density + topOffset - sfm.ascent
            canvas.drawText(key.subLabel!!, subX, subY, subTextPaint)
        }
        // Reset shared paints so other modes/keys are unaffected.
        textPaint.typeface = Typeface.DEFAULT
        subTextPaint.typeface = Typeface.DEFAULT
    }

    override fun onDraw(canvas: Canvas) {
        ensureOffscreenBitmap()
        val bmp = offscreenBitmap
        if (bmp != null) {
            canvas.drawBitmap(bmp, 0f, 0f, null)
        } else {
            canvas.drawColor(palette.keyboardBg)
        }

        // Overlay ONLY pressed keys and active flick previews for 120Hz zero-layout redraw
        for (state in activePointers.values) {
            val labelOverride = when {
                state.isLangSwitching && state.langSwitchArmed -> spacebarSwitchTargetLabel
                state.isScrubbing -> "◂ 移動游標 ▸"
                else -> null
            }
            val highlightSelected = state.isScrubbing || (state.isLangSwitching && state.langSwitchArmed)
            drawKeyCap(
                canvas = canvas,
                key = state.key,
                pressed = true,
                labelOverride = labelOverride,
                highlightSelected = highlightSelected
            )
            if (state.swipeTracker?.isActive == true && state.swipeTrail.size >= 4) {
                swipeTrailPaint.color = palette.keyAccentBg
                swipeTrailPaint.alpha = 170
                swipeTrailPaint.strokeWidth = 5f * density
                val trail = state.swipeTrail
                for (i in 0 until trail.size - 3 step 2) {
                    canvas.drawLine(trail[i], trail[i + 1], trail[i + 2], trail[i + 3], swipeTrailPaint)
                }
            }
            val dir = state.flickDirection
            val syms = state.key.flickSymbols
            val symIdx = dir?.symbolIndex ?: -1
            if (dir != null && syms != null && symIdx in syms.indices) {
                val previewSym = syms[symIdx].toString()
                val bubbleW = 40f * density
                val bubbleH = 38f * density
                val cx = state.key.rect.centerX()
                val bottom = (state.key.rect.top - 6f * density).coerceAtLeast(bubbleH)
                val top = bottom - bubbleH
                previewBgPaint.color = palette.popupBg
                canvas.drawRoundRect(
                    cx - bubbleW * 0.5f,
                    top,
                    cx + bubbleW * 0.5f,
                    bottom,
                    12f * density,
                    12f * density,
                    previewBgPaint
                )
                previewTextPaint.color = palette.keyPrimaryText
                previewTextPaint.textSize = spToPx(20f)
                val fm = previewTextPaint.fontMetrics
                canvas.drawText(
                    previewSym,
                    cx,
                    (top + bottom) * 0.5f - (fm.ascent + fm.descent) * 0.5f,
                    previewTextPaint
                )
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        val actionIndex = event.actionIndex

        when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val pointerId = event.getPointerId(actionIndex)
                val x = event.getX(actionIndex)
                val y = event.getY(actionIndex)
                val offsetsPx = if (touchOffsetEnabled) {
                    touchOffsetCalibrator?.getAllOffsetsPxForMode(canvasModeTag, density) ?: emptyMap()
                } else {
                    emptyMap()
                }
                val keyId = AdaptiveHitbox.findKeyIdAt(
                    keys = keyBounds,
                    x = x,
                    y = y,
                    predictedNextKeyIds = predictedNextKeyIds,
                    biasMarginPx = adaptiveMarginPx,
                    enabled = adaptiveHitboxEnabled,
                    keyOffsetsPx = offsetsPx,
                    insetFraction = hitboxInsetPercent / 100f
                ) ?: return true
                val key = keyById[keyId] ?: return true

                if (hapticEnabled) {
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                }

                val swipeTracker = if (swipeInputEnabled && !key.isSpacebar &&
                    !key.isRepeatable && key.id.length == 1 &&
                    ZhuyinLayout.isZhuyinSymbol(key.id[0])
                ) {
                    SwipeGestureTracker().apply { reset(key.id) }
                } else {
                    null
                }
                val keyOffset = offsetsPx[keyId]
                val calibratedX = x - (keyOffset?.first ?: 0f)
                val calibratedY = y - (keyOffset?.second ?: 0f)
                val state = PointerState(
                    key = key,
                    downX = x,
                    downY = y,
                    calibratedDownX = calibratedX,
                    calibratedDownY = calibratedY,
                    lastX = x,
                    lastY = y,
                    swipeTracker = swipeTracker
                )
                if (key.isRepeatable) {
                    val repeatTick = object : Runnable {
                        override fun run() {
                            val active = activePointers[pointerId] ?: return
                            active.repeatStarted = true
                            listener?.onKeyRepeat(active.key)
                            postDelayed(this, REPEAT_INTERVAL_MS)
                        }
                    }
                    state.repeatRunnable = repeatTick
                    postDelayed(repeatTick, REPEAT_INITIAL_DELAY_MS)
                } else if (key.isSpacebar) {
                    if (spacebarSwipeMode == SpacebarSwipeMode.BOTH_LONG_PRESS) {
                        val lpScrubRunnable = Runnable {
                            val active = activePointers[pointerId] ?: return@Runnable
                            if (!active.isLangSwitching && !active.isScrubbing) {
                                active.isScrubbing = true
                                active.scrubAccumPx = 0f
                                if (hapticEnabled) {
                                    performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                }
                                listener?.onSpaceScrubStateChanged(true)
                                invalidateKey(active.key.rect)
                            }
                        }
                        state.longPressRunnable = lpScrubRunnable
                        postDelayed(lpScrubRunnable, SPACE_SCRUB_HOLD_MS)
                    }
                } else {
                    val lpRunnable = Runnable {
                        val active = activePointers[pointerId] ?: return@Runnable
                        if (!active.isScrubbing && active.flickDirection == null && !active.longPressFired) {
                            active.longPressFired = true
                            listener?.onKeyLongPress(active.key)
                        }
                    }
                    state.longPressRunnable = lpRunnable
                    postDelayed(lpRunnable, LONG_PRESS_DELAY_MS)
                }
                activePointers[pointerId] = state
                invalidateKey(key.rect)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until event.pointerCount) {
                    val pointerId = event.getPointerId(i)
                    val state = activePointers[pointerId] ?: continue
                    val x = event.getX(i)
                    val y = event.getY(i)
                    val dxTotal = x - state.downX
                    val dyTotal = y - state.downY

                    if (state.key.isSpacebar) {
                        val absDx = kotlin.math.abs(dxTotal)
                        when (spacebarSwipeMode) {
                            SpacebarSwipeMode.SWITCH_LANGUAGE -> {
                                handleSpacebarLangSwitchMove(state, absDx)
                            }
                            SpacebarSwipeMode.CURSOR_SCRUB -> {
                                if (!state.isScrubbing && absDx > touchSlop) {
                                    state.isScrubbing = true
                                    state.scrubAccumPx = 0f
                                    listener?.onSpaceScrubStateChanged(true)
                                    invalidateKey(state.key.rect)
                                }
                                if (state.isScrubbing) {
                                    handleSpacebarScrubStep(state, x)
                                }
                            }
                            SpacebarSwipeMode.BOTH_LONG_PRESS -> {
                                if (state.isScrubbing) {
                                    handleSpacebarScrubStep(state, x)
                                } else if (state.isLangSwitching || absDx >= langSwitchThresholdPx) {
                                    state.longPressRunnable?.let { removeCallbacks(it) }
                                    handleSpacebarLangSwitchMove(state, absDx)
                                } else if (absDx > touchSlop) {
                                    // Cancel hold-to-scrub once the user starts swiping horizontally
                                    state.longPressRunnable?.let { removeCallbacks(it) }
                                }
                            }
                        }
                    } else if (state.swipeTracker != null && !state.longPressFired &&
                        handleSwipeMove(state, x, y)
                    ) {
                        // Swipe consumed this move; flick stays disarmed.
                    } else if (!state.key.flickSymbols.isNullOrEmpty() && !state.longPressFired &&
                        state.swipeTracker?.isActive != true
                    ) {
                        val newDir = run {
                            val distSq = dxTotal * dxTotal + dyTotal * dyTotal
                            if (distSq >= flickThresholdPx * flickThresholdPx) {
                                if (kotlin.math.abs(dxTotal) >= kotlin.math.abs(dyTotal)) {
                                    if (dxTotal < 0) ZhuyinLayout.FlickDirection.LEFT else ZhuyinLayout.FlickDirection.RIGHT
                                } else {
                                    if (dyTotal < 0) ZhuyinLayout.FlickDirection.UP else ZhuyinLayout.FlickDirection.DOWN
                                }
                            } else {
                                null
                            }
                        }
                        if (newDir != state.flickDirection) {
                            state.flickDirection = newDir
                            if (newDir != null) {
                                state.longPressRunnable?.let { removeCallbacks(it) }
                            }
                            invalidateKey(state.key.rect)
                        }
                    }

                    state.lastX = x
                    state.lastY = y
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val pointerId = event.getPointerId(actionIndex)
                val state = activePointers.remove(pointerId) ?: return true
                state.longPressRunnable?.let { removeCallbacks(it) }
                state.repeatRunnable?.let { removeCallbacks(it) }
                if (state.isLangSwitching) {
                    if (state.langSwitchArmed) {
                        listener?.onSpaceLanguageSwitch()
                    }
                } else if (state.isScrubbing) {
                    listener?.onSpaceScrubStateChanged(false)
                } else if (!state.longPressFired && !state.repeatStarted &&
                    (state.swipeTracker?.finish()?.size ?: 0) >= 2
                ) {
                    listener?.onSwipeKeys(state.swipeTracker!!.finish())
                } else if (!state.longPressFired && !state.repeatStarted) {
                    val dir = state.flickDirection
                    val syms = state.key.flickSymbols
                    val symIdx = dir?.symbolIndex ?: -1
                    if (dir != null && syms != null && symIdx in syms.indices) {
                        listener?.onKeyFlick(state.key, dir, syms[symIdx])
                    } else {
                        if (touchOffsetEnabled && state.key.isCalibratable && learningAllowedProvider()) {
                            val dxDp = (state.downX - state.key.rect.centerX()) / density
                            val dyDp = (state.downY - state.key.rect.centerY()) / density
                            touchOffsetCalibrator?.recordSample(canvasModeTag, state.key.id, dxDp, dyDp)
                        }
                        if (state.key.id.length == 1 && ZhuyinLayout.isZhuyinSymbol(state.key.id[0])) {
                            val soft = SpatialSoftKeyResolver.resolve(
                                keys = keyBounds,
                                tappedKey = state.key.toBounds(),
                                calibratedX = state.calibratedDownX,
                                calibratedY = state.calibratedDownY,
                                fuzzyCorrectionEnabled = fuzzyCorrectionEnabled
                            )
                            listener?.onSoftKeyTap(state.key, soft)
                        } else {
                            listener?.onKeyTap(state.key)
                        }
                    }
                }
                invalidateKey(state.key.rect)
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                clearPressedStates()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    /**
     * Glide typing on the canvas: track Zhuyin keys under the finger.
     * Returns true when swipe is active (move consumed, flick/long-press
     * disarmed); false lets normal tap/flick handling continue, so a
     * tap or flick that never enters a neighbour key deeply is untouched.
     */
    private fun handleSwipeMove(state: PointerState, x: Float, y: Float): Boolean {
        val tracker = state.swipeTracker ?: return false
        val under = keys.firstOrNull { k ->
            k.id.length == 1 && ZhuyinLayout.isZhuyinSymbol(k.id[0]) &&
                x >= k.rect.left && x < k.rect.right && y >= k.rect.top && y < k.rect.bottom
        }
        val activated = tracker.onMove(under?.id, x, y, under?.rect?.width() ?: 0f)
        if (activated) {
            state.longPressRunnable?.let { removeCallbacks(it) }
            state.flickDirection = null
            if (hapticEnabled) {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }
        }
        if (tracker.isActive) {
            if (state.swipeTrail.isEmpty()) {
                state.swipeTrail.add(state.downX)
                state.swipeTrail.add(state.downY)
            }
            state.swipeTrail.add(x)
            state.swipeTrail.add(y)
            invalidate()
            return true
        }
        return false
    }

    private fun handleSpacebarLangSwitchMove(state: PointerState, absDx: Float) {
        if (absDx >= langSwitchThresholdPx) {
            val wasArmed = state.langSwitchArmed
            state.isLangSwitching = true
            state.langSwitchArmed = true
            if (!wasArmed) {
                if (hapticEnabled) {
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                }
                invalidateKey(state.key.rect)
            }
        } else if (state.langSwitchArmed && absDx < langSwitchThresholdPx * LANG_SWITCH_DISARM_RATIO) {
            state.langSwitchArmed = false
            invalidateKey(state.key.rect)
        }
    }

    private fun handleSpacebarScrubStep(state: PointerState, x: Float) {
        state.scrubAccumPx += (x - state.lastX)
        val steps = (state.scrubAccumPx / scrubStepPx).toInt()
        if (steps != 0) {
            state.scrubAccumPx -= steps * scrubStepPx
            if (hapticEnabled) {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }
            listener?.onCursorScrub(steps)
        }
    }

    @Suppress("DEPRECATION")
    private fun invalidateKey(rect: RectF) {
        invalidate(
            (rect.left - 4f * density).toInt(),
            (rect.top - 48f * density).toInt().coerceAtLeast(0),
            (rect.right + 4f * density).toInt(),
            (rect.bottom + 6f * density).toInt()
        )
    }

    private fun spToPx(sp: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, resources.displayMetrics)

    companion object {
        private const val LONG_PRESS_DELAY_MS = 380L
        private const val SPACE_SCRUB_HOLD_MS = 260L
        private const val LANG_SWITCH_DISARM_RATIO = 0.65f
        private const val REPEAT_INITIAL_DELAY_MS = 420L
        private const val REPEAT_INTERVAL_MS = 70L
    }
}
