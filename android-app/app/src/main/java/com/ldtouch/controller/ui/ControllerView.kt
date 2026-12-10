package com.ldtouch.controller.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import androidx.core.view.ViewCompat
import com.ldtouch.controller.model.ControlType
import com.ldtouch.controller.model.ControlWidget
import com.ldtouch.controller.net.TouchClient
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

enum class EditLayer {
    LAYOUT_BUTTONS, // Move/resize phone buttons freely while LDPlayer targets stay LOCKED!
    MAP_TARGETS     // Pin/drag orange 🎯 targets directly onto LDPlayer's real game buttons!
}

class ControllerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var touchClient: TouchClient? = null
    var hapticEnabled: Boolean = true
    var editMode: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                releaseAllActiveTouches()
                if (!value) {
                    selectedWidgetId = null
                    onSelectionChanged?.invoke(null)
                }
                invalidate()
            }
        }

    var editLayer: EditLayer = EditLayer.LAYOUT_BUTTONS
        set(value) {
            field = value
            invalidate()
        }

    var backgroundScreenshot: Bitmap? = null
        set(value) {
            field = value
            invalidate()
        }
    var showBackgroundInPlay: Boolean = false
        set(value) {
            field = value
            invalidate()
        }
    var showBackgroundInEdit: Boolean = true
        set(value) {
            field = value
            invalidate()
        }

    var widgets: MutableList<ControlWidget> = mutableListOf()
        set(value) {
            releaseAllActiveTouches()
            field = value
            selectedWidgetId = null
            onSelectionChanged?.invoke(null)
            invalidate()
        }

    var selectedWidgetId: String? = null
        private set

    var onSelectionChanged: ((ControlWidget?) -> Unit)? = null
    var onLayoutMutated: (() -> Unit)? = null

    private class ActivePointer(
        val pointerId: Int,
        val widget: ControlWidget,
        val slot: Int,
        var originX: Float,       // px on phone screen (finger's touchdown point)
        var originY: Float,       // px on phone screen (finger's touchdown point)
        var currX: Float,
        var currY: Float,
        var lastX: Float,
        var lastY: Float,
        var camNormX: Float = 0.65f,
        var camNormY: Float = 0.50f,
        var hasStartedAiming: Boolean = false
    )

    private val activePointers = HashMap<Int, ActivePointer>(12)
    private val toggledButtons = HashMap<String, Int>()
    private val toggledModCmds = HashMap<String, Int>()
    private val slotInUse = BooleanArray(16)

    // Edit-mode drag/resize state
    private enum class EditDragMode { NONE, MOVE_WIDGET, MOVE_TARGET, RESIZE_WIDGET }
    private var editDragPointerId: Int = -1
    private var editDragMode: EditDragMode = EditDragMode.NONE
    private var editOffsetX: Float = 0f
    private var editOffsetY: Float = 0f
    private var editStartDist: Float = 1f
    private var editStartSize: Float = 0.14f

    private val density: Float get() = resources.displayMetrics.density

    // Reusable Paints (zero allocations in onDraw!)
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x1A94A3B8
        strokeWidth = 1.5f
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val subTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT
    }
    private val dashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        pathEffect = DashPathEffect(floatArrayOf(12f, 8f), 0f)
    }
    private val tmpRectF = RectF()
    private val srcRect = Rect()
    private val dstRect = Rect()

    private fun allocSlot(): Int {
        for (i in 0 until 16) {
            if (!slotInUse[i]) {
                slotInUse[i] = true
                return i
            }
        }
        return -1
    }

    private fun freeSlot(slot: Int) {
        if (slot in 0 until 16) {
            slotInUse[slot] = false
        }
    }

    fun selectWidget(widget: ControlWidget?) {
        selectedWidgetId = widget?.id
        onSelectionChanged?.invoke(widget)
        invalidate()
    }

    fun releaseAllActiveTouches() {
        val client = touchClient
        for (ap in activePointers.values) {
            if (ap.widget.modCommand != 0) {
                client?.sendModCommand(ap.widget.modCommand, 0)
            } else {
                client?.sendTouchUp(ap.slot)
                freeSlot(ap.slot)
            }
        }
        activePointers.clear()
        for (slot in toggledButtons.values) {
            client?.sendTouchUp(slot)
            freeSlot(slot)
        }
        toggledButtons.clear()
        for (cmd in toggledModCmds.values) {
            client?.sendModCommand(cmd, 0)
        }
        toggledModCmds.clear()
        client?.sendResetAll()
        invalidate()
    }

    private fun widgetRectPx(w: ControlWidget, out: RectF) {
        val vw = width.toFloat().coerceAtLeast(1f)
        val vh = height.toFloat().coerceAtLeast(1f)
        val cx = w.x * vw
        val cy = w.y * vh
        val hPx = w.size * vh
        val wPx = if (w.type == ControlType.CAMERA_PAD || w.rectShape) hPx * w.widthRatio else hPx
        out.set(cx - wPx * 0.5f, cy - hPx * 0.5f, cx + wPx * 0.5f, cy + hPx * 0.5f)
    }

    // Smart Play-Mode hit test: explicit buttons/skills beat joystick halo so CREEP/SHOP/BUY/HOME never get stolen!
    // Overlapping buttons are resolved by RELATIVE distance (d / radius) so a small CREEP/TOWER button
    // nested inside the big ATK button can never steal the ATK press (that made normal attack hit minions!)
    private fun hitTestPlayWidget(px: Float, py: Float): ControlWidget? {
        var bestBtnExact: ControlWidget? = null
        var bestBtnExactScore = Float.MAX_VALUE
        var bestBtnHalo: ControlWidget? = null
        var bestBtnHaloScore = Float.MAX_VALUE

        var bestJoy: ControlWidget? = null
        var bestJoyDist = Float.MAX_VALUE
        val haloMargin = 14f * density

        for (w in widgets) {
            if (w.type == ControlType.CAMERA_PAD) continue
            widgetRectPx(w, tmpRectF)
            val cx = tmpRectF.centerX()
            val cy = tmpRectF.centerY()
            val d = hypot(px - cx, py - cy)

            if (w.type == ControlType.JOYSTICK) {
                val joyR = tmpRectF.height() * (if (w.floating) 0.72f else 0.54f) + haloMargin
                if (d <= joyR && d < bestJoyDist) {
                    bestJoy = w
                    bestJoyDist = d
                }
                continue
            }

            if (w.rectShape) {
                val halfH = (tmpRectF.height() * 0.5f).coerceAtLeast(1f)
                if (tmpRectF.contains(px, py)) {
                    val score = d / halfH
                    if (score < bestBtnExactScore) {
                        bestBtnExact = w
                        bestBtnExactScore = score
                    }
                } else {
                    tmpRectF.inset(-haloMargin, -haloMargin)
                    if (tmpRectF.contains(px, py)) {
                        val score = d / halfH
                        if (score < bestBtnHaloScore) {
                            bestBtnHalo = w
                            bestBtnHaloScore = score
                        }
                    }
                }
            } else {
                val exactR = (tmpRectF.height() * 0.54f).coerceAtLeast(1f)
                if (d <= exactR) {
                    val score = d / exactR
                    if (score < bestBtnExactScore) {
                        bestBtnExact = w
                        bestBtnExactScore = score
                    }
                } else if (d <= exactR + haloMargin) {
                    val score = d / (exactR + haloMargin)
                    if (score < bestBtnHaloScore) {
                        bestBtnHalo = w
                        bestBtnHaloScore = score
                    }
                }
            }
        }

        if (bestBtnExact != null) return bestBtnExact
        if (bestJoy != null && bestJoyDist <= (bestJoy.size * height * 0.50f)) return bestJoy
        if (bestBtnHalo != null) return bestBtnHalo
        if (bestJoy != null) return bestJoy

        // Fallback to Camera Pad if no button/joystick/skill was hit
        for (w in widgets) {
            if (w.type == ControlType.CAMERA_PAD) {
                widgetRectPx(w, tmpRectF)
                if (tmpRectF.contains(px, py)) return w
            }
        }
        return null
    }

    private fun hitTestEditWidget(px: Float, py: Float): ControlWidget? {
        var best: ControlWidget? = null
        var bestDist = Float.MAX_VALUE

        for (w in widgets) {
            if (w.type == ControlType.CAMERA_PAD) continue
            widgetRectPx(w, tmpRectF)
            val cx = tmpRectF.centerX()
            val cy = tmpRectF.centerY()
            val d = hypot(px - cx, py - cy)
            val r = max(tmpRectF.height() * 0.54f, 30f * density)
            if (d <= r && d < bestDist) {
                best = w
                bestDist = d
            }
        }
        if (best != null) return best

        for (w in widgets) {
            if (w.type == ControlType.CAMERA_PAD) {
                widgetRectPx(w, tmpRectF)
                if (tmpRectF.contains(px, py)) return w
            }
        }
        return null
    }

    private fun hitTestTargetMarker(px: Float, py: Float): ControlWidget? {
        val vw = width.toFloat()
        val vh = height.toFloat()
        val hitR = 34f * density
        var best: ControlWidget? = null
        var bestDist = Float.MAX_VALUE
        for (w in widgets) {
            val tx = w.targetX * vw
            val ty = w.targetY * vh
            val d = hypot(px - tx, py - ty)
            if (d <= hitR && d < bestDist) {
                best = w
                bestDist = d
            }
        }
        return best
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) {
            val edgeW = (44f * density).toInt()
            val bandH = min(h, (195f * density).toInt())
            val bandTop = ((h - bandH) * 0.75f).toInt().coerceAtLeast(0)
            val rects = listOf(
                Rect(0, bandTop, edgeW, bandTop + bandH),
                Rect(w - edgeW, bandTop, w, bandTop + bandH)
            )
            ViewCompat.setSystemGestureExclusionRects(this, rects)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (width <= 0 || height <= 0) return true
        parent?.requestDisallowInterceptTouchEvent(true)
        return if (editMode) handleEditTouch(event) else handlePlayTouch(event)
    }

    // ==================== EDIT MODE TOUCH ====================
    private fun handleEditTouch(event: MotionEvent): Boolean {
        val action = event.actionMasked
        val idx = event.actionIndex
        val pid = event.getPointerId(idx)
        val px = event.getX(idx)
        val py = event.getY(idx)
        val vw = width.toFloat()
        val vh = height.toFloat()
        val handleHitRadius = 34f * density

        when (action) {
            MotionEvent.ACTION_DOWN -> {
                editDragPointerId = pid
                editDragMode = EditDragMode.NONE

                if (editLayer == EditLayer.MAP_TARGETS) {
                    // In MAP_TARGETS mode: grab ANY orange 🎯 target marker directly!
                    val hitTarget = hitTestTargetMarker(px, py)
                    if (hitTarget != null) {
                        selectedWidgetId = hitTarget.id
                        editDragMode = EditDragMode.MOVE_TARGET
                        editOffsetX = hitTarget.targetX * vw - px
                        editOffsetY = hitTarget.targetY * vh - py
                        onSelectionChanged?.invoke(hitTarget)
                        invalidate()
                        return true
                    }
                    // Or if a button is already selected, tapping ANYWHERE on the game screenshot snaps its target there!
                    val sel = widgets.firstOrNull { it.id == selectedWidgetId }
                    if (sel != null) {
                        sel.targetX = (px / vw).coerceIn(0.01f, 0.99f)
                        sel.targetY = (py / vh).coerceIn(0.01f, 0.99f)
                        editDragMode = EditDragMode.MOVE_TARGET
                        editOffsetX = 0f
                        editOffsetY = 0f
                        onLayoutMutated?.invoke()
                        invalidate()
                        return true
                    }
                    // Otherwise allow selecting by tapping a button visual
                    val hitBtn = hitTestEditWidget(px, py)
                    selectedWidgetId = hitBtn?.id
                    onSelectionChanged?.invoke(hitBtn)
                    invalidate()
                    return true
                }

                // LAYOUT_BUTTONS mode: move/resize phone buttons freely while LDPlayer targets stay LOCKED!
                val sel = widgets.firstOrNull { it.id == selectedWidgetId }
                if (sel != null) {
                    // 1. Still allow grabbing the selected button's orange 🎯 target crosshair directly
                    val txPx = sel.targetX * vw
                    val tyPx = sel.targetY * vh
                    if (hypot(px - txPx, py - tyPx) <= 28f * density &&
                        hypot(sel.x * vw - txPx, sel.y * vh - tyPx) > 22f * density
                    ) {
                        editDragMode = EditDragMode.MOVE_TARGET
                        editOffsetX = txPx - px
                        editOffsetY = tyPx - py
                        invalidate()
                        return true
                    }

                    // 2. Check bottom-right direct Resize Handle ⤢
                    widgetRectPx(sel, tmpRectF)
                    val hx = tmpRectF.right + 10f
                    val hy = tmpRectF.bottom + 10f
                    if (hypot(px - hx, py - hy) <= handleHitRadius) {
                        editDragMode = EditDragMode.RESIZE_WIDGET
                        editStartDist = hypot(px - tmpRectF.centerX(), py - tmpRectF.centerY()).coerceAtLeast(24f)
                        editStartSize = sel.size
                        invalidate()
                        return true
                    }
                }

                // 3. Select & drag phone button (NEVER alters targetX/targetY — skill hits stay 100% locked!)
                val hit = hitTestEditWidget(px, py)
                if (hit != null) {
                    selectedWidgetId = hit.id
                    editDragMode = EditDragMode.MOVE_WIDGET
                    editOffsetX = hit.x * vw - px
                    editOffsetY = hit.y * vh - py
                    onSelectionChanged?.invoke(hit)
                } else {
                    selectedWidgetId = null
                    editDragMode = EditDragMode.NONE
                    onSelectionChanged?.invoke(null)
                }
                invalidate()
            }

            MotionEvent.ACTION_MOVE -> {
                val pIdx = event.findPointerIndex(editDragPointerId)
                if (pIdx >= 0) {
                    val mx = event.getX(pIdx)
                    val my = event.getY(pIdx)
                    val sel = widgets.firstOrNull { it.id == selectedWidgetId } ?: return true
                    when (editDragMode) {
                        EditDragMode.MOVE_TARGET -> {
                            sel.targetX = ((mx + editOffsetX) / vw).coerceIn(0.01f, 0.99f)
                            sel.targetY = ((my + editOffsetY) / vh).coerceIn(0.01f, 0.99f)
                        }
                        EditDragMode.RESIZE_WIDGET -> {
                            val cx = sel.x * vw
                            val cy = sel.y * vh
                            val curDist = hypot(mx - cx, my - cy).coerceAtLeast(16f)
                            val scale = curDist / editStartDist
                            sel.size = (editStartSize * scale).coerceIn(0.06f, 0.85f)
                        }
                        EditDragMode.MOVE_WIDGET -> {
                            // ONLY moves phone layout position (x, y) — targetX/targetY stay LOCKED on the game button!
                            sel.x = ((mx + editOffsetX) / vw).coerceIn(0.02f, 0.98f)
                            sel.y = ((my + editOffsetY) / vh).coerceIn(0.04f, 0.96f)
                        }
                        EditDragMode.NONE -> {}
                    }
                    invalidate()
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (pid == editDragPointerId || action == MotionEvent.ACTION_CANCEL) {
                    val prevMode = editDragMode
                    editDragPointerId = -1
                    editDragMode = EditDragMode.NONE
                    if (prevMode != EditDragMode.NONE) {
                        onLayoutMutated?.invoke()
                        val sel = widgets.firstOrNull { it.id == selectedWidgetId }
                        onSelectionChanged?.invoke(sel)
                    }
                }
            }
        }
        return true
    }

    // ==================== PLAY MODE MULTI-TOUCH ====================
    private fun handlePlayTouch(event: MotionEvent): Boolean {
        val action = event.actionMasked
        when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val idx = event.actionIndex
                val pid = event.getPointerId(idx)
                val px = event.getX(idx)
                val py = event.getY(idx)
                onPlayPointerDown(pid, px, py)
            }

            MotionEvent.ACTION_MOVE -> {
                val count = event.pointerCount
                for (i in 0 until count) {
                    val pid = event.getPointerId(i)
                    val ap = activePointers[pid] ?: continue
                    onPlayPointerMove(ap, event.getX(i), event.getY(i))
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val idx = event.actionIndex
                val pid = event.getPointerId(idx)
                onPlayPointerUp(pid)
            }

            MotionEvent.ACTION_CANCEL -> {
                releaseAllActiveTouches()
            }
        }
        invalidate()
        return true
    }

    private fun onPlayPointerDown(pid: Int, px: Float, py: Float) {
        activePointers.remove(pid)?.let { stale ->
            touchClient?.sendTouchUp(stale.slot)
            freeSlot(stale.slot)
        }
        val hit = hitTestPlayWidget(px, py) ?: return

        if (hit.type == ControlType.BUTTON && hit.modCommand != 0) {
            if (hit.toggleMode) {
                val activeCmd = toggledModCmds.remove(hit.id)
                if (activeCmd != null) {
                    touchClient?.sendModCommand(hit.modCommand, 0)
                } else {
                    toggledModCmds[hit.id] = hit.modCommand
                    touchClient?.sendModCommand(hit.modCommand, 1)
                }
            } else {
                val ap = ActivePointer(pid, hit, -1, px, py, px, py, px, py)
                activePointers[pid] = ap
                touchClient?.sendModCommand(hit.modCommand, 1)
            }
            if (hapticEnabled) performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            return
        }

        if (hit.type == ControlType.BUTTON && hit.toggleMode && !hit.lockAim) {
            val existingSlot = toggledButtons.remove(hit.id)
            if (existingSlot != null) {
                touchClient?.sendTouchUp(existingSlot)
                freeSlot(existingSlot)
                if (hapticEnabled) performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                return
            } else {
                val slot = allocSlot()
                if (slot < 0) return
                toggledButtons[hit.id] = slot
                touchClient?.sendTouchDown(slot, hit.effectiveTargetX(), hit.effectiveTargetY())
                if (hapticEnabled) performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                return
            }
        }

        val slot = allocSlot()
        if (slot < 0) return

        val vw = width.toFloat()
        val vh = height.toFloat()

        when (hit.type) {
            ControlType.BUTTON -> {
                val ap = ActivePointer(pid, hit, slot, px, py, px, py, px, py, hasStartedAiming = false)
                activePointers[pid] = ap
                touchClient?.sendTouchDown(slot, hit.effectiveTargetX(), hit.effectiveTargetY())
                if (hapticEnabled) performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            }

            ControlType.JOYSTICK -> {
                val ox = if (hit.floating) px else hit.x * vw
                val oy = if (hit.floating) py else hit.y * vh
                val ap = ActivePointer(pid, hit, slot, ox, oy, px, py, px, py)
                activePointers[pid] = ap
                val tx = hit.effectiveTargetX()
                val ty = hit.effectiveTargetY()
                touchClient?.sendTouchDown(slot, tx, ty)
                if (!hit.floating) {
                    emitJoystickMove(ap)
                }
            }

            ControlType.SKILL_AIM -> {
                val ap = ActivePointer(pid, hit, slot, px, py, px, py, px, py, hasStartedAiming = false)
                activePointers[pid] = ap
                touchClient?.sendTouchDown(slot, hit.effectiveTargetX(), hit.effectiveTargetY())
                if (hapticEnabled) performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            }

            ControlType.CAMERA_PAD -> {
                val anchorX = hit.effectiveTargetX().coerceIn(0.25f, 0.85f)
                val anchorY = hit.effectiveTargetY().coerceIn(0.20f, 0.80f)
                val ap = ActivePointer(pid, hit, slot, px, py, px, py, px, py, anchorX, anchorY)
                activePointers[pid] = ap
                touchClient?.sendTouchDown(slot, anchorX, anchorY)
            }
        }
    }

    private fun onPlayPointerMove(ap: ActivePointer, px: Float, py: Float) {
        val vw = width.toFloat()
        val vh = height.toFloat()

        when (ap.widget.type) {
            ControlType.BUTTON -> {
                ap.currX = px
                ap.currY = py
                if (ap.widget.lockAim) emitAimMove(ap, px, py)
            }

            ControlType.JOYSTICK -> {
                ap.currX = px
                ap.currY = py
                emitJoystickMove(ap)
            }

            ControlType.SKILL_AIM -> emitAimMove(ap, px, py)

            ControlType.CAMERA_PAD -> {
                val dx = (px - ap.lastX) / vw
                val dy = (py - ap.lastY) / vh
                ap.lastX = px
                ap.lastY = py
                ap.currX = px
                ap.currY = py

                var nextX = ap.camNormX + dx * ap.widget.sensitivity
                var nextY = ap.camNormY + dy * ap.widget.sensitivity

                if (nextX < 0.12f || nextX > 0.92f || nextY < 0.10f || nextY > 0.90f) {
                    touchClient?.sendTouchUp(ap.slot)
                    val anchorX = ap.widget.effectiveTargetX().coerceIn(0.30f, 0.82f)
                    val anchorY = ap.widget.effectiveTargetY().coerceIn(0.22f, 0.78f)
                    ap.camNormX = anchorX
                    ap.camNormY = anchorY
                    touchClient?.sendTouchDown(ap.slot, anchorX, anchorY)
                    nextX = (anchorX + dx * ap.widget.sensitivity).coerceIn(0.12f, 0.92f)
                    nextY = (anchorY + dy * ap.widget.sensitivity).coerceIn(0.10f, 0.90f)
                }

                ap.camNormX = nextX
                ap.camNormY = nextY
                touchClient?.sendTouchMove(ap.slot, nextX, nextY)
            }
        }
    }

    /**
     * Shared aim/flick emitter for SKILL_AIM widgets AND for BUTTONs with lockAim enabled.
     * Tap (inside 22dp deadzone) = pure stationary auto-cast.
     * Hold + drag        = flick toward the wanted target (hero lock / skill direction).
     */
    private fun emitAimMove(ap: ActivePointer, px: Float, py: Float) {
        ap.currX = px
        ap.currY = py
        val dx = px - ap.originX
        val dy = py - ap.originY
        val dist = hypot(dx, dy)

        // 22dp Auto-Cast Tap Deadzone: tapping anywhere = 100% pure stationary Auto-Cast!
        val deadzonePx = 22f * density
        if (!ap.hasStartedAiming) {
            if (dist < deadzonePx) return
            ap.hasStartedAiming = true
        }

        // Fixed ~120dp full-sweep reference: a normal thumb flick now reaches the full drag radius
        // (the old size-based value needed a 400px+ swipe, so flicks barely moved the in-game touch)
        val maxDragPx = 120f * density
        val effectiveDist = (dist - deadzonePx * 0.65f).coerceAtLeast(0f)
        val ratio = min(effectiveDist / maxDragPx, 1f)
        val ux = if (dist > 0.5f) (dx / dist) * ratio else 0f
        val uy = if (dist > 0.5f) (dy / dist) * ratio else 0f

        val ldDragX = ux * (ap.widget.dragRadius / 1.778f)
        val ldDragY = uy * ap.widget.dragRadius
        val outX = (ap.widget.effectiveTargetX() + ldDragX).coerceIn(0.01f, 0.99f)
        val outY = (ap.widget.effectiveTargetY() + ldDragY).coerceIn(0.01f, 0.99f)
        touchClient?.sendTouchMove(ap.slot, outX, outY)
    }

    private fun emitJoystickMove(ap: ActivePointer) {
        val vh = height.toFloat()
        val radiusPx = (ap.widget.size * vh * 0.48f).coerceAtLeast(32f)
        val dx = ap.currX - ap.originX
        val dy = ap.currY - ap.originY
        val dist = hypot(dx, dy)
        val normDist = min(dist / radiusPx, 1f)

        val ux: Float
        val uy: Float
        if (normDist < 0.05f || dist < 1f) {
            ux = 0f
            uy = 0f
        } else {
            val scaled = (normDist - 0.05f) / 0.95f
            ux = (dx / dist) * scaled
            uy = (dy / dist) * scaled
        }

        val outX = (ap.widget.effectiveTargetX() + ux * (ap.widget.dragRadius / 1.778f)).coerceIn(0.01f, 0.99f)
        val outY = (ap.widget.effectiveTargetY() + uy * ap.widget.dragRadius).coerceIn(0.01f, 0.99f)
        touchClient?.sendTouchMove(ap.slot, outX, outY)
    }

    private fun onPlayPointerUp(pid: Int) {
        val ap = activePointers.remove(pid) ?: return
        if (ap.widget.modCommand != 0) {
            touchClient?.sendModCommand(ap.widget.modCommand, 0)
            return
        }
        touchClient?.sendTouchUp(ap.slot)
        freeSlot(ap.slot)
    }

    // ==================== RENDERING (120Hz ZERO-ALLOC) ====================
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 0f || vh <= 0f) return

        canvas.drawColor(0xFF090D16.toInt())

        val bmp = backgroundScreenshot
        if (bmp != null && ((editMode && showBackgroundInEdit) || (!editMode && showBackgroundInPlay))) {
            srcRect.set(0, 0, bmp.width, bmp.height)
            dstRect.set(0, 0, width, height)
            bgPaint.alpha = when {
                !editMode -> 80
                editLayer == EditLayer.MAP_TARGETS -> 220
                else -> 135
            }
            canvas.drawBitmap(bmp, srcRect, dstRect, bgPaint)
        }

        if (editMode) {
            val step = vh / 12f
            var gx = step
            while (gx < vw) {
                canvas.drawLine(gx, 0f, gx, vh, gridPaint)
                gx += step
            }
            var gy = step
            while (gy < vh) {
                canvas.drawLine(0f, gy, vw, gy, gridPaint)
                gy += step
            }
        }

        // Draw Camera Pads first, then buttons/joysticks/skills
        for (w in widgets) {
            if (w.type == ControlType.CAMERA_PAD) drawWidget(canvas, w)
        }
        for (w in widgets) {
            if (w.type != ControlType.CAMERA_PAD) drawWidget(canvas, w)
        }

        // In MAP_TARGETS mode: draw ALL LDPlayer target anchors prominently on top!
        if (editMode && editLayer == EditLayer.MAP_TARGETS) {
            for (w in widgets) {
                if (w.modCommand == 0) {
                    drawTargetAnchor(canvas, w, isSelected = (w.id == selectedWidgetId))
                }
            }
        }
    }

    private fun drawTargetAnchor(canvas: Canvas, w: ControlWidget, isSelected: Boolean) {
        val vw = width.toFloat()
        val vh = height.toFloat()
        val bx = w.x * vw
        val by = w.y * vh
        val tx = w.targetX * vw
        val ty = w.targetY * vh

        // Tether line linking phone button -> LDPlayer target spot
        dashPaint.color = if (isSelected) 0xFFF59E0B.toInt() else 0x88F59E0B.toInt()
        canvas.drawLine(bx, by, tx, ty, dashPaint)

        val r = (if (isSelected) 22f else 17f) * density
        fillPaint.color = if (isSelected) 0xCCF59E0B.toInt() else 0x88F59E0B.toInt()
        canvas.drawCircle(tx, ty, r, fillPaint)

        strokePaint.color = if (isSelected) Color.WHITE else 0xFFF59E0B.toInt()
        strokePaint.strokeWidth = if (isSelected) 3.5f else 2.5f
        canvas.drawCircle(tx, ty, r, strokePaint)

        // Crosshair ticks
        val tick = r + 7f * density
        canvas.drawLine(tx - tick, ty, tx - r * 0.45f, ty, strokePaint)
        canvas.drawLine(tx + r * 0.45f, ty, tx + tick, ty, strokePaint)
        canvas.drawLine(tx, ty - tick, tx, ty - r * 0.45f, strokePaint)
        canvas.drawLine(tx, ty + r * 0.45f, tx, ty + tick, strokePaint)

        // Label inside target circle
        textPaint.color = 0xFF090D16.toInt()
        textPaint.textSize = (if (isSelected) 11f else 9.5f) * density
        val textY = ty - (textPaint.descent() + textPaint.ascent()) * 0.5f
        canvas.drawText(w.label, tx, textY, textPaint)
    }

    private fun findActivePointerFor(widgetId: String): ActivePointer? {
        for (ap in activePointers.values) {
            if (ap.widget.id == widgetId) return ap
        }
        return null
    }

    private fun withAlpha(color: Int, alphaFraction: Float): Int {
        val a = (alphaFraction.coerceIn(0f, 1f) * 255f).toInt()
        return Color.argb(a, Color.red(color), Color.green(color), Color.blue(color))
    }

    private fun drawWidget(canvas: Canvas, w: ControlWidget) {
        val vw = width.toFloat()
        val vh = height.toFloat()
        val active = findActivePointerFor(w.id)
        val isToggled = toggledButtons.containsKey(w.id) || toggledModCmds.containsKey(w.id)
        val isPressed = active != null || isToggled
        val isSelected = editMode && w.id == selectedWidgetId
        // Dim phone buttons slightly when in MAP_TARGETS mode so the game screenshot + orange targets stand out!
        val dimFactor = if (editMode && editLayer == EditLayer.MAP_TARGETS) 0.42f else 1.0f
        val alpha = (w.opacity * dimFactor).coerceIn(0.12f, 1f)

        widgetRectPx(w, tmpRectF)
        val cx = tmpRectF.centerX()
        val cy = tmpRectF.centerY()
        val radius = tmpRectF.height() * 0.5f

        when (w.type) {
            ControlType.CAMERA_PAD -> {
                fillPaint.color = withAlpha(w.color, if (isPressed) alpha * 0.35f else alpha * 0.14f)
                canvas.drawRoundRect(tmpRectF, 28f, 28f, fillPaint)

                dashPaint.color = withAlpha(w.color, if (editMode || isPressed) 0.75f else alpha * 0.45f)
                canvas.drawRoundRect(tmpRectF, 28f, 28f, dashPaint)

                if (editMode || alpha > 0.22f) {
                    textPaint.color = withAlpha(0xFFFFFFFF.toInt(), if (editMode) 0.75f else alpha * 0.55f)
                    textPaint.textSize = (vh * 0.032f).coerceIn(20f, 36f)
                    canvas.drawText(w.label, cx, cy + textPaint.textSize * 0.35f, textPaint)
                }

                if (active != null) {
                    fillPaint.color = withAlpha(w.color, 0.55f)
                    canvas.drawCircle(active.currX, active.currY, 26f, fillPaint)
                    strokePaint.color = withAlpha(0xFFFFFFFF.toInt(), 0.85f)
                    strokePaint.strokeWidth = 3f
                    canvas.drawCircle(active.currX, active.currY, 34f, strokePaint)
                }
            }

            ControlType.JOYSTICK -> {
                val baseX = if (active != null && w.floating) active.originX else cx
                val baseY = if (active != null && w.floating) active.originY else cy

                fillPaint.color = withAlpha(0xFF0F172A.toInt(), alpha * 0.58f)
                canvas.drawCircle(baseX, baseY, radius, fillPaint)

                strokePaint.color = withAlpha(w.color, if (isPressed) 0.95f else alpha * 0.65f)
                strokePaint.strokeWidth = if (isPressed) 5f else 3.5f
                canvas.drawCircle(baseX, baseY, radius, strokePaint)

                strokePaint.color = withAlpha(w.color, alpha * 0.25f)
                strokePaint.strokeWidth = 2f
                val rIn = radius * 0.72f
                canvas.drawLine(baseX - rIn, baseY, baseX + rIn, baseY, strokePaint)
                canvas.drawLine(baseX, baseY - rIn, baseX, baseY + rIn, strokePaint)

                var knobX = baseX
                var knobY = baseY
                if (active != null) {
                    val dx = active.currX - baseX
                    val dy = active.currY - baseY
                    val d = hypot(dx, dy)
                    val maxR = radius * 0.68f
                    if (d > maxR && d > 0.1f) {
                        knobX = baseX + (dx / d) * maxR
                        knobY = baseY + (dy / d) * maxR
                    } else {
                        knobX = active.currX
                        knobY = active.currY
                    }
                    strokePaint.color = withAlpha(w.color, 0.75f)
                    strokePaint.strokeWidth = 6f
                    canvas.drawLine(baseX, baseY, knobX, knobY, strokePaint)
                }

                val knobR = radius * 0.36f
                fillPaint.color = withAlpha(w.color, if (isPressed) 0.92f else alpha * 0.78f)
                canvas.drawCircle(knobX, knobY, knobR, fillPaint)
                strokePaint.color = withAlpha(0xFFFFFFFF.toInt(), if (isPressed) 0.95f else alpha * 0.65f)
                strokePaint.strokeWidth = 3f
                canvas.drawCircle(knobX, knobY, knobR, strokePaint)
            }

            ControlType.BUTTON, ControlType.SKILL_AIM -> {
                val scale = if (isPressed) 0.92f else 1.0f
                val drawR = radius * scale

                if (isPressed) {
                    glowPaint.color = withAlpha(w.color, 0.55f)
                    glowPaint.strokeWidth = 10f
                    if (w.rectShape) {
                        canvas.drawRoundRect(tmpRectF, 24f, 24f, glowPaint)
                    } else {
                        canvas.drawCircle(cx, cy, drawR + 6f, glowPaint)
                    }
                }

                fillPaint.color = withAlpha(w.color, if (isPressed) 0.65f else alpha * 0.28f)
                strokePaint.color = withAlpha(w.color, if (isPressed) 1.0f else alpha * 0.92f)
                strokePaint.strokeWidth = if (isPressed) 5.5f else 3.5f

                if (w.rectShape) {
                    canvas.drawRoundRect(tmpRectF, 22f, 22f, fillPaint)
                    canvas.drawRoundRect(tmpRectF, 22f, 22f, strokePaint)
                } else {
                    canvas.drawCircle(cx, cy, drawR, fillPaint)
                    canvas.drawCircle(cx, cy, drawR, strokePaint)
                }

                val isAimWidget = w.type == ControlType.SKILL_AIM || (w.type == ControlType.BUTTON && w.lockAim)
                if (isAimWidget && active != null && active.hasStartedAiming) {
                    val aimR = radius * 1.85f
                    strokePaint.color = withAlpha(w.color, 0.55f)
                    strokePaint.strokeWidth = 2.5f
                    canvas.drawCircle(active.originX, active.originY, aimR, strokePaint)

                    val dx = active.currX - active.originX
                    val dy = active.currY - active.originY
                    val d = hypot(dx, dy)
                    val cDist = min(d, aimR)
                    val ax = if (d > 1f) active.originX + (dx / d) * cDist else active.originX
                    val ay = if (d > 1f) active.originY + (dy / d) * cDist else active.originY
                    strokePaint.color = withAlpha(0xFFFFFFFF.toInt(), 0.92f)
                    strokePaint.strokeWidth = 5f
                    canvas.drawLine(active.originX, active.originY, ax, ay, strokePaint)
                    fillPaint.color = withAlpha(w.color, 0.95f)
                    canvas.drawCircle(ax, ay, 14f, fillPaint)
                }

                textPaint.color = withAlpha(0xFFFFFFFF.toInt(), if (isPressed) 1f else (alpha + 0.18f).coerceAtMost(1f))
                textPaint.textSize = (drawR * 0.54f).coerceIn(20f, 44f)
                val textY = cy - (textPaint.descent() + textPaint.ascent()) * 0.5f
                canvas.drawText(w.label, cx, textY, textPaint)

                if (w.type == ControlType.SKILL_AIM || w.lockAim || w.toggleMode || w.modCommand != 0) {
                    subTextPaint.color = withAlpha(0xFFFFFFFF.toInt(), 0.8f * dimFactor)
                    subTextPaint.textSize = (drawR * 0.26f).coerceIn(13f, 21f)
                    val badge = when {
                        w.type == ControlType.SKILL_AIM -> "AIM"
                        w.lockAim -> "LOCK"
                        w.modCommand != 0 && w.toggleMode -> if (isToggled) "BLK ON" else "TOGGLE"
                        w.modCommand != 0 -> if (isPressed) "BLOCK!" else "HOLD"
                        isToggled -> "LOCK"
                        else -> "HOLD"
                    }
                    canvas.drawText(badge, cx, cy + drawR * 0.65f, subTextPaint)
                }
            }
        }

        // Selection visuals in LAYOUT_BUTTONS mode
        if (isSelected && editLayer == EditLayer.LAYOUT_BUTTONS) {
            dashPaint.color = 0xFF38BDF8.toInt()
            val pad = 10f
            tmpRectF.inset(-pad, -pad)
            canvas.drawRoundRect(tmpRectF, 24f, 24f, dashPaint)

            // Direct Drag-to-Resize Handle ⤢
            val hx = tmpRectF.right
            val hy = tmpRectF.bottom
            val hr = 14f * density
            fillPaint.color = 0xFF38BDF8.toInt()
            canvas.drawCircle(hx, hy, hr, fillPaint)
            strokePaint.color = Color.WHITE
            strokePaint.strokeWidth = 2.5f
            canvas.drawCircle(hx, hy, hr, strokePaint)
            textPaint.color = 0xFF090D16.toInt()
            textPaint.textSize = 13f * density
            val hyText = hy - (textPaint.descent() + textPaint.ascent()) * 0.5f
            canvas.drawText("⤢", hx, hyText, textPaint)

            // Show where this button's LOCKED LDPlayer target is (even when moved away!)
            val txPx = w.targetX * vw
            val tyPx = w.targetY * vh
            if (hypot(cx - txPx, cy - tyPx) > 10f * density) {
                drawTargetAnchor(canvas, w, isSelected = true)
            }

            subTextPaint.color = 0xFF38BDF8.toInt()
            subTextPaint.textSize = 11f * density
            val infoTxt = "ปุ่ม: ${(w.x * 100).toInt()},${(w.y * 100).toInt()} → จุดเกม: ${(w.targetX * 100).toInt()},${(w.targetY * 100).toInt()}"
            canvas.drawText(infoTxt, cx, (tmpRectF.top - 8f * density).coerceAtLeast(24f * density), subTextPaint)
        }
    }
}
