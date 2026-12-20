package net.ankio.ledger.selfuse.tap

import android.content.Context
import org.json.JSONObject

/**
 * Settings for the independent back-tap ("敲一敲识别") module.
 *
 * Stored in its own SharedPreferences file and never reads or writes the shake channel's
 * `channels.xml` values: enabling back-tap must not enable 摇一摇识别 and vice versa.
 * The switch defaults to OFF; the user opts in explicitly.
 */
class TapRecognitionSettings(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    init {
        // v5 changed what the slider means (old: linear-acceleration peak above gravity; new:
        // knock impulse peak after the high-pass, with a different range). A value chosen to
        // fight the old detector's false triggers would now be far too strict, so the slider
        // is reset to the new default once on the first start after the upgrade.
        if (preferences.getInt(KEY_SCHEME, 1) < SCHEME) {
            preferences.edit().putInt(KEY_SENSITIVITY, DEFAULT_SENSITIVITY).putInt(KEY_SCHEME, SCHEME).apply()
        }
    }

    var enabled: Boolean
        get() = preferences.getBoolean(KEY_ENABLED, false)
        set(value) { preferences.edit().putBoolean(KEY_ENABLED, value).apply() }

    /** 0–100; 50 is the default: a knock impulse must peak at 5 m/s² after the high-pass (see TapGestureDetector). */
    var sensitivity: Int
        get() = preferences.getInt(KEY_SENSITIVITY, DEFAULT_SENSITIVITY).coerceIn(0, 100)
        set(value) { preferences.edit().putInt(KEY_SENSITIVITY, value.coerceIn(0, 100)).apply() }

    /**
     * Packages in which back-tap recognition responds. Defaults to WeChat and Alipay until
     * the user saves a selection, even if that selection is empty (an empty set means "never
     * respond", which is a deliberate choice and must not fall back to the defaults).
     */
    var packages: Set<String>
        get() = if (preferences.contains(KEY_PACKAGES)) preferences.getStringSet(KEY_PACKAGES, null).orEmpty().toSet() else DEFAULT_PACKAGES
        set(value) { preferences.edit().putStringSet(KEY_PACKAGES, value).apply() }

    /** Fields shown on the settings page (bridge adds permitted/status/lastStrength). */
    fun snapshot(): JSONObject = JSONObject()
        .put("enabled", enabled)
        .put("sensitivity", sensitivity)
        .put("packages", org.json.JSONArray(packages.toList()))

    companion object {
        const val PREFERENCES = "tap_recognition"
        const val KEY_ENABLED = "tap_recognition_enabled"
        const val KEY_SENSITIVITY = "tap_recognition_sensitivity"
        const val KEY_PACKAGES = "tap_recognition_packages"
        const val KEY_SCHEME = "tap_sensitivity_scheme"
        /** 2 = v5 impulse-peak scale (0→9.0, 50→5.0, 100→3.0 m/s²). */
        const val SCHEME = 2
        const val DEFAULT_SENSITIVITY = 50
        val DEFAULT_PACKAGES = setOf("com.tencent.mm", "com.eg.android.AlipayGphone")
        /** Upper bound for one selection; keeps the settings payload and the gate check tiny. */
        const val MAX_PACKAGES = 50
    }
}
