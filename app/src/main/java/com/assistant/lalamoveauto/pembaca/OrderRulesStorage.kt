package com.assistant.lalamoveauto.pembaca

import android.content.Context
import android.content.SharedPreferences

/**
 * Penyimpanan semua pengaturan (SharedPreferences).
 *
 * Nama file preferensi sengaja TIDAK diganti sejak 2.3.4 agar posisi widget & saklar tetap terbawa.
 * v10: kunci lama milik fitur pembaca layar (filter tarif/jarak/pembayaran/layanan/armada, Searah,
 * diagnostik OCR, riwayat order dilewati) dihapus sekali saat pertama kali dibuka.
 */
object OrderRulesStorage {
    private const val PREF_NAME = "asisten_order_id_234_prefs"
    private const val SCHEMA_VERSION = 10

    const val KEY_ENABLED = "enabled"
    const val KEY_OVERLAY = "floating_overlay_enabled"
    const val KEY_ACTION_MODE = "gesture_action_mode"
    const val KEY_STOP_AFTER_ACTION = "stop_after_action"
    const val KEY_LAST_ACTION = "last_action_summary"
    const val KEY_CALIBRATION_STAMP = "calibration_saved_at"

    private const val KEY_TAP_X = "tap_x"
    private const val KEY_TAP_Y = "tap_y"
    private const val KEY_SWIPE_START_X = "swipe_start_x"
    private const val KEY_SWIPE_END_X = "swipe_end_x"
    private const val KEY_SWIPE_Y = "swipe_y"
    private const val KEY_DETAIL_DELAY = "detail_open_delay_ms"
    private const val KEY_SWIPE_DURATION = "swipe_duration_ms"
    private const val KEY_SCROLL_GUARD = "scroll_guard_ms"
    private const val KEY_SWIPE_COOLDOWN = "swipe_cooldown_ms"
    private const val KEY_TAP_INTERVAL = "tap_interval_ms"
    private const val KEY_OVERLAY_X = "overlay_pos_x"
    private const val KEY_OVERLAY_Y = "overlay_pos_y"
    private const val KEY_CRASH_NOTE = "overlay_crash_note"
    private const val KEY_SCHEMA = "prefs_schema_version"

    const val DEFAULT_LAST_ACTION = "Belum ada aksi otomatis"
    private const val MAX_SUMMARY_CHARS = 240

    /** Kunci milik fitur baca layar v2.3.5 dan sebelumnya yang sudah tidak dipakai. */
    private val LEGACY_KEYS = arrayOf(
        "last_matched_summary",
        "last_skipped_summary",
        "searah_enabled",
        "searah_keywords",
        "screen_read_diagnostic",
        "screen_read_diagnostic_detail",
        "min_fare",
        "max_pickup_dist",
        "min_delivery_dist",
        "max_delivery_dist",
        "payment_filter",
        "service_tier_filter",
        "vehicle_filter",
        "use_swipe",
        "cooldown_ms"
    )

    private val migrationLock = Any()

    @Volatile
    private var migrationChecked = false

    private fun prefs(context: Context): SharedPreferences {
        val prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        if (!migrationChecked) {
            migrateIfNeeded(prefs)
        }
        return prefs
    }

    /**
     * Sekali per instalasi: hapus kunci lama, dan bila memperbarui dari versi pembaca layar, matikan AUTO
     * agar pengguna memeriksa/kalibrasi posisi gestur dulu sebelum aplikasi mulai mengetuk/menggeser.
     */
    private fun migrateIfNeeded(prefs: SharedPreferences) {
        synchronized(migrationLock) {
            if (migrationChecked) return
            migrationChecked = true
            try {
                if (prefs.getInt(KEY_SCHEMA, 0) >= SCHEMA_VERSION) return
            } catch (_: ClassCastException) {
            }
            val editor = prefs.edit()
            for (key in LEGACY_KEYS) {
                if (prefs.contains(key)) editor.remove(key)
            }
            if (prefs.contains(KEY_ENABLED)) {
                editor.putBoolean(KEY_ENABLED, false)
            }
            editor.putInt(KEY_SCHEMA, SCHEMA_VERSION)
            editor.apply()
        }
    }

    private fun readInt(prefs: SharedPreferences, key: String, fallback: Int): Int {
        return try {
            prefs.getInt(key, fallback)
        } catch (_: ClassCastException) {
            fallback
        }
    }

    private fun readBoolean(prefs: SharedPreferences, key: String, fallback: Boolean): Boolean {
        return try {
            prefs.getBoolean(key, fallback)
        } catch (_: ClassCastException) {
            fallback
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Aturan gestur
    // ---------------------------------------------------------------------------------------------

    fun load(context: Context): OrderRules {
        val prefs = prefs(context)
        val screen = GestureExecutor.screenSize(context)
        val defaults = GestureDefaults.pointsForScreen(screen.x, screen.y)
        val points = GestureDefaults.clampPoints(
            GesturePoints(
                tapX = readInt(prefs, KEY_TAP_X, defaults.tapX),
                tapY = readInt(prefs, KEY_TAP_Y, defaults.tapY),
                swipeStartX = readInt(prefs, KEY_SWIPE_START_X, defaults.swipeStartX),
                swipeEndX = readInt(prefs, KEY_SWIPE_END_X, defaults.swipeEndX),
                swipeY = readInt(prefs, KEY_SWIPE_Y, defaults.swipeY)
            ),
            screen.x,
            screen.y
        )
        return OrderRules(
            enabled = readBoolean(prefs, KEY_ENABLED, false),
            floatingOverlayEnabled = readBoolean(prefs, KEY_OVERLAY, false),
            actionMode = GestureActionMode.fromCode(
                readInt(prefs, KEY_ACTION_MODE, GestureActionMode.SWIPE_ONLY.code)
            ),
            detailOpenDelayMs = readInt(prefs, KEY_DETAIL_DELAY, GestureDefaults.DETAIL_OPEN_DELAY_MS),
            swipeDurationMs = readInt(prefs, KEY_SWIPE_DURATION, GestureDefaults.SWIPE_DURATION_MS),
            scrollGuardMs = readInt(prefs, KEY_SCROLL_GUARD, GestureDefaults.SCROLL_GUARD_MS),
            swipeCooldownMs = readInt(prefs, KEY_SWIPE_COOLDOWN, GestureDefaults.SWIPE_COOLDOWN_MS),
            tapIntervalMs = readInt(prefs, KEY_TAP_INTERVAL, GestureDefaults.TAP_INTERVAL_MS),
            stopAfterAction = readBoolean(prefs, KEY_STOP_AFTER_ACTION, true)
        ).withPoints(points).withSafeTimings()
    }

    /** Menyimpan mode, koordinat, waktu & pengaman dari layar utama (saklar AUTO/overlay tidak disentuh). */
    fun saveGestureSettings(context: Context, rules: OrderRules) {
        val screen = GestureExecutor.screenSize(context)
        val safe = rules.withPoints(GestureDefaults.clampPoints(rules.points, screen.x, screen.y)).withSafeTimings()
        prefs(context).edit()
            .putInt(KEY_ACTION_MODE, safe.actionMode.code)
            .putInt(KEY_TAP_X, safe.tapX)
            .putInt(KEY_TAP_Y, safe.tapY)
            .putInt(KEY_SWIPE_START_X, safe.swipeStartX)
            .putInt(KEY_SWIPE_END_X, safe.swipeEndX)
            .putInt(KEY_SWIPE_Y, safe.swipeY)
            .putInt(KEY_DETAIL_DELAY, safe.detailOpenDelayMs)
            .putInt(KEY_SWIPE_DURATION, safe.swipeDurationMs)
            .putInt(KEY_SCROLL_GUARD, safe.scrollGuardMs)
            .putInt(KEY_SWIPE_COOLDOWN, safe.swipeCooldownMs)
            .putInt(KEY_TAP_INTERVAL, safe.tapIntervalMs)
            .putBoolean(KEY_STOP_AFTER_ACTION, safe.stopAfterAction)
            .apply()
    }

    /** Hasil "Simpan Posisi" dari overlay kalibrasi. */
    fun saveCalibration(context: Context, points: GesturePoints) {
        val screen = GestureExecutor.screenSize(context)
        val safe = GestureDefaults.clampPoints(points, screen.x, screen.y)
        prefs(context).edit()
            .putInt(KEY_TAP_X, safe.tapX)
            .putInt(KEY_TAP_Y, safe.tapY)
            .putInt(KEY_SWIPE_START_X, safe.swipeStartX)
            .putInt(KEY_SWIPE_END_X, safe.swipeEndX)
            .putInt(KEY_SWIPE_Y, safe.swipeY)
            .putLong(KEY_CALIBRATION_STAMP, System.currentTimeMillis())
            .apply()
    }

    /**
     * Tombol "Reset Default": koordinat (disesuaikan ke ukuran layar) dan semua pengaturan waktu kembali
     * ke bawaan. Mode aksi, saklar pengaman, dan saklar AUTO tidak diubah.
     */
    fun resetGestureDefaults(context: Context): OrderRules {
        val screen = GestureExecutor.screenSize(context)
        val defaults = GestureDefaults.pointsForScreen(screen.x, screen.y)
        prefs(context).edit()
            .putInt(KEY_TAP_X, defaults.tapX)
            .putInt(KEY_TAP_Y, defaults.tapY)
            .putInt(KEY_SWIPE_START_X, defaults.swipeStartX)
            .putInt(KEY_SWIPE_END_X, defaults.swipeEndX)
            .putInt(KEY_SWIPE_Y, defaults.swipeY)
            .putInt(KEY_DETAIL_DELAY, GestureDefaults.DETAIL_OPEN_DELAY_MS)
            .putInt(KEY_SWIPE_DURATION, GestureDefaults.SWIPE_DURATION_MS)
            .putInt(KEY_SCROLL_GUARD, GestureDefaults.SCROLL_GUARD_MS)
            .putInt(KEY_SWIPE_COOLDOWN, GestureDefaults.SWIPE_COOLDOWN_MS)
            .putInt(KEY_TAP_INTERVAL, GestureDefaults.TAP_INTERVAL_MS)
            .putLong(KEY_CALIBRATION_STAMP, System.currentTimeMillis())
            .apply()
        return load(context)
    }

    fun getCalibrationStamp(context: Context): Long {
        return try {
            prefs(context).getLong(KEY_CALIBRATION_STAMP, 0L)
        } catch (_: ClassCastException) {
            0L
        }
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
    }

    fun isEnabled(context: Context): Boolean = readBoolean(prefs(context), KEY_ENABLED, false)

    fun setActionMode(context: Context, mode: GestureActionMode) {
        prefs(context).edit()
            .putInt(KEY_ACTION_MODE, mode.code)
            .apply()
    }

    fun setStopAfterAction(context: Context, enabled: Boolean) {
        prefs(context).edit()
            .putBoolean(KEY_STOP_AFTER_ACTION, enabled)
            .apply()
    }

    // ---------------------------------------------------------------------------------------------
    // Ringkasan aksi terakhir (kartu status MainActivity)
    // ---------------------------------------------------------------------------------------------

    fun saveLastActionSummary(context: Context, summary: String) {
        prefs(context).edit()
            .putString(KEY_LAST_ACTION, summary.take(MAX_SUMMARY_CHARS))
            .apply()
    }

    fun getLastActionSummary(context: Context): String {
        return try {
            prefs(context).getString(KEY_LAST_ACTION, DEFAULT_LAST_ACTION) ?: DEFAULT_LAST_ACTION
        } catch (_: ClassCastException) {
            DEFAULT_LAST_ACTION
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Floating widget
    // ---------------------------------------------------------------------------------------------

    fun setOverlayEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit()
            .putBoolean(KEY_OVERLAY, enabled)
            .apply()
    }

    /**
     * Versi sinkron (commit) dari [setOverlayEnabled]. Dipakai di jalur kegagalan/crash agar nilai
     * benar-benar tertulis ke disk sebelum proses berhenti, sehingga tidak terjadi crash loop.
     */
    fun setOverlayEnabledNow(context: Context, enabled: Boolean): Boolean {
        return prefs(context).edit()
            .putBoolean(KEY_OVERLAY, enabled)
            .commit()
    }

    fun isOverlayEnabled(context: Context): Boolean = readBoolean(prefs(context), KEY_OVERLAY, false)

    fun saveOverlayPosition(context: Context, x: Int, y: Int) {
        prefs(context).edit()
            .putInt(KEY_OVERLAY_X, x)
            .putInt(KEY_OVERLAY_Y, y)
            .apply()
    }

    fun getOverlayPosition(context: Context): Pair<Int, Int>? {
        val prefs = prefs(context)
        if (!prefs.contains(KEY_OVERLAY_X) || !prefs.contains(KEY_OVERLAY_Y)) return null
        return readInt(prefs, KEY_OVERLAY_X, 0) to readInt(prefs, KEY_OVERLAY_Y, 0)
    }

    /** Catatan crash disimpan sinkron (commit) dari penangan crash global. */
    fun saveCrashNote(context: Context, note: String) {
        prefs(context).edit()
            .putString(KEY_CRASH_NOTE, note.take(600))
            .commit()
    }

    /** Mengambil lalu menghapus catatan crash terakhir (null bila tidak ada). */
    fun consumeCrashNote(context: Context): String? {
        val prefs = prefs(context)
        val note = try {
            prefs.getString(KEY_CRASH_NOTE, null)
        } catch (_: ClassCastException) {
            null
        }
        if (prefs.contains(KEY_CRASH_NOTE)) {
            prefs.edit().remove(KEY_CRASH_NOTE).apply()
        }
        return note
    }

    fun registerListener(context: Context, listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs(context).registerOnSharedPreferenceChangeListener(listener)
    }

    fun unregisterListener(context: Context, listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs(context).unregisterOnSharedPreferenceChangeListener(listener)
    }
}
