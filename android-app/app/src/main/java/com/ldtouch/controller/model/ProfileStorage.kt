package com.ldtouch.controller.model

import android.content.Context
import org.json.JSONArray

object ProfileStorage {
    private const val PREF_NAME = "ldtouch_prefs"
    private const val KEY_PROFILES = "profiles_json"
    private const val KEY_ACTIVE_ID = "active_profile_id"
    private const val KEY_LAST_HOST = "last_host"
    private const val KEY_LAST_MODE = "last_mode"
    private const val KEY_LAST_WIFI_HOST = "last_wifi_host"
    private const val KEY_HAPTIC = "haptic_enabled"
    private const val KEY_PRIORITY_HERO = "priority_hero_id"

    /** Priority enemy hero ConfigId (0 = off). Persisted across launches. */
    fun getPriorityHero(ctx: Context): Int =
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).getInt(KEY_PRIORITY_HERO, 0)

    fun setPriorityHero(ctx: Context, id: Int) {
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putInt(KEY_PRIORITY_HERO, id).apply()
    }
    private const val KEY_MOBA_V2_MERGED = "moba_v2_merged"
    private const val KEY_MOBA_V3_MERGED = "moba_v3_merged"
    private const val KEY_ATK_LOCK_AIM_V1 = "atk_lock_aim_v1"

    fun loadProfiles(ctx: Context): MutableList<ControlProfile> {
        val prefs = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_PROFILES, null)
        if (!raw.isNullOrBlank()) {
            runCatching {
                val arr = JSONArray(raw)
                val out = mutableListOf<ControlProfile>()
                for (i in 0 until arr.length()) {
                    out.add(ControlProfile.fromJson(arr.getJSONObject(i)))
                }
                if (out.isNotEmpty()) {
                    var mutated = false
                    if (!prefs.getBoolean(KEY_MOBA_V2_MERGED, false)) {
                        mergeMissingMobaButtons(out)
                        prefs.edit().putBoolean(KEY_MOBA_V2_MERGED, true).apply()
                        mutated = true
                    }
                    if (!prefs.getBoolean(KEY_MOBA_V3_MERGED, false)) {
                        mergeMissingMobaButtons(out)
                        prefs.edit().putBoolean(KEY_MOBA_V3_MERGED, true).apply()
                        mutated = true
                    }
                    if (!prefs.getBoolean(KEY_ATK_LOCK_AIM_V1, false)) {
                        enableAttackLockAim(out)
                        prefs.edit().putBoolean(KEY_ATK_LOCK_AIM_V1, true).apply()
                        mutated = true
                    }
                    if (mutated) saveProfiles(ctx, out)
                    return out
                }
            }
        }
        val defaults = createDefaultProfiles()
        prefs.edit().putBoolean(KEY_MOBA_V2_MERGED, true).putBoolean(KEY_MOBA_V3_MERGED, true)
            .putBoolean(KEY_ATK_LOCK_AIM_V1, true).apply()
        saveProfiles(ctx, defaults)
        return defaults
    }

    /**
     * Existing installs kept the old tap-only ATK button, which let the game auto-target
     * minions/towers. Turn the ATK button into a hold+drag target-lock button so the player
     * can force the attack onto the enemy hero.
     */
    private fun enableAttackLockAim(profiles: MutableList<ControlProfile>) {
        for (p in profiles) {
            for (w in p.widgets) {
                if (w.type != ControlType.BUTTON || w.modCommand != 0) continue
                if (w.label.trim().uppercase() != "ATK") continue
                w.lockAim = true
                if (w.dragRadius < 0.24f) w.dragRadius = 0.40f
            }
        }
    }

    private fun mergeMissingMobaButtons(profiles: MutableList<ControlProfile>) {
        val moba = profiles.firstOrNull { it.id == "preset_moba" } ?: return
        val defaultMoba = createDefaultProfiles().firstOrNull { it.id == "preset_moba" } ?: return
        val existingLabels = moba.widgets.map { it.label.uppercase() }.toSet()
        var added = false
        for (dw in defaultMoba.widgets) {
            if (dw.label.uppercase() !in existingLabels) {
                moba.widgets.add(dw)
                added = true
            }
        }
        if (added) {
            moba.name = defaultMoba.name
        }
    }

    fun saveProfiles(ctx: Context, profiles: List<ControlProfile>) {
        val arr = JSONArray()
        profiles.forEach { arr.put(it.toJson()) }
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PROFILES, arr.toString())
            .apply()
    }

    fun getActiveProfileId(ctx: Context): String? =
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).getString(KEY_ACTIVE_ID, null)

    fun setActiveProfileId(ctx: Context, id: String) {
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ACTIVE_ID, id)
            .apply()
    }

    fun getLastHost(ctx: Context): String =
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LAST_HOST, "127.0.0.1") ?: "127.0.0.1"

    fun setLastHost(ctx: Context, host: String) {
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_HOST, host)
            .apply()
    }

    /** PC LAN IP for Wi-Fi / Hybrid modes (never 127.0.0.1). */
    fun getLastWifiHost(ctx: Context): String {
        val prefs = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY_LAST_WIFI_HOST, null)?.trim().orEmpty()
        if (saved.isNotEmpty() && saved != "127.0.0.1") return saved
        val legacy = prefs.getString(KEY_LAST_HOST, "")?.trim().orEmpty()
        return if (legacy.isNotEmpty() && legacy != "127.0.0.1") legacy else ""
    }

    fun setLastWifiHost(ctx: Context, host: String) {
        val h = host.trim()
        if (h.isEmpty() || h == "127.0.0.1") return
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_WIFI_HOST, h)
            .apply()
    }

    fun getLastMode(ctx: Context): String =
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LAST_MODE, "USB") ?: "USB"

    fun setLastMode(ctx: Context, mode: String) {
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_MODE, mode)
            .apply()
    }

    fun isHapticEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_HAPTIC, true)

    fun setHapticEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_HAPTIC, enabled)
            .apply()
    }

    fun createDefaultProfiles(): MutableList<ControlProfile> {
        val moba = ControlProfile(
            id = "preset_moba",
            name = "MOBA (ROV Full)",
            widgets = mutableListOf(
                ControlWidget(
                    type = ControlType.JOYSTICK, label = "MOVE",
                    x = 0.16f, y = 0.74f, targetX = 0.160f, targetY = 0.743f,
                    size = 0.34f, color = 0xFF00E5A0.toInt(), dragRadius = 0.14f, floating = true
                ),
                ControlWidget(
                    type = ControlType.BUTTON, label = "ATK",
                    x = 0.905f, y = 0.84f, targetX = 0.906f, targetY = 0.847f,
                    size = 0.18f, color = 0xFFFF5252.toInt(),
                    lockAim = true, dragRadius = 0.40f
                ),
                ControlWidget(
                    type = ControlType.BUTTON, label = "CREEP",
                    x = 0.785f, y = 0.905f, targetX = 0.809f, targetY = 0.896f,
                    size = 0.10f, color = 0xFF22C55E.toInt()
                ),
                ControlWidget(
                    type = ControlType.BUTTON, label = "TOWER",
                    x = 0.945f, y = 0.645f, targetX = 0.938f, targetY = 0.667f,
                    size = 0.10f, color = 0xFFF59E0B.toInt()
                ),
                ControlWidget(
                    type = ControlType.SKILL_AIM, label = "S1",
                    x = 0.72f, y = 0.84f, targetX = 0.719f, targetY = 0.847f,
                    size = 0.14f, color = 0xFF38BDF8.toInt(), dragRadius = 0.16f
                ),
                ControlWidget(
                    type = ControlType.SKILL_AIM, label = "S2",
                    x = 0.80f, y = 0.67f, targetX = 0.797f, targetY = 0.674f,
                    size = 0.14f, color = 0xFF38BDF8.toInt(), dragRadius = 0.16f
                ),
                ControlWidget(
                    type = ControlType.SKILL_AIM, label = "ULT",
                    x = 0.90f, y = 0.55f, targetX = 0.902f, targetY = 0.549f,
                    size = 0.15f, color = 0xFFF59E0B.toInt(), dragRadius = 0.16f
                ),
                ControlWidget(
                    type = ControlType.BUTTON, label = "SPELL",
                    x = 0.63f, y = 0.88f, targetX = 0.629f, targetY = 0.889f,
                    size = 0.11f, color = 0xFFA855F7.toInt()
                ),
                ControlWidget(
                    type = ControlType.BUTTON, label = "HEAL",
                    x = 0.55f, y = 0.88f, targetX = 0.551f, targetY = 0.889f,
                    size = 0.11f, color = 0xFF22C55E.toInt()
                ),
                ControlWidget(
                    type = ControlType.BUTTON, label = "HOME",
                    x = 0.47f, y = 0.88f, targetX = 0.469f, targetY = 0.889f,
                    size = 0.11f, color = 0xFF60A5FA.toInt()
                ),
                ControlWidget(
                    type = ControlType.BUTTON, label = "BUY1",
                    x = 0.11f, y = 0.43f, targetX = 0.109f, targetY = 0.438f,
                    size = 0.095f, widthRatio = 1.65f, rectShape = true, color = 0xFFF59E0B.toInt()
                ),
                ControlWidget(
                    type = ControlType.BUTTON, label = "BUY2",
                    x = 0.11f, y = 0.56f, targetX = 0.109f, targetY = 0.576f,
                    size = 0.095f, widthRatio = 1.65f, rectShape = true, color = 0xFFF59E0B.toInt()
                ),
                ControlWidget(
                    type = ControlType.BUTTON, label = "SHOP",
                    x = 0.035f, y = 0.49f, targetX = 0.031f, targetY = 0.493f,
                    size = 0.10f, color = 0xFF60A5FA.toInt()
                ),
                ControlWidget(
                    type = ControlType.BUTTON, label = "UP1",
                    x = 0.688f, y = 0.722f, targetX = 0.688f, targetY = 0.722f,
                    size = 0.085f, color = 0xFFF59E0B.toInt()
                ),
                ControlWidget(
                    type = ControlType.BUTTON, label = "UP2",
                    x = 0.762f, y = 0.562f, targetX = 0.762f, targetY = 0.562f,
                    size = 0.085f, color = 0xFFF59E0B.toInt()
                ),
                ControlWidget(
                    type = ControlType.BUTTON, label = "UP3",
                    x = 0.859f, y = 0.438f, targetX = 0.859f, targetY = 0.438f,
                    size = 0.085f, color = 0xFFF59E0B.toInt()
                ),
                ControlWidget(
                    type = ControlType.BUTTON, label = "PING",
                    x = 0.96f, y = 0.31f, targetX = 0.965f, targetY = 0.313f,
                    size = 0.09f, color = 0xFF38BDF8.toInt()
                ),
                ControlWidget(
                    type = ControlType.BUTTON, label = "BLK",
                    x = 0.37f, y = 0.88f, targetX = 0.37f, targetY = 0.88f,
                    size = 0.115f, color = 0xFFEF4444.toInt(), toggleMode = false, modCommand = 1
                )
            )
        )

        val fps = ControlProfile(
            id = "preset_fps",
            name = "FPS / Battle Royale",
            widgets = mutableListOf(
                ControlWidget(
                    type = ControlType.CAMERA_PAD, label = "AIM / CAM",
                    x = 0.70f, y = 0.46f, size = 0.72f, widthRatio = 1.25f,
                    opacity = 0.30f, color = 0xFF38BDF8.toInt(), sensitivity = 1.45f,
                    rectShape = true
                ),
                ControlWidget(
                    type = ControlType.JOYSTICK, label = "MOVE",
                    x = 0.16f, y = 0.72f, size = 0.34f,
                    color = 0xFF00E5A0.toInt(), dragRadius = 0.14f, floating = true
                ),
                ControlWidget(
                    type = ControlType.BUTTON, label = "FIRE",
                    x = 0.11f, y = 0.36f, size = 0.15f,
                    color = 0xFFFF5252.toInt()
                ),
                ControlWidget(
                    type = ControlType.BUTTON, label = "FIRE",
                    x = 0.85f, y = 0.74f, size = 0.17f,
                    color = 0xFFFF5252.toInt()
                ),
                ControlWidget(
                    type = ControlType.BUTTON, label = "ADS",
                    x = 0.91f, y = 0.48f, size = 0.13f,
                    color = 0xFFF59E0B.toInt()
                ),
                ControlWidget(
                    type = ControlType.BUTTON, label = "JUMP",
                    x = 0.92f, y = 0.66f, size = 0.12f,
                    color = 0xFF00E5A0.toInt()
                ),
                ControlWidget(
                    type = ControlType.BUTTON, label = "CROUCH",
                    x = 0.83f, y = 0.89f, size = 0.12f,
                    color = 0xFF38BDF8.toInt()
                ),
                ControlWidget(
                    type = ControlType.BUTTON, label = "RELOAD",
                    x = 0.72f, y = 0.87f, size = 0.12f,
                    color = 0xFFA855F7.toInt()
                )
            )
        )

        val rpg = ControlProfile(
            id = "preset_rpg",
            name = "Action RPG / Roblox",
            widgets = mutableListOf(
                ControlWidget(
                    type = ControlType.CAMERA_PAD, label = "CAMERA",
                    x = 0.70f, y = 0.45f, size = 0.74f, widthRatio = 1.25f,
                    opacity = 0.28f, color = 0xFF38BDF8.toInt(), sensitivity = 1.35f,
                    rectShape = true
                ),
                ControlWidget(
                    type = ControlType.JOYSTICK, label = "MOVE",
                    x = 0.15f, y = 0.72f, size = 0.34f,
                    color = 0xFF00E5A0.toInt(), dragRadius = 0.15f, floating = true
                ),
                ControlWidget(
                    type = ControlType.BUTTON, label = "ATK",
                    x = 0.87f, y = 0.78f, size = 0.18f,
                    color = 0xFFFF5252.toInt()
                ),
                ControlWidget(
                    type = ControlType.BUTTON, label = "JUMP",
                    x = 0.91f, y = 0.56f, size = 0.13f,
                    color = 0xFF00E5A0.toInt()
                ),
                ControlWidget(
                    type = ControlType.BUTTON, label = "DASH",
                    x = 0.75f, y = 0.84f, size = 0.13f,
                    color = 0xFF38BDF8.toInt()
                ),
                ControlWidget(
                    type = ControlType.BUTTON, label = "E",
                    x = 0.77f, y = 0.64f, size = 0.13f,
                    color = 0xFFF59E0B.toInt()
                ),
                ControlWidget(
                    type = ControlType.BUTTON, label = "Q",
                    x = 0.66f, y = 0.74f, size = 0.13f,
                    color = 0xFFA855F7.toInt()
                )
            )
        )

        return mutableListOf(moba, fps, rpg)
    }
}
