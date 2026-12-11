package com.assistant.lalamoveauto.pembaca

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/*
 * v10 (2.3.6) — model aturan GESTUR.
 *
 * Di Android 15 (Infinix XOS) Lalamove Driver memblokir pembacaan teks layar (FLAG_SECURE &
 * accessibilityDataSensitive), jadi aplikasi ini TIDAK lagi membaca isi order (tarif, jarak, pembayaran,
 * tujuan). Yang tersisa hanya otomasi gestur tap & swipe pada posisi yang dikalibrasi sendiri oleh pengguna.
 *
 * File ini sengaja murni Kotlin (tanpa API Android) agar seluruh logika keputusan bisa diuji di JVM biasa.
 */

/** Mode aksi gestur. [code] adalah nilai yang disimpan di SharedPreferences. */
enum class GestureActionMode(val code: Int, val label: String) {
    /**
     * Mode utama. Pengguna mengetuk kartu order sendiri; begitu halaman detail terbuka, aplikasi menunggu
     * detailOpenDelayMs lalu menggeser tombol "Ambil Order" di bagian bawah dari kiri ke kanan.
     */
    SWIPE_ONLY(0, "Geser Otomatis (Saat Detail Terbuka)"),

    /**
     * Mengetuk kartu teratas (tapX, tapY) secara berkala selama AUTO: ON, lalu berhenti begitu detail
     * terbuka agar pengguna bisa memeriksa Tunai/Non-Tunai atau Prioritas/Pooling sebelum menggeser manual.
     */
    TAP_ONLY(1, "Klik Otomatis (Kartu Teratas)"),

    /** Mengetuk kartu teratas, menunggu detailOpenDelayMs, lalu langsung menggeser (berantai). */
    TAP_AND_SWIPE(2, "Klik + Geser Otomatis");

    /** Label ringkas untuk pill floating widget. */
    val shortLabel: String
        get() = when (this) {
            SWIPE_ONLY -> "GESER"
            TAP_ONLY -> "KLIK"
            TAP_AND_SWIPE -> "KLIK+GESER"
        }

    /** Penjelasan singkat untuk layar utama aplikasi. */
    val description: String
        get() = when (this) {
            SWIPE_ONLY ->
                "Anda mengetuk kartu order sendiri. Begitu halaman detail terbuka, aplikasi menunggu " +
                    "\"Jeda detail terbuka\" lalu menggeser tombol \"Ambil Order\" dari kiri ke kanan."
            TAP_ONLY ->
                "Aplikasi mengetuk kartu teratas berkala selama AUTO: ON. Begitu detail terbuka, otomasi " +
                    "berhenti (AUTO: OFF) agar Anda bisa memeriksa Tunai/Non-Tunai atau Prioritas/Pooling " +
                    "lalu menggeser sendiri."
            TAP_AND_SWIPE ->
                "Aplikasi mengetuk kartu teratas, menunggu \"Jeda detail terbuka\", lalu langsung menggeser " +
                    "tombol \"Ambil Order\" (berantai)."
        }

    /** Urutan saat label mode di pill diketuk: GESER → KLIK → KLIK+GESER → GESER. */
    fun next(): GestureActionMode = when (this) {
        SWIPE_ONLY -> TAP_ONLY
        TAP_ONLY -> TAP_AND_SWIPE
        TAP_AND_SWIPE -> SWIPE_ONLY
    }

    val usesTap: Boolean
        get() = this != SWIPE_ONLY

    val usesSwipe: Boolean
        get() = this != TAP_ONLY

    companion object {
        fun fromCode(code: Int): GestureActionMode = entries.firstOrNull { it.code == code } ?: SWIPE_ONLY
    }
}

/** Lima koordinat gestur dalam piksel layar penuh (orientasi potret). */
data class GesturePoints(
    val tapX: Int,
    val tapY: Int,
    val swipeStartX: Int,
    val swipeEndX: Int,
    val swipeY: Int
) {
    val swipeSpan: Int
        get() = swipeEndX - swipeStartX
}

/** Nilai bawaan & batas aman semua pengaturan gestur. */
object GestureDefaults {
    /** Layar acuan nilai bawaan (1080 × 2436 px). */
    const val REFERENCE_WIDTH = 1080
    const val REFERENCE_HEIGHT = 2436

    const val TAP_X = 540
    const val TAP_Y = 620
    const val SWIPE_START_X = 140
    const val SWIPE_END_X = 950
    const val SWIPE_Y = 2230

    const val DETAIL_OPEN_DELAY_MS = 550
    const val SWIPE_DURATION_MS = 320
    const val SCROLL_GUARD_MS = 900
    const val SWIPE_COOLDOWN_MS = 3500
    const val TAP_INTERVAL_MS = 1800

    val DETAIL_OPEN_DELAY_RANGE: IntRange = 250..2000
    val SWIPE_DURATION_RANGE: IntRange = 180..600
    val SCROLL_GUARD_RANGE: IntRange = 300..2500
    val SWIPE_COOLDOWN_RANGE: IntRange = 1500..10000
    val TAP_INTERVAL_RANGE: IntRange = 800..5000

    /** Panjang geser minimum (px) agar slider "Ambil Order" benar-benar terdorong sampai ujung. */
    const val MIN_SWIPE_SPAN_PX = 200

    val REFERENCE_POINTS = GesturePoints(TAP_X, TAP_Y, SWIPE_START_X, SWIPE_END_X, SWIPE_Y)

    /**
     * Titik bawaan untuk layar [width] × [height]. Di layar acuan 1080 × 2436 hasilnya PERSIS nilai bawaan.
     * Di layar lain, nilai diskalakan mengikuti lebar layar (tata letak aplikasi memakai dp), dan garis geser
     * dijaga tetap berjarak sama dari tepi bawah. Tetap disarankan memakai Kalibrasi.
     */
    fun pointsForScreen(width: Int, height: Int): GesturePoints {
        if (width <= 0 || height <= 0) return REFERENCE_POINTS
        val w = min(width, height)
        val h = max(width, height)
        if (w == REFERENCE_WIDTH && h == REFERENCE_HEIGHT) return REFERENCE_POINTS
        val scale = w.toDouble() / REFERENCE_WIDTH
        val bottomGap = REFERENCE_HEIGHT - SWIPE_Y
        val scaled = GesturePoints(
            tapX = (TAP_X * scale).roundToInt(),
            tapY = (TAP_Y * scale).roundToInt(),
            swipeStartX = (SWIPE_START_X * scale).roundToInt(),
            swipeEndX = (SWIPE_END_X * scale).roundToInt(),
            swipeY = h - (bottomGap * scale).roundToInt()
        )
        return clampPoints(scaled, w, h)
    }

    /**
     * Mengunci titik ke dalam layar dan memastikan geser selalu kiri → kanan dengan panjang minimal
     * [MIN_SWIPE_SPAN_PX]. Bila [width]/[height] tidak diketahui (≤ 0), hanya nilai negatif yang dibuang.
     */
    fun clampPoints(points: GesturePoints, width: Int, height: Int): GesturePoints {
        if (width <= 0 || height <= 0) {
            val start = points.swipeStartX.coerceAtLeast(0)
            return GesturePoints(
                tapX = points.tapX.coerceAtLeast(0),
                tapY = points.tapY.coerceAtLeast(0),
                swipeStartX = start,
                swipeEndX = points.swipeEndX.coerceAtLeast(start + MIN_SWIPE_SPAN_PX),
                swipeY = points.swipeY.coerceAtLeast(0)
            )
        }
        val maxX = width - 1
        val maxY = height - 1
        var start = points.swipeStartX.coerceIn(0, maxX)
        var end = points.swipeEndX.coerceIn(0, maxX)
        if (end - start < MIN_SWIPE_SPAN_PX) {
            end = min(maxX, start + MIN_SWIPE_SPAN_PX)
            if (end - start < MIN_SWIPE_SPAN_PX) {
                start = max(0, end - MIN_SWIPE_SPAN_PX)
            }
        }
        return GesturePoints(
            tapX = points.tapX.coerceIn(0, maxX),
            tapY = points.tapY.coerceIn(0, maxY),
            swipeStartX = start,
            swipeEndX = end,
            swipeY = points.swipeY.coerceIn(0, maxY)
        )
    }
}

/**
 * Semua pengaturan aplikasi v10. Nama kelas dipertahankan (OrderRules) agar mudah dirunut dari versi lama,
 * tetapi isinya kini hanya saklar, mode gestur, koordinat, dan pengaturan waktu.
 */
data class OrderRules(
    val enabled: Boolean = false,
    val floatingOverlayEnabled: Boolean = false,
    val actionMode: GestureActionMode = GestureActionMode.SWIPE_ONLY,
    val tapX: Int = GestureDefaults.TAP_X,
    val tapY: Int = GestureDefaults.TAP_Y,
    val swipeStartX: Int = GestureDefaults.SWIPE_START_X,
    val swipeEndX: Int = GestureDefaults.SWIPE_END_X,
    val swipeY: Int = GestureDefaults.SWIPE_Y,
    val detailOpenDelayMs: Int = GestureDefaults.DETAIL_OPEN_DELAY_MS,
    val swipeDurationMs: Int = GestureDefaults.SWIPE_DURATION_MS,
    val scrollGuardMs: Int = GestureDefaults.SCROLL_GUARD_MS,
    val swipeCooldownMs: Int = GestureDefaults.SWIPE_COOLDOWN_MS,
    val tapIntervalMs: Int = GestureDefaults.TAP_INTERVAL_MS,
    /** Pengaman: AUTO dimatikan otomatis setelah geser otomatis berhasil (cegah menggeser slider Tiba/Ambil Barang). */
    val stopAfterAction: Boolean = true
) {
    val points: GesturePoints
        get() = GesturePoints(tapX, tapY, swipeStartX, swipeEndX, swipeY)

    fun withPoints(points: GesturePoints): OrderRules = copy(
        tapX = points.tapX,
        tapY = points.tapY,
        swipeStartX = points.swipeStartX,
        swipeEndX = points.swipeEndX,
        swipeY = points.swipeY
    )

    /** Semua nilai waktu dikunci ke rentang aman yang ditampilkan di layar pengaturan. */
    fun withSafeTimings(): OrderRules = copy(
        detailOpenDelayMs = detailOpenDelayMs.coerceIn(GestureDefaults.DETAIL_OPEN_DELAY_RANGE),
        swipeDurationMs = swipeDurationMs.coerceIn(GestureDefaults.SWIPE_DURATION_RANGE),
        scrollGuardMs = scrollGuardMs.coerceIn(GestureDefaults.SCROLL_GUARD_RANGE),
        swipeCooldownMs = swipeCooldownMs.coerceIn(GestureDefaults.SWIPE_COOLDOWN_RANGE),
        tapIntervalMs = tapIntervalMs.coerceIn(GestureDefaults.TAP_INTERVAL_RANGE)
    )
}

/** Jenis sinyal TANPA TEKS yang bisa diterima dari Lalamove Driver lewat layanan aksesibilitas. */
enum class LalamoveSignal(val label: String) {
    PAGE_STATE("halaman berubah"),
    PANE_APPEARED("panel baru"),
    NEW_WINDOW("jendela baru"),
    CLICK("klik"),
    SCROLL("scroll"),
    CONTENT("konten berubah")
}

/**
 * Logika keputusan otomasi gestur (murni, tanpa Android) — dipakai LalamoveAccessibilityService dan diuji di JVM.
 */
object GesturePolicy {
    // Konstanta AccessibilityEvent ditulis ulang di sini agar objek ini tetap murni Kotlin.
    const val TYPE_VIEW_CLICKED = 0x00000001
    const val TYPE_WINDOW_STATE_CHANGED = 0x00000020
    const val TYPE_WINDOW_CONTENT_CHANGED = 0x00000800
    const val TYPE_VIEW_SCROLLED = 0x00001000

    /** AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_APPEARED (API 28). */
    const val CONTENT_CHANGE_TYPE_PANE_APPEARED = 0x00000010

    /** Pemicu halaman diabaikan selama jeda ini setelah Lalamove baru tampil di depan (mis. baru dibuka). */
    const val LALAMOVE_SETTLE_MS = 1200L

    /** Ketukan pertama setelah AUTO dinyalakan menunggu jeda ini (jari pengguna baru lepas dari pill). */
    const val FIRST_TAP_DELAY_MS = 600L

    /** Lama pengamatan hasil klik = detailOpenDelayMs + nilai ini. */
    const val TAP_RESULT_EXTRA_MS = 1200L

    fun classify(eventType: Int, contentChangeTypes: Int): LalamoveSignal = when (eventType) {
        TYPE_VIEW_SCROLLED -> LalamoveSignal.SCROLL
        TYPE_VIEW_CLICKED -> LalamoveSignal.CLICK
        TYPE_WINDOW_STATE_CHANGED -> LalamoveSignal.PAGE_STATE
        TYPE_WINDOW_CONTENT_CHANGED ->
            if (contentChangeTypes and CONTENT_CHANGE_TYPE_PANE_APPEARED != 0) {
                LalamoveSignal.PANE_APPEARED
            } else {
                LalamoveSignal.CONTENT
            }
        else -> LalamoveSignal.CONTENT
    }

    /** Hanya sinyal perpindahan halaman yang boleh memicu aksi (perubahan konten biasa diabaikan). */
    fun isPageSignal(signal: LalamoveSignal): Boolean =
        signal == LalamoveSignal.PAGE_STATE ||
            signal == LalamoveSignal.PANE_APPEARED ||
            signal == LalamoveSignal.NEW_WINDOW

    /**
     * Apakah event halaman (STATE/PANE) dari jendela [eventWindowId] dianggap "halaman baru terbuka".
     * - Dari jendela yang sedang aktif → navigasi di dalam jendela itu (mis. fragment detail) → ya.
     * - Dari jendela lain yang BUKAN jendela daftar order (home) → jendela baru (detail/dialog) → ya.
     * - Dari jendela daftar padahal yang aktif jendela lain → pengguna KEMBALI ke daftar → tidak.
     * Id jendela yang tidak diketahui (< 0) selalu diterima.
     */
    fun acceptsPageEvent(eventWindowId: Int, activeWindowId: Int, homeWindowId: Int): Boolean {
        if (eventWindowId < 0 || activeWindowId < 0) return true
        if (eventWindowId == activeWindowId) return true
        return eventWindowId != homeWindowId
    }

    /** Alasan geser otomatis (mode GESER) TIDAK boleh dijadwalkan sekarang, atau null bila boleh. */
    fun autoSwipeBlockReason(
        now: Long,
        rules: OrderRules,
        lalamoveForeground: Boolean,
        lalamoveSince: Long,
        lastScrollAt: Long,
        lastSwipeAt: Long,
        pending: Boolean,
        calibrating: Boolean
    ): String? = when {
        !rules.enabled -> "AUTO: OFF"
        rules.actionMode != GestureActionMode.SWIPE_ONLY -> "mode bukan Geser Otomatis"
        calibrating -> "kalibrasi sedang terbuka"
        pending -> "geser sudah dijadwalkan"
        !lalamoveForeground -> "Lalamove tidak di depan"
        lalamoveSince > 0 && now - lalamoveSince < LALAMOVE_SETTLE_MS -> "Lalamove baru dibuka"
        lastScrollAt > 0 && now - lastScrollAt < rules.scrollGuardMs -> "baru saja di-scroll"
        lastSwipeAt > 0 && now - lastSwipeAt < rules.swipeCooldownMs -> "jeda antar-geser (cooldown)"
        else -> null
    }

    /** Alasan ketukan kartu teratas (mode KLIK / KLIK+GESER) TIDAK boleh dilakukan sekarang, atau null. */
    fun tapBlockReason(
        now: Long,
        rules: OrderRules,
        lalamoveForeground: Boolean,
        keyboardVisible: Boolean,
        onHomeWindow: Boolean,
        autoOnAt: Long,
        lalamoveSince: Long,
        lastScrollAt: Long,
        lastTapAt: Long,
        lastSwipeAt: Long,
        busy: Boolean,
        calibrating: Boolean
    ): String? = when {
        !rules.enabled -> "AUTO: OFF"
        !rules.actionMode.usesTap -> "mode tanpa klik"
        calibrating -> "kalibrasi sedang terbuka"
        busy -> "menunggu aksi sebelumnya selesai"
        !lalamoveForeground -> "Lalamove tidak di depan"
        keyboardVisible -> "keyboard sedang terbuka"
        !onHomeWindow -> "bukan halaman daftar order"
        autoOnAt > 0 && now - autoOnAt < FIRST_TAP_DELAY_MS -> "AUTO baru dinyalakan"
        lalamoveSince > 0 && now - lalamoveSince < LALAMOVE_SETTLE_MS -> "Lalamove baru dibuka"
        lastScrollAt > 0 && now - lastScrollAt < rules.scrollGuardMs -> "baru saja di-scroll"
        lastTapAt > 0 && now - lastTapAt < rules.tapIntervalMs -> "jeda antar-klik"
        rules.actionMode == GestureActionMode.TAP_AND_SWIPE && lastSwipeAt > 0 &&
            now - lastSwipeAt < max(rules.tapIntervalMs, rules.swipeCooldownMs) -> "jeda antar-geser (cooldown)"
        else -> null
    }

    /** Lama pengamatan hasil satu ketukan. */
    fun tapResultWindowMs(rules: OrderRules): Long = rules.detailOpenDelayMs + TAP_RESULT_EXTRA_MS

    /** Apakah ada tanda halaman detail terbuka SETELAH ketukan terakhir. */
    fun signalAfterTap(lastTapAt: Long, lastPageSignalAt: Long, lastClickAt: Long, rules: OrderRules): Boolean {
        if (lastTapAt <= 0) return false
        if (lastPageSignalAt >= lastTapAt) return true
        return lastClickAt >= lastTapAt && lastClickAt - lastTapAt <= tapResultWindowMs(rules)
    }

    enum class TapOutcome { WAITING, DETAIL_OPENED, NO_CHANGE }

    /**
     * Hasil ketukan mode KLIK:
     * - ada tanda halaman berubah → DETAIL_OPENED (otomasi berhenti agar pengguna memeriksa order);
     * - masih dalam jendela pengamatan → WAITING;
     * - selain itu → NO_CHANGE (kartu belum ada / tidak ada tanda), ketuk lagi pada siklus berikutnya.
     *
     * v11: bila Lalamove tidak mengirim event aksesibilitas sama sekali (sering terjadi di Android 15),
     * mode KLIK TIDAK lagi berhenti sepihak — ia terus mengetuk sesuai tapIntervalMs sampai pengguna
     * mematikan AUTO sendiri atau sampai Lalamove akhirnya mengirim tanda halaman berubah.
     */
    fun tapOnlyOutcome(
        now: Long,
        lastTapAt: Long,
        rules: OrderRules,
        signalAfterTap: Boolean
    ): TapOutcome = when {
        signalAfterTap -> TapOutcome.DETAIL_OPENED
        now - lastTapAt < tapResultWindowMs(rules) -> TapOutcome.WAITING
        else -> TapOutcome.NO_CHANGE
    }

    enum class ChainDecision { SWIPE_CONFIRMED, SWIPE_BLIND, SKIP_NO_DETAIL }

    /**
     * Keputusan geser berantai mode KLIK+GESER setelah jeda detail:
     * - detail terdeteksi terbuka → geser;
     * - Lalamove tidak pernah mengirim event (tidak bisa diverifikasi) → geser tanpa konfirmasi (sesuai mode);
     * - Lalamove mengirim event tetapi tidak ada tanda detail terbuka → lewati geser (kartu belum ada).
     */
    fun chainedSwipeDecision(signalAfterTap: Boolean, lalamoveSendsEvents: Boolean): ChainDecision = when {
        signalAfterTap -> ChainDecision.SWIPE_CONFIRMED
        !lalamoveSendsEvents -> ChainDecision.SWIPE_BLIND
        else -> ChainDecision.SKIP_NO_DETAIL
    }
}
