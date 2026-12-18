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

    var enabled: Boolean
        get() = preferences.getBoolean(KEY_ENABLED, false)
        set(value) { preferences.edit().putBoolean(KEY_ENABLED, value).apply() }

    /** 0–100; 50 is the default '中' sensitivity (1.5 m/s² base threshold). */
    var sensitivity: Int
        get() = preferences.getInt(KEY_SENSITIVITY, DEFAULT_SENSITIVITY).coerceIn(0, 100)
        set(value) { preferences.edit().putInt(KEY_SENSITIVITY, value.coerceIn(0, 100)).apply() }

    /** Fields shown on the settings page (bridge adds permitted/status/lastStrength). */
    fun snapshot(): JSONObject = JSONObject()
        .put("enabled", enabled)
        .put("sensitivity", sensitivity)

    companion object {
        const val PREFERENCES = "tap_recognition"
        const val KEY_ENABLED = "tap_recognition_enabled"
        const val KEY_SENSITIVITY = "tap_recognition_sensitivity"
        const val DEFAULT_SENSITIVITY = 50
    }
}
