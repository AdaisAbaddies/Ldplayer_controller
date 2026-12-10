package com.ldtouch.controller

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.ldtouch.controller.model.ControlProfile
import com.ldtouch.controller.model.ControlType
import com.ldtouch.controller.model.ControlWidget
import com.ldtouch.controller.model.ProfileStorage
import com.ldtouch.controller.net.TouchClient
import com.ldtouch.controller.net.TransportMode
import com.ldtouch.controller.ui.ControllerView
import com.ldtouch.controller.ui.EditLayer

class MainActivity : AppCompatActivity() {

    private lateinit var controllerView: ControllerView
    private lateinit var touchClient: TouchClient

    private lateinit var playHudBar: LinearLayout
    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var editTopBar: HorizontalScrollView
    private lateinit var tabTargetsBtn: TextView
    private lateinit var tabLayoutBtn: TextView
    private lateinit var inspectorScroll: ScrollView
    private lateinit var inspectorContainer: LinearLayout

    private var profiles: MutableList<ControlProfile> = mutableListOf()
    private lateinit var activeProfile: ControlProfile

    private var currentConnLabel: String = "Disconnected"
    private var currentConnected: Boolean = false
    private var currentRttMs: Double = -1.0
    private var hudDimmed: Boolean = false

    private val palette = intArrayOf(
        0xFF00E5A0.toInt(), // Neon Mint
        0xFFFF5252.toInt(), // Coral Red
        0xFF38BDF8.toInt(), // Sky Cyan
        0xFFF59E0B.toInt(), // Amber Gold
        0xFFA855F7.toInt(), // Violet
        0xFF22C55E.toInt()  // Green
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyImmersiveFullscreen()

        profiles = ProfileStorage.loadProfiles(this)
        val savedId = ProfileStorage.getActiveProfileId(this)
        activeProfile = profiles.firstOrNull { it.id == savedId } ?: profiles.first()

        touchClient = TouchClient(
            onStateChanged = { connected, label ->
                runOnUiThread {
                    currentConnected = connected
                    if (connected) sendPriorityHero()  // re-apply saved config
                    currentConnLabel = label
                    if (!connected) currentRttMs = -1.0
                    updateStatusHud()
                }
            },
            onPingUpdated = { rttMs ->
                runOnUiThread {
                    currentRttMs = rttMs
                    updateStatusHud()
                }
            },
            onWifiHostResolved = { host ->
                ProfileStorage.setLastWifiHost(this@MainActivity, host)
            }
        )

        val root = FrameLayout(this).apply {
            setBackgroundColor(0xFF090D16.toInt())
        }

        // 1. Fullscreen 120Hz Multi-Touch Controller Canvas
        controllerView = ControllerView(this).apply {
            touchClient = this@MainActivity.touchClient
            hapticEnabled = ProfileStorage.isHapticEnabled(this@MainActivity)
            widgets = activeProfile.widgets
            onSelectionChanged = { selected ->
                rebuildInspector(selected)
            }
            onLayoutMutated = {
                ProfileStorage.saveProfiles(this@MainActivity, profiles)
            }
        }
        root.addView(
            controllerView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        // 2. Compact Floating HUD Pill (Play Mode)
        playHudBar = buildPlayHudBar()
        root.addView(
            playHudBar,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply {
                topMargin = dp(8)
            }
        )

        // 3. Edit Mode Top Toolbar
        editTopBar = buildEditTopBar()
        editTopBar.visibility = View.GONE
        root.addView(
            editTopBar,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply {
                topMargin = dp(6)
            }
        )

        // 4. Smart Opposite-Side Vertical Inspector Card (NEVER covers the button you are editing!)
        inspectorContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        inspectorScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            background = pillBg(0xEB0F172A.toInt(), 0xFF38BDF8.toInt(), dp(14))
            visibility = View.GONE
            addView(inspectorContainer)
        }
        root.addView(
            inspectorScroll,
            FrameLayout.LayoutParams(
                dp(236),
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.START or Gravity.CENTER_VERTICAL
            ).apply {
                marginStart = dp(10)
                marginEnd = dp(10)
                topMargin = dp(48)
                bottomMargin = dp(10)
            }
        )

        setContentView(root)
        updateStatusHud()

        // Auto-connect using saved mode (USB / Hybrid USB+Wi-Fi failover / Wi-Fi)
        val lastWifiHost = ProfileStorage.getLastWifiHost(this)
        val lastMode = when (ProfileStorage.getLastMode(this)) {
            "WIFI_UDP" -> TransportMode.WIFI_UDP
            "WIFI_TCP" -> TransportMode.WIFI_TCP
            "HYBRID" -> TransportMode.HYBRID
            else -> TransportMode.USB_TCP
        }
        touchClient.connect(if (lastMode == TransportMode.USB_TCP) "127.0.0.1" else lastWifiHost, lastMode)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveFullscreen()
    }

    override fun onPause() {
        super.onPause()
        controllerView.releaseAllActiveTouches()
    }

    override fun onDestroy() {
        super.onDestroy()
        controllerView.releaseAllActiveTouches()
        touchClient.disconnect()
    }

    private fun applyImmersiveFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val ctrl = WindowInsetsControllerCompat(window, window.decorView)
        ctrl.hide(WindowInsetsCompat.Type.systemBars())
        ctrl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun pillBg(fillColor: Int, strokeColor: Int, radiusPx: Int = dp(16)): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx.toFloat()
            setColor(fillColor)
            setStroke(dp(1), strokeColor)
        }

    private fun makeChip(
        text: String,
        bgColor: Int = 0xFF1E293B.toInt(),
        textColor: Int = Color.WHITE,
        strokeColor: Int = 0xFF334155.toInt(),
        onClick: () -> Unit
    ): TextView = TextView(this).apply {
        this.text = text
        setTextColor(textColor)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setPadding(dp(9), dp(6), dp(9), dp(6))
        background = pillBg(bgColor, strokeColor, dp(10))
        gravity = Gravity.CENTER
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            marginEnd = dp(5)
        }
    }

    // ==================== PLAY HUD BAR ====================
    private fun buildPlayHudBar(): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(5), dp(5), dp(5))
            background = pillBg(0xCC0F172A.toInt(), 0xFF1E293B.toInt(), dp(22))
        }

        statusDot = View(this).apply {
            background = pillBg(0xFFEF4444.toInt(), 0xFFEF4444.toInt(), dp(6))
            layoutParams = LinearLayout.LayoutParams(dp(9), dp(9)).apply { marginEnd = dp(6) }
        }
        statusText = TextView(this).apply {
            text = "Connecting..."
            setTextColor(0xFFE2E8F0.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, 0, dp(10), 0)
            setOnClickListener {
                hudDimmed = !hudDimmed
                playHudBar.alpha = if (hudDimmed) 0.28f else 1.0f
            }
        }

        bar.addView(statusDot)
        bar.addView(statusText)
        bar.addView(makeChip("⚙ แต่งปุ่ม", 0xFF1E293B.toInt(), 0xFF38BDF8.toInt()) {
            enterEditMode()
        })
        bar.addView(makeChip("🎮 โปรไฟล์") {
            showProfileDialog()
        })
        bar.addView(makeChip("🔌 เชื่อมต่อ", 0xFF1E293B.toInt(), 0xFF00E5A0.toInt()) {
            showConnectDialog()
        })
        bar.addView(makeChip("🎯 ตัวเด่น", 0xFF1E293B.toInt(), 0xFFF59E0B.toInt()) {
            showPriorityHeroDialog()
        })
        return bar
    }

    private fun updateStatusHud() {
        val dotColor = if (currentConnected) 0xFF00E5A0.toInt() else 0xFFF59E0B.toInt()
        statusDot.background = pillBg(dotColor, dotColor, dp(6))
        val pingStr = if (currentConnected && currentRttMs >= 0) {
            " • %.1fms".format(currentRttMs)
        } else ""
        statusText.text = "$currentConnLabel$pingStr"
    }

    // ==================== EDIT MODE TOP TOOLBAR ====================
    private fun buildEditTopBar(): HorizontalScrollView {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(7), dp(5), dp(3), dp(5))
        }

        tabTargetsBtn = makeChip("🎯 1. ตั้งจุดเกม", 0xFF1E293B.toInt(), 0xFFF59E0B.toInt(), 0xFFF59E0B.toInt()) {
            setEditLayer(EditLayer.MAP_TARGETS)
        }
        tabLayoutBtn = makeChip("🖐 2. ย้ายปุ่มมือ", 0xFF38BDF8.toInt(), 0xFF090D16.toInt(), 0xFF38BDF8.toInt()) {
            setEditLayer(EditLayer.LAYOUT_BUTTONS)
        }
        row.addView(tabTargetsBtn)
        row.addView(tabLayoutBtn)

        row.addView(makeChip("+ ปุ่ม", 0xFF1E293B.toInt(), 0xFFFF7A7A.toInt()) {
            showQuickAddButtonDialog()
        })
        row.addView(makeChip("+ จอย", 0xFF1E293B.toInt(), 0xFF00E5A0.toInt()) {
            addControl(
                ControlWidget(
                    type = ControlType.JOYSTICK, label = "MOVE",
                    x = 0.18f, y = 0.70f, size = 0.32f, color = 0xFF00E5A0.toInt(),
                    dragRadius = 0.15f, floating = true
                )
            )
        })
        row.addView(makeChip("+ สกิล", 0xFF1E293B.toInt(), 0xFF38BDF8.toInt()) {
            addControl(
                ControlWidget(
                    type = ControlType.SKILL_AIM, label = "SKILL",
                    x = 0.72f, y = 0.62f, size = 0.14f, color = 0xFF38BDF8.toInt(),
                    dragRadius = 0.16f
                )
            )
        })
        row.addView(makeChip("+ กล้อง", 0xFF1E293B.toInt(), 0xFFA855F7.toInt()) {
            addControl(
                ControlWidget(
                    type = ControlType.CAMERA_PAD, label = "CAM",
                    x = 0.68f, y = 0.45f, size = 0.65f, widthRatio = 1.2f,
                    opacity = 0.30f, color = 0xFF38BDF8.toInt(),
                    sensitivity = 1.4f, rectShape = true
                )
            )
        })
        row.addView(makeChip("📷 ดึงภาพจอ", 0xFF0F2942.toInt(), 0xFF38BDF8.toInt(), 0xFF38BDF8.toInt()) {
            snapLdScreenshot(silent = false)
        })
        row.addView(makeChip("✓ บันทึก", 0xFF00E5A0.toInt(), 0xFF090D16.toInt(), 0xFF00E5A0.toInt()) {
            exitEditMode()
        })

        return HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            background = pillBg(0xEB0F172A.toInt(), 0xFF334155.toInt(), dp(16))
            addView(row)
        }
    }

    private fun setEditLayer(layer: EditLayer) {
        controllerView.editLayer = layer
        if (layer == EditLayer.MAP_TARGETS) {
            tabTargetsBtn.background = pillBg(0xFFF59E0B.toInt(), 0xFFF59E0B.toInt(), dp(10))
            tabTargetsBtn.setTextColor(0xFF090D16.toInt())
            tabLayoutBtn.background = pillBg(0xFF1E293B.toInt(), 0xFF38BDF8.toInt(), dp(10))
            tabLayoutBtn.setTextColor(0xFF38BDF8.toInt())
            Toast.makeText(this, "ลากเป้าสีส้ม 🎯 วางทับปุ่มเกมจริงบน LDPlayer (หรือแตะที่ปุ่มเกมเพื่อดูดเป้าไปวาง)", Toast.LENGTH_LONG).show()
        } else {
            tabLayoutBtn.background = pillBg(0xFF38BDF8.toInt(), 0xFF38BDF8.toInt(), dp(10))
            tabLayoutBtn.setTextColor(0xFF090D16.toInt())
            tabTargetsBtn.background = pillBg(0xFF1E293B.toInt(), 0xFFF59E0B.toInt(), dp(10))
            tabTargetsBtn.setTextColor(0xFFF59E0B.toInt())
            Toast.makeText(this, "ย้าย/ย่อขยายปุ่มตามถนัดมือได้เลย จุดกดในเกมจะถูกล็อคไว้ไม่เลื่อนตาม!", Toast.LENGTH_LONG).show()
        }
    }

    private fun enterEditMode() {
        playHudBar.visibility = View.GONE
        playHudBar.alpha = 1.0f
        hudDimmed = false
        editTopBar.visibility = View.VISIBLE
        controllerView.editMode = true
        setEditLayer(EditLayer.LAYOUT_BUTTONS)
        // Auto-fetch live LDPlayer screen so user sees real game buttons immediately!
        snapLdScreenshot(silent = true)
    }

    private fun exitEditMode() {
        ProfileStorage.saveProfiles(this, profiles)
        controllerView.editMode = false
        editTopBar.visibility = View.GONE
        inspectorScroll.visibility = View.GONE
        playHudBar.visibility = View.VISIBLE
        Toast.makeText(this, "บันทึก \"${activeProfile.name}\" แล้ว", Toast.LENGTH_SHORT).show()
    }

    private fun addControl(widget: ControlWidget) {
        activeProfile.widgets.add(widget)
        controllerView.selectWidget(widget)
        ProfileStorage.saveProfiles(this, profiles)
    }

    private fun snapLdScreenshot(silent: Boolean) {
        if (!silent) {
            Toast.makeText(this, "กำลังดึงภาพหน้าจอ LDPlayer...", Toast.LENGTH_SHORT).show()
        }
        touchClient.fetchScreenshot { bmp, err ->
            runOnUiThread {
                if (bmp != null) {
                    controllerView.backgroundScreenshot = bmp
                    controllerView.showBackgroundInEdit = true
                    if (!silent) {
                        Toast.makeText(this, "อัปเดตภาพหน้าจอเกมแล้ว!", Toast.LENGTH_SHORT).show()
                    }
                } else if (!silent) {
                    Toast.makeText(this, "ดึงภาพไม่ได้: $err", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    // ==================== SMART OPPOSITE-SIDE INSPECTOR PANEL ====================
    @SuppressLint("ClickableViewAccessibility")
    private fun rebuildInspector(w: ControlWidget?) {
        inspectorContainer.removeAllViews()
        if (w == null || !controllerView.editMode) {
            inspectorScroll.visibility = View.GONE
            return
        }

        // Dock panel on the OPPOSITE horizontal side of the active button/target so it NEVER covers it!
        val focusX = if (controllerView.editLayer == EditLayer.MAP_TARGETS) w.targetX else w.x
        val lp = inspectorScroll.layoutParams as FrameLayout.LayoutParams
        lp.gravity = if (focusX >= 0.5f) {
            Gravity.START or Gravity.CENTER_VERTICAL
        } else {
            Gravity.END or Gravity.CENTER_VERTICAL
        }
        inspectorScroll.layoutParams = lp
        inspectorScroll.visibility = View.VISIBLE

        // Header row: Label + Rename + Close
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(6))
        }
        val titleBtn = TextView(this).apply {
            text = "✎ ${w.label}"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                promptText("เปลี่ยนชื่อปุ่ม", w.label) { newName ->
                    w.label = newName.ifBlank { w.label }
                    controllerView.invalidate()
                    rebuildInspector(w)
                    ProfileStorage.saveProfiles(this@MainActivity, profiles)
                }
            }
        }
        val closeBtn = makeChip("✕", 0xFF1E293B.toInt(), 0xFF94A3B8.toInt()) {
            controllerView.selectWidget(null)
        }
        header.addView(titleBtn)
        header.addView(closeBtn)
        inspectorContainer.addView(header)

        // Widget Type switcher row (switch between Button / Skill Aim / Joystick / Camera anytime!)
        val typeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(8))
        }
        val typeOptions = listOf(
            ControlType.BUTTON to "กด",
            ControlType.SKILL_AIM to "สกิล",
            ControlType.JOYSTICK to "จอย",
            ControlType.CAMERA_PAD to "กล้อง"
        )
        for ((t, label) in typeOptions) {
            val active = w.type == t
            val chip = TextView(this).apply {
                text = label
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTextColor(if (active) 0xFF090D16.toInt() else 0xFFCBD5E1.toInt())
                setPadding(dp(4), dp(5), dp(4), dp(5))
                background = pillBg(
                    if (active) 0xFF38BDF8.toInt() else 0xFF1E293B.toInt(),
                    if (active) 0xFF38BDF8.toInt() else 0xFF334155.toInt(),
                    dp(8)
                )
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(3)
                }
                setOnClickListener {
                    w.type = t
                    if (t == ControlType.CAMERA_PAD) {
                        w.rectShape = true
                        if (w.widthRatio < 1.0f) w.widthRatio = 1.2f
                    }
                    controllerView.invalidate()
                    rebuildInspector(w)
                    ProfileStorage.saveProfiles(this@MainActivity, profiles)
                }
            }
            typeRow.addView(chip)
        }
        inspectorContainer.addView(typeRow)

        // Size control (Slider + -/+ steppers)
        inspectorContainer.addView(
            makeStepperSlider(
                title = "ขนาด",
                valueText = "${(w.size * 100).toInt()}%",
                initialPct = ((w.size - 0.06f) / 0.79f * 100f).toInt().coerceIn(0, 100),
                onStep = { delta ->
                    w.size = (w.size + delta * 0.02f).coerceIn(0.06f, 0.85f)
                    controllerView.invalidate()
                    ProfileStorage.saveProfiles(this, profiles)
                    rebuildInspector(w)
                },
                onSlide = { pct, lbl ->
                    w.size = 0.06f + (pct / 100f) * 0.79f
                    lbl.text = "ขนาด: ${(w.size * 100).toInt()}%"
                    controllerView.invalidate()
                }
            )
        )

        // Opacity control
        inspectorContainer.addView(
            makeStepperSlider(
                title = "ความชัด",
                valueText = "${(w.opacity * 100).toInt()}%",
                initialPct = ((w.opacity - 0.15f) / 0.85f * 100f).toInt().coerceIn(0, 100),
                onStep = { delta ->
                    w.opacity = (w.opacity + delta * 0.08f).coerceIn(0.15f, 1.0f)
                    controllerView.invalidate()
                    ProfileStorage.saveProfiles(this, profiles)
                    rebuildInspector(w)
                },
                onSlide = { pct, lbl ->
                    w.opacity = 0.15f + (pct / 100f) * 0.85f
                    lbl.text = "ความชัด: ${(w.opacity * 100).toInt()}%"
                    controllerView.invalidate()
                }
            )
        )

        // Contextual control (Drag Radius / Sensitivity / Width)
        when (w.type) {
            ControlType.JOYSTICK, ControlType.SKILL_AIM, ControlType.BUTTON -> {
                if (w.type != ControlType.BUTTON || w.lockAim) inspectorContainer.addView(
                    makeStepperSlider(
                        title = "ระยะลาก",
                        valueText = "${(w.dragRadius * 100).toInt()}%",
                        initialPct = ((w.dragRadius - 0.05f) / 0.55f * 100f).toInt().coerceIn(0, 100),
                        onStep = { delta ->
                            w.dragRadius = (w.dragRadius + delta * 0.02f).coerceIn(0.05f, 0.60f)
                            controllerView.invalidate()
                            ProfileStorage.saveProfiles(this, profiles)
                            rebuildInspector(w)
                        },
                        onSlide = { pct, lbl ->
                            w.dragRadius = 0.05f + (pct / 100f) * 0.55f
                            lbl.text = "ระยะลาก: ${(w.dragRadius * 100).toInt()}%"
                            controllerView.invalidate()
                        }
                    )
                )
            }
            ControlType.CAMERA_PAD -> {
                inspectorContainer.addView(
                    makeStepperSlider(
                        title = "ความไว",
                        valueText = "%.1fx".format(w.sensitivity),
                        initialPct = ((w.sensitivity - 0.4f) / 2.6f * 100f).toInt().coerceIn(0, 100),
                        onStep = { delta ->
                            w.sensitivity = (w.sensitivity + delta * 0.15f).coerceIn(0.4f, 3.0f)
                            ProfileStorage.saveProfiles(this, profiles)
                            rebuildInspector(w)
                        },
                        onSlide = { pct, lbl ->
                            w.sensitivity = 0.4f + (pct / 100f) * 2.6f
                            lbl.text = "ความไว: %.1fx".format(w.sensitivity)
                        }
                    )
                )
            }
            ControlType.BUTTON -> {}
        }

        // Color swatches row
        val colorRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(8))
        }
        for (c in palette) {
            val dot = View(this).apply {
                val stroke = if (w.color == c) Color.WHITE else 0xFF1E293B.toInt()
                background = pillBg(c, stroke, dp(14))
                layoutParams = LinearLayout.LayoutParams(dp(26), dp(26)).apply { marginEnd = dp(6) }
                setOnClickListener {
                    w.color = c
                    controllerView.invalidate()
                    rebuildInspector(w)
                    ProfileStorage.saveProfiles(this@MainActivity, profiles)
                }
            }
            colorRow.addView(dot)
        }
        inspectorContainer.addView(colorRow)

        // Toggle options row 1
        val optRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(6))
        }
        if (w.type == ControlType.JOYSTICK) {
            optRow.addView(
                makeChip(
                    if (w.floating) "จอยลอย: ON" else "จอยลอย: OFF",
                    if (w.floating) 0xFF064E3B.toInt() else 0xFF1E293B.toInt(),
                    if (w.floating) 0xFF00E5A0.toInt() else 0xFFCBD5E1.toInt()
                ) {
                    w.floating = !w.floating
                    controllerView.invalidate()
                    rebuildInspector(w)
                    ProfileStorage.saveProfiles(this, profiles)
                }
            )
        } else if (w.type == ControlType.BUTTON) {
            if (w.modCommand == 0) {
                optRow.addView(
                    makeChip(
                        if (w.lockAim) "🎯 ล็อคเป้า: ON" else "🎯 ล็อคเป้า: OFF",
                        if (w.lockAim) 0xFF064E3B.toInt() else 0xFF1E293B.toInt(),
                        if (w.lockAim) 0xFF00E5A0.toInt() else 0xFFCBD5E1.toInt()
                    ) {
                        w.lockAim = !w.lockAim
                        if (w.lockAim && w.dragRadius < 0.24f) w.dragRadius = 0.40f
                        controllerView.invalidate()
                        rebuildInspector(w)
                        ProfileStorage.saveProfiles(this, profiles)
                    }
                )
            }
            optRow.addView(
                makeChip(
                    if (w.toggleMode) "กดค้าง: ON" else "กดค้าง: OFF",
                    if (w.toggleMode) 0xFF451A03.toInt() else 0xFF1E293B.toInt(),
                    if (w.toggleMode) 0xFFF59E0B.toInt() else 0xFFCBD5E1.toInt()
                ) {
                    w.toggleMode = !w.toggleMode
                    controllerView.invalidate()
                    rebuildInspector(w)
                    ProfileStorage.saveProfiles(this, profiles)
                }
            )
            optRow.addView(
                makeChip(if (w.rectShape) "สี่เหลี่ยม" else "ทรงกลม") {
                    w.rectShape = !w.rectShape
                    if (w.rectShape && w.widthRatio < 1.1f) w.widthRatio = 1.4f
                    controllerView.invalidate()
                    rebuildInspector(w)
                    ProfileStorage.saveProfiles(this, profiles)
                }
            )
        }
        if (optRow.childCount > 0) inspectorContainer.addView(optRow)

        // Target Anchor Controls: quick jump to target picker or sync target <-> button (only for screen touch buttons)
        if (w.modCommand == 0) {
            val targetRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, 0, 0, dp(8))
            }
            targetRow.addView(
                makeChip("🎯 ย้ายเป้าในเกม", 0xFF451A03.toInt(), 0xFFF59E0B.toInt(), 0xFFF59E0B.toInt()) {
                    setEditLayer(EditLayer.MAP_TARGETS)
                }
            )
            targetRow.addView(
                makeChip("↺ ตั้งเป้าตรงปุ่ม") {
                    w.targetX = w.x
                    w.targetY = w.y
                    controllerView.invalidate()
                    ProfileStorage.saveProfiles(this, profiles)
                    Toast.makeText(this, "ตั้งจุดกด LDPlayer ของ ${w.label} ตรงกับตำแหน่งปุ่มนี้แล้ว", Toast.LENGTH_SHORT).show()
                }
            )
            inspectorContainer.addView(targetRow)
        } else {
            val modHint = TextView(this).apply {
                text = "🛡 ปุ่มสั่ง Mod ตรง (กดค้าง/ล็อค เพื่อบล็อคเดินหาดอก)"
                setTextColor(0xFFEF4444.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setPadding(0, 0, 0, dp(8))
            }
            inspectorContainer.addView(modHint)
        }

        // Bottom actions: Duplicate + Delete
        val actRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        actRow.addView(makeChip("ทำซ้ำ") {
            val copy = w.duplicate()
            activeProfile.widgets.add(copy)
            controllerView.selectWidget(copy)
            ProfileStorage.saveProfiles(this, profiles)
        })
        actRow.addView(makeChip("🗑 ลบปุ่ม", 0xFF450A0A.toInt(), 0xFFFF7A7A.toInt(), 0xFF7F1D1D.toInt()) {
            activeProfile.widgets.removeAll { it.id == w.id }
            controllerView.selectWidget(null)
            ProfileStorage.saveProfiles(this, profiles)
        })
        inspectorContainer.addView(actRow)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun makeStepperSlider(
        title: String,
        valueText: String,
        initialPct: Int,
        onStep: (Int) -> Unit,
        onSlide: (Int, TextView) -> Unit
    ): LinearLayout {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(6))
        }
        val lbl = TextView(this).apply {
            text = "$title: $valueText"
            setTextColor(0xFF94A3B8.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val minusBtn = makeChip("−", 0xFF1E293B.toInt(), Color.WHITE) { onStep(-1) }
        val plusBtn = makeChip("+", 0xFF1E293B.toInt(), Color.WHITE) { onStep(+1) }
        val seek = SeekBar(this).apply {
            max = 100
            progress = initialPct
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnTouchListener { v, ev ->
                if (ev.action == MotionEvent.ACTION_DOWN || ev.action == MotionEvent.ACTION_MOVE) {
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                }
                false
            }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) onSlide(p, lbl)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    ProfileStorage.saveProfiles(this@MainActivity, profiles)
                }
            })
        }
        row.addView(minusBtn)
        row.addView(seek)
        row.addView(plusBtn)
        wrap.addView(lbl)
        wrap.addView(row)
        return wrap
    }

    // ==================== CONNECT DIALOG (USB + WIFI AUTO-SCAN) ====================
    private fun showConnectDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(6))
        }

        val info = TextView(this).apply {
            text = "เปิด start.bat บน PC ก่อนเชื่อมต่อ\n• ⚡Hybrid = เสียบสาย USB + Wi-Fi สำรอง (สายขยับ/หลุด เล่นต่อได้ไม่สะดุด) ★แนะนำ\n• USB = สายอย่างเดียว (~1ms)\n• Wi-Fi = กดสแกน PC หรือกรอก IP ของ PC (ห้ามใช้ 127.0.0.1)\nเชื่อมจริงต้องเห็นเลข ms บนแถบสถานะ"
            setTextColor(0xFFCBD5E1.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, 0, 0, dp(10))
        }
        box.addView(info)

        val ipEdit = EditText(this).apply {
            hint = "IP ของ PC (เช่น 192.168.9.119) • Hybrid เว้นว่างได้"
            setText(
                if (TouchClient.isValidWifiHost(touchClient.currentHost)) touchClient.currentHost
                else ProfileStorage.getLastWifiHost(this@MainActivity)
            )
            setTextColor(Color.WHITE)
            setHintTextColor(0xFF64748B.toInt())
            inputType = InputType.TYPE_CLASS_TEXT
        }
        box.addView(ipEdit)

        val radioGroup = RadioGroup(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, dp(6))
        }
        val rbHybrid = RadioButton(this).apply {
            text = "⚡Hybrid"
            setTextColor(0xFFF59E0B.toInt())
            id = View.generateViewId()
        }
        val rbUsb = RadioButton(this).apply {
            text = "USB"
            setTextColor(0xFF00E5A0.toInt())
            id = View.generateViewId()
        }
        val rbUdp = RadioButton(this).apply {
            text = "Wi-Fi UDP"
            setTextColor(0xFF38BDF8.toInt())
            id = View.generateViewId()
        }
        val rbTcp = RadioButton(this).apply {
            text = "Wi-Fi TCP"
            setTextColor(0xFFCBD5E1.toInt())
            id = View.generateViewId()
        }
        radioGroup.addView(rbHybrid)
        radioGroup.addView(rbUsb)
        radioGroup.addView(rbUdp)
        radioGroup.addView(rbTcp)
        when (touchClient.currentMode) {
            TransportMode.HYBRID -> rbHybrid.isChecked = true
            TransportMode.USB_TCP -> rbUsb.isChecked = true
            TransportMode.WIFI_UDP -> rbUdp.isChecked = true
            TransportMode.WIFI_TCP -> rbTcp.isChecked = true
        }
        box.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(radioGroup)
        })

        val scanResultBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(6), 0, dp(6))
        }
        val scanBtn = makeChip("🔍 สแกนหา PC ใน Wi-Fi อัตโนมัติ", 0xFF0F2942.toInt(), 0xFF38BDF8.toInt(), 0xFF38BDF8.toInt()) {
            scanResultBox.removeAllViews()
            scanResultBox.addView(TextView(this).apply {
                text = "กำลังค้นหา PC Bridge..."
                setTextColor(0xFF94A3B8.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            })
            touchClient.discoverServers { list ->
                runOnUiThread {
                    scanResultBox.removeAllViews()
                    if (list.isEmpty()) {
                        scanResultBox.addView(TextView(this).apply {
                            text = "ไม่พบ PC ใน Wi-Fi (เช็คว่าเปิด start.bat และอยู่ Wi-Fi เดียวกัน หรือใช้สาย USB)"
                            setTextColor(0xFFF59E0B.toInt())
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        })
                    } else {
                        for (srv in list) {
                            val chip = makeChip(
                                "💻 ${srv.hostName} (${srv.ip}) • ${srv.width}x${srv.height}",
                                0xFF064E3B.toInt(), 0xFF00E5A0.toInt(), 0xFF00E5A0.toInt()
                            ) {
                                ipEdit.setText(srv.ip)
                                if (rbUsb.isChecked) rbHybrid.isChecked = true
                            }
                            scanResultBox.addView(chip)
                        }
                    }
                }
            }
        }
        box.addView(scanBtn)
        box.addView(scanResultBox)

        val hapticSwitch = Switch(this).apply {
            text = "สั่นเบาๆ เมื่อกดปุ่ม (Haptic)"
            setTextColor(0xFFE2E8F0.toInt())
            isChecked = controllerView.hapticEnabled
            setOnCheckedChangeListener { _, checked ->
                controllerView.hapticEnabled = checked
                ProfileStorage.setHapticEnabled(this@MainActivity, checked)
            }
        }
        box.addView(hapticSwitch)

        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("🔌 เชื่อมต่อ LDPlayer Bridge")
            .setView(box)
            .setPositiveButton("เชื่อมต่อ") { _, _ ->
                val mode = when (radioGroup.checkedRadioButtonId) {
                    rbHybrid.id -> TransportMode.HYBRID
                    rbUdp.id -> TransportMode.WIFI_UDP
                    rbTcp.id -> TransportMode.WIFI_TCP
                    else -> TransportMode.USB_TCP
                }
                val wifiHost = ipEdit.text.toString().trim()
                val isWifiOnly = mode == TransportMode.WIFI_UDP || mode == TransportMode.WIFI_TCP
                if (isWifiOnly && !TouchClient.isValidWifiHost(wifiHost)) {
                    Toast.makeText(this, "โหมด Wi-Fi ต้องใส่ IP ของ PC (ห้าม 127.0.0.1) หรือกดสแกนหา PC ก่อน", Toast.LENGTH_LONG).show()
                    showConnectDialog()
                    return@setPositiveButton
                }
                if (TouchClient.isValidWifiHost(wifiHost)) {
                    ProfileStorage.setLastWifiHost(this, wifiHost)
                }
                val host = if (mode == TransportMode.USB_TCP) "127.0.0.1" else wifiHost
                ProfileStorage.setLastHost(this, host.ifEmpty { "127.0.0.1" })
                ProfileStorage.setLastMode(
                    this,
                    when (mode) {
                        TransportMode.USB_TCP -> "USB"
                        TransportMode.WIFI_UDP -> "WIFI_UDP"
                        TransportMode.WIFI_TCP -> "WIFI_TCP"
                        TransportMode.HYBRID -> "HYBRID"
                    }
                )
                touchClient.connect(host, mode)
            }
            .setNegativeButton("ปิด", null)
            .show()
    }

    /** Send saved priority hero ConfigId to the mod (feature 2 = low byte, 3 = high byte). */
    private fun sendPriorityHero() {
        val id = ProfileStorage.getPriorityHero(this).coerceIn(0, 65535)
        touchClient.sendModCommand(2, id and 0xFF)
        touchClient.sendModCommand(3, (id shr 8) and 0xFF)
    }

    private fun showPriorityHeroDialog() {
        val cur = ProfileStorage.getPriorityHero(this)
        val edit = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            hint = "Hero ConfigId (0 = ปิด)"
            setText(if (cur > 0) cur.toString() else "")
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("🎯 ตัวเด่น (ล็อคตัวนี้ก่อน) ปัจจุบัน: ${if (cur > 0) cur else "ปิด"}")
            .setMessage("ใส่ Hero ConfigId ที่ต้องการให้ล็อคก่อน หรือกด \"สลับในเกม\" เพื่อวนเลือกศัตรูที่เห็น (ดูชื่อบนเป้าล็อคในเกม)")
            .setView(edit)
            .setPositiveButton("บันทึก") { _, _ ->
                val id = edit.text.toString().trim().toIntOrNull() ?: 0
                ProfileStorage.setPriorityHero(this, id)
                sendPriorityHero()
                Toast.makeText(this, if (id > 0) "ตัวเด่น = $id (จำไว้แล้ว)" else "ปิดตัวเด่น", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("สลับในเกม") { _, _ ->
                touchClient.sendModCommand(4, 1)
                Toast.makeText(this, "สลับตัวเด่นถัดไปแล้ว", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("ปิดตัวเด่น") { _, _ ->
                ProfileStorage.setPriorityHero(this, 0)
                sendPriorityHero()
            }
            .show()
    }

    private fun showQuickAddButtonDialog() {
        val options = arrayOf(
            "🛡 บล็อคเดินหาดอกฟอเรน (BLK)",
            "🎯 ตีล็อคเป้าฮีโร่ (ATK LOCK)",
            "⚔ ตีครีป (CREEP)",
            "🏰 ตีป้อม (TOWER)",
            "🛒 ซื้อของ 1 (BUY1)",
            "🛒 ซื้อของ 2 (BUY2)",
            "💰 ร้านค้า (SHOP)",
            "⬆ อัปสกิล 1 (UP1)",
            "⬆ อัปสกิล 2 (UP2)",
            "⬆ อัปสกิล 3 (UP3)",
            "📍 ปิง (PING)",
            "🔘 ปุ่มทั่วไป (BTN)"
        )
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("เลือกปุ่มที่ต้องการเพิ่ม")
            .setItems(options) { _, which ->
                val w = when (which) {
                    0 -> ControlWidget(type = ControlType.BUTTON, label = "BLK", x = 0.37f, y = 0.88f, targetX = 0.37f, targetY = 0.88f, size = 0.115f, color = 0xFFEF4444.toInt(), toggleMode = false, modCommand = 1)
                    1 -> ControlWidget(type = ControlType.BUTTON, label = "ATK", x = 0.905f, y = 0.84f, targetX = 0.906f, targetY = 0.847f, size = 0.18f, color = 0xFFFF5252.toInt(), lockAim = true, dragRadius = 0.40f)
                    2 -> ControlWidget(type = ControlType.BUTTON, label = "CREEP", x = 0.785f, y = 0.905f, targetX = 0.809f, targetY = 0.896f, size = 0.10f, color = 0xFF22C55E.toInt())
                    3 -> ControlWidget(type = ControlType.BUTTON, label = "TOWER", x = 0.945f, y = 0.645f, targetX = 0.938f, targetY = 0.667f, size = 0.10f, color = 0xFFF59E0B.toInt())
                    4 -> ControlWidget(type = ControlType.BUTTON, label = "BUY1", x = 0.11f, y = 0.43f, targetX = 0.109f, targetY = 0.438f, size = 0.095f, widthRatio = 1.65f, rectShape = true, color = 0xFFF59E0B.toInt())
                    5 -> ControlWidget(type = ControlType.BUTTON, label = "BUY2", x = 0.11f, y = 0.56f, targetX = 0.109f, targetY = 0.576f, size = 0.095f, widthRatio = 1.65f, rectShape = true, color = 0xFFF59E0B.toInt())
                    6 -> ControlWidget(type = ControlType.BUTTON, label = "SHOP", x = 0.035f, y = 0.49f, targetX = 0.031f, targetY = 0.493f, size = 0.10f, color = 0xFF60A5FA.toInt())
                    7 -> ControlWidget(type = ControlType.BUTTON, label = "UP1", x = 0.688f, y = 0.722f, targetX = 0.688f, targetY = 0.722f, size = 0.085f, color = 0xFFF59E0B.toInt())
                    8 -> ControlWidget(type = ControlType.BUTTON, label = "UP2", x = 0.762f, y = 0.562f, targetX = 0.762f, targetY = 0.562f, size = 0.085f, color = 0xFFF59E0B.toInt())
                    9 -> ControlWidget(type = ControlType.BUTTON, label = "UP3", x = 0.859f, y = 0.438f, targetX = 0.859f, targetY = 0.438f, size = 0.085f, color = 0xFFF59E0B.toInt())
                    10 -> ControlWidget(type = ControlType.BUTTON, label = "PING", x = 0.96f, y = 0.31f, targetX = 0.965f, targetY = 0.313f, size = 0.09f, color = 0xFF38BDF8.toInt())
                    else -> ControlWidget(type = ControlType.BUTTON, label = "BTN", x = 0.50f, y = 0.50f, size = 0.14f, color = 0xFFFF5252.toInt())
                }
                addControl(w)
            }
            .setNegativeButton("ยกเลิก", null)
            .show()
    }

    // ==================== PROFILE MANAGER DIALOG ====================
    private fun showProfileDialog() {
        val names = profiles.map {
            if (it.id == activeProfile.id) "✓ ${it.name} (${it.widgets.size} ปุ่ม)" else "${it.name} (${it.widgets.size} ปุ่ม)"
        }.toTypedArray()

        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("🎮 เลือกโปรไฟล์เกม")
            .setItems(names) { _, which ->
                activeProfile = profiles[which]
                ProfileStorage.setActiveProfileId(this, activeProfile.id)
                controllerView.widgets = activeProfile.widgets
                Toast.makeText(this, "โหลดโปรไฟล์: ${activeProfile.name}", Toast.LENGTH_SHORT).show()
            }
            .setPositiveButton("+ สร้างใหม่") { _, _ ->
                promptText("ชื่อโปรไฟล์เกมใหม่", "My Game") { name ->
                    val newProf = ControlProfile(
                        name = name.ifBlank { "Custom" },
                        widgets = mutableListOf(
                            ControlWidget(
                                type = ControlType.JOYSTICK, label = "MOVE",
                                x = 0.16f, y = 0.72f, size = 0.34f,
                                color = 0xFF00E5A0.toInt(), floating = true
                            ),
                            ControlWidget(
                                type = ControlType.BUTTON, label = "ATK",
                                x = 0.90f, y = 0.82f, size = 0.19f,
                                color = 0xFFFF5252.toInt(),
                                lockAim = true, dragRadius = 0.40f
                            )
                        )
                    )
                    profiles.add(newProf)
                    activeProfile = newProf
                    ProfileStorage.setActiveProfileId(this, newProf.id)
                    ProfileStorage.saveProfiles(this, profiles)
                    controllerView.widgets = activeProfile.widgets
                    enterEditMode()
                }
            }
            .setNeutralButton("รีเซ็ตค่าเริ่มต้น") { _, _ ->
                profiles = ProfileStorage.createDefaultProfiles()
                activeProfile = profiles.first()
                ProfileStorage.setActiveProfileId(this, activeProfile.id)
                ProfileStorage.saveProfiles(this, profiles)
                controllerView.widgets = activeProfile.widgets
                Toast.makeText(this, "รีเซ็ตปุ่มเริ่มต้นใหม่ทั้งหมดแล้ว", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("ปิด", null)
            .show()
    }

    private fun promptText(title: String, initial: String, onOk: (String) -> Unit) {
        val edit = EditText(this).apply {
            setText(initial)
            setTextColor(Color.WHITE)
            setSelection(initial.length)
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(title)
            .setView(edit)
            .setPositiveButton("ตกลง") { _, _ -> onOk(edit.text.toString().trim()) }
            .setNegativeButton("ยกเลิก", null)
            .show()
    }
}
