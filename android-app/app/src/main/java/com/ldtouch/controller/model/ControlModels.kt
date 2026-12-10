package com.ldtouch.controller.model

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class ControlType {
    JOYSTICK,
    BUTTON,
    SKILL_AIM,
    CAMERA_PAD
}

data class ControlWidget(
    val id: String = UUID.randomUUID().toString().substring(0, 8),
    var type: ControlType = ControlType.BUTTON,
    var label: String = "BTN",
    var x: Float = 0.5f,            // 0..1 normalized center X on phone canvas
    var y: Float = 0.5f,            // 0..1 normalized center Y on phone canvas
    var size: Float = 0.14f,        // diameter/height relative to screen height
    var widthRatio: Float = 1.0f,   // width / height ratio (used for RECT / CAMERA_PAD)
    var opacity: Float = 0.78f,     // 0.15..1.0
    var color: Int = 0xFF00E5A0.toInt(),
    var customTarget: Boolean = true,
    var targetX: Float = x,         // 0..1 normalized LDPlayer X (stays locked when moving button!)
    var targetY: Float = y,         // 0..1 normalized LDPlayer Y (stays locked when moving button!)
    var dragRadius: Float = 0.16f,  // LDPlayer drag radius (fraction of LDPlayer height)
    var floating: Boolean = false,  // Joystick floating origin
    var sensitivity: Float = 1.4f,  // Camera pad drag sensitivity
    var toggleMode: Boolean = false,// Button press-to-hold toggle
    var rectShape: Boolean = false,
    var lockAim: Boolean = false,   // BUTTON: tap = normal press, hold+drag = target lock (aim)
    var modCommand: Int = 0         // 0=normal touch, 1=Block Floren Snap
) {
    fun effectiveTargetX(): Float = targetX
    fun effectiveTargetY(): Float = targetY

    fun duplicate(): ControlWidget = copy(
        id = UUID.randomUUID().toString().substring(0, 8),
        x = (x + 0.06f).coerceIn(0.05f, 0.95f),
        y = (y + 0.06f).coerceIn(0.08f, 0.92f),
        targetX = (targetX + 0.04f).coerceIn(0.02f, 0.98f),
        targetY = (targetY + 0.04f).coerceIn(0.02f, 0.98f)
    )

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("type", type.name)
        put("label", label)
        put("x", x.toDouble())
        put("y", y.toDouble())
        put("size", size.toDouble())
        put("widthRatio", widthRatio.toDouble())
        put("opacity", opacity.toDouble())
        put("color", color)
        put("customTarget", customTarget)
        put("targetX", targetX.toDouble())
        put("targetY", targetY.toDouble())
        put("dragRadius", dragRadius.toDouble())
        put("floating", floating)
        put("sensitivity", sensitivity.toDouble())
        put("toggleMode", toggleMode)
        put("rectShape", rectShape)
        put("lockAim", lockAim)
        put("modCommand", modCommand)
    }

    companion object {
        fun fromJson(o: JSONObject): ControlWidget {
            val xVal = o.optDouble("x", 0.5).toFloat()
            val yVal = o.optDouble("y", 0.5).toFloat()
            return ControlWidget(
                id = o.optString("id", UUID.randomUUID().toString().substring(0, 8)),
                type = runCatching { ControlType.valueOf(o.optString("type", "BUTTON")) }
                    .getOrDefault(ControlType.BUTTON),
                label = o.optString("label", "BTN"),
                x = xVal,
                y = yVal,
                size = o.optDouble("size", 0.14).toFloat(),
                widthRatio = o.optDouble("widthRatio", 1.0).toFloat(),
                opacity = o.optDouble("opacity", 0.78).toFloat(),
                color = o.optInt("color", 0xFF00E5A0.toInt()),
                customTarget = o.optBoolean("customTarget", false),
                targetX = o.optDouble("targetX", xVal.toDouble()).toFloat(),
                targetY = o.optDouble("targetY", yVal.toDouble()).toFloat(),
                dragRadius = o.optDouble("dragRadius", 0.14).toFloat(),
                floating = o.optBoolean("floating", false),
                sensitivity = o.optDouble("sensitivity", 1.4).toFloat(),
                toggleMode = o.optBoolean("toggleMode", false),
                rectShape = o.optBoolean("rectShape", false),
                lockAim = o.optBoolean("lockAim", false),
                modCommand = o.optInt("modCommand", 0)
            )
        }
    }
}

data class ControlProfile(
    val id: String = UUID.randomUUID().toString().substring(0, 8),
    var name: String,
    val widgets: MutableList<ControlWidget> = mutableListOf()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        val arr = JSONArray()
        widgets.forEach { arr.put(it.toJson()) }
        put("widgets", arr)
    }

    companion object {
        fun fromJson(o: JSONObject): ControlProfile {
            val list = mutableListOf<ControlWidget>()
            val arr = o.optJSONArray("widgets")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    list.add(ControlWidget.fromJson(arr.getJSONObject(i)))
                }
            }
            return ControlProfile(
                id = o.optString("id", UUID.randomUUID().toString().substring(0, 8)),
                name = o.optString("name", "Custom"),
                widgets = list
            )
        }
    }
}
