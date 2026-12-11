package com.assistant.lalamoveauto.pembaca

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Eksekutor gestur v10 (2.3.6).
 *
 * - Jalur utama: [AccessibilityService.dispatchGesture] — cukup izin Aksesibilitas, tanpa Shizuku
 *   maupun Opsi Pengembang.
 * - Cadangan OPSIONAL: [ShizukuBridge.shell] (`input tap` / `input swipe`), hanya bila layanan
 *   aksesibilitas belum aktif atau sistem menolak dispatchGesture.
 *
 * Semua fungsi gestur bersifat BLOCKING (menunggu gestur selesai, maksimal durasi + 1,5 detik):
 * panggil dari thread latar, jangan dari main thread. Selama gestur berjalan, pill floating widget dibuat
 * transparan & tembus sentuh agar tidak menghalangi atau "menutupi" tombol Lalamove.
 */
object GestureExecutor {

    enum class Route(val label: String) {
        ACCESSIBILITY("aksesibilitas"),
        SHIZUKU("Shizuku"),
        NONE("-")
    }

    /** Hasil lengkap satu gestur (jalur yang dipakai + pesan kegagalan). */
    class GestureResult(val success: Boolean, val route: Route, val message: String)

    private enum class Dispatch { COMPLETED, CANCELLED, REJECTED }

    private const val TAG = "GestureExecutor"
    const val TAP_DURATION_MS = 60
    private const val COMPLETION_EXTRA_MS = 1_500L
    private const val SHELL_SWIPE_MIN_MS = 120
    private const val SHELL_SWIPE_MAX_MS = 1_200

    /** Jalur gestur terakhir (untuk ringkasan di layar). */
    @Volatile
    var lastRoute: Route = Route.NONE
        private set

    /** Pesan kegagalan gestur terakhir ("" bila sukses). */
    @Volatile
    var lastFailure: String = ""
        private set

    /** Callback dispatchGesture diterima di thread khusus, sehingga thread pemanggil aman menunggu. */
    private val callbackThread: HandlerThread by lazy {
        HandlerThread("asisten-gesture-callback").also { it.start() }
    }
    private val callbackHandler: Handler by lazy { Handler(callbackThread.looper) }

    // ---------------------------------------------------------------------------------------------
    // API utama
    // ---------------------------------------------------------------------------------------------

    /** Geser horizontal dari [startX] ke [endX] pada baris [y]. True bila gestur terkirim & selesai. */
    fun performSwipeHorizontal(
        service: AccessibilityService?,
        startX: Int,
        endX: Int,
        y: Int,
        durationMs: Int
    ): Boolean = swipeHorizontalDetailed(service, startX, endX, y, durationMs).success

    /** Ketuk satu titik ([x], [y]). True bila gestur terkirim & selesai. */
    fun performTapPoint(service: AccessibilityService?, x: Int, y: Int): Boolean =
        tapPointDetailed(service, x, y).success

    fun swipeHorizontalDetailed(
        service: AccessibilityService?,
        startX: Int,
        endX: Int,
        y: Int,
        durationMs: Int
    ): GestureResult {
        val fromX = startX.coerceAtLeast(0)
        val toX = endX.coerceAtLeast(0)
        val lineY = y.coerceAtLeast(0)
        if (abs(toX - fromX) < GestureDefaults.MIN_SWIPE_SPAN_PX / 2) {
            return record(GestureResult(false, Route.NONE, "Jarak geser terlalu pendek ($fromX → $toX)"))
        }
        val duration = durationMs.coerceIn(GestureDefaults.SWIPE_DURATION_RANGE)
        val settleMs = FloatingWidgetService.beginGesturePassThrough()
        try {
            pause(settleMs)
            return record(swipeNow(service, fromX, toX, lineY, duration))
        } finally {
            FloatingWidgetService.endGesturePassThrough()
        }
    }

    fun tapPointDetailed(service: AccessibilityService?, x: Int, y: Int): GestureResult {
        val tapX = x.coerceAtLeast(0)
        val tapY = y.coerceAtLeast(0)
        val settleMs = FloatingWidgetService.beginGesturePassThrough()
        try {
            pause(settleMs)
            return record(tapNow(service, tapX, tapY))
        } finally {
            FloatingWidgetService.endGesturePassThrough()
        }
    }

    /**
     * Ukuran layar nyata (px) dinormalisasi ke potret: x = sisi pendek, y = sisi panjang.
     * Dipakai untuk nilai bawaan, batas koordinat, dan overlay kalibrasi.
     */
    @Suppress("DEPRECATION")
    fun screenSize(context: Context): Point {
        try {
            val manager = context.getSystemService(DisplayManager::class.java)
            val display = manager?.getDisplay(Display.DEFAULT_DISPLAY)
            if (display != null) {
                val metrics = DisplayMetrics()
                display.getRealMetrics(metrics)
                if (metrics.widthPixels > 0 && metrics.heightPixels > 0) {
                    return Point(
                        min(metrics.widthPixels, metrics.heightPixels),
                        max(metrics.widthPixels, metrics.heightPixels)
                    )
                }
            }
        } catch (_: Throwable) {
        }
        val fallback = context.resources.displayMetrics
        val width = max(1, min(fallback.widthPixels, fallback.heightPixels))
        val height = max(1, max(fallback.widthPixels, fallback.heightPixels))
        return Point(width, height)
    }

    // ---------------------------------------------------------------------------------------------
    // Implementasi
    // ---------------------------------------------------------------------------------------------

    private fun swipeNow(service: AccessibilityService?, fromX: Int, toX: Int, y: Int, duration: Int): GestureResult {
        // v11: jalur Shizuku (uid shell/root) diprioritaskan. Di Android 15, Lalamove Driver menolak
        // sentuhan dari dispatchGesture (accessibilityDataSensitive), sedangkan "input swipe" dari shell
        // menembus proteksi itu. dispatchGesture hanya dipakai bila Shizuku tidak ada atau gagal.
        val shell = ShizukuBridge.shell
        if (shell != null) {
            val ok = try {
                shell.performSwipe(fromX, y, toX, y, duration.coerceIn(SHELL_SWIPE_MIN_MS, SHELL_SWIPE_MAX_MS))
            } catch (_: Throwable) {
                false
            }
            if (ok) return GestureResult(true, Route.SHIZUKU, "")
        }
        if (service != null) {
            val path = Path()
            path.moveTo(fromX.toFloat(), y.toFloat())
            path.lineTo(toX.toFloat(), y.toFloat())
            when (dispatch(service, path, duration.toLong())) {
                Dispatch.COMPLETED -> return GestureResult(true, Route.ACCESSIBILITY, "")
                Dispatch.CANCELLED -> return GestureResult(
                    false,
                    Route.ACCESSIBILITY,
                    "Gestur geser dibatalkan sistem (layar sedang disentuh?)"
                )
                Dispatch.REJECTED -> Unit
            }
        }
        if (shell != null) {
            return GestureResult(false, Route.SHIZUKU, "Shizuku gagal menjalankan input swipe")
        }
        return GestureResult(false, Route.NONE, noRouteMessage(service))
    }

    private fun tapNow(service: AccessibilityService?, x: Int, y: Int): GestureResult {
        // v11: sama seperti geser — Shizuku diutamakan, dispatchGesture jadi cadangan.
        val shell = ShizukuBridge.shell
        if (shell != null) {
            val ok = try {
                shell.performTap(x, y)
            } catch (_: Throwable) {
                false
            }
            if (ok) return GestureResult(true, Route.SHIZUKU, "")
        }
        if (service != null) {
            val path = Path()
            path.moveTo(x.toFloat(), y.toFloat())
            when (dispatch(service, path, TAP_DURATION_MS.toLong())) {
                Dispatch.COMPLETED -> return GestureResult(true, Route.ACCESSIBILITY, "")
                Dispatch.CANCELLED -> return GestureResult(
                    false,
                    Route.ACCESSIBILITY,
                    "Gestur klik dibatalkan sistem (layar sedang disentuh?)"
                )
                Dispatch.REJECTED -> Unit
            }
        }
        if (shell != null) {
            return GestureResult(false, Route.SHIZUKU, "Shizuku gagal menjalankan input tap")
        }
        return GestureResult(false, Route.NONE, noRouteMessage(service))
    }

    private fun dispatch(service: AccessibilityService, path: Path, durationMs: Long): Dispatch {
        val gesture = try {
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))
                .build()
        } catch (t: Throwable) {
            Log.w(TAG, "GestureDescription tidak valid", t)
            return Dispatch.REJECTED
        }

        val latch = CountDownLatch(1)
        val completed = AtomicBoolean(false)
        val callback = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                completed.set(true)
                latch.countDown()
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                latch.countDown()
            }
        }

        val accepted = try {
            service.dispatchGesture(gesture, callback, callbackHandler)
        } catch (t: Throwable) {
            Log.w(TAG, "dispatchGesture gagal", t)
            false
        }
        if (!accepted) return Dispatch.REJECTED

        // Jangan pernah menunggu di main thread / thread callback (mencegah ANR & deadlock).
        if (isMainThread() || Looper.myLooper() === callbackThread.looper) return Dispatch.COMPLETED

        val finished = try {
            latch.await(durationMs + COMPLETION_EXTRA_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        return when {
            // Tanpa callback dalam batas waktu: sistem sudah menerima gestur, anggap terkirim.
            !finished -> Dispatch.COMPLETED
            completed.get() -> Dispatch.COMPLETED
            else -> Dispatch.CANCELLED
        }
    }

    private fun noRouteMessage(service: AccessibilityService?): String = if (service == null) {
        "Layanan Aksesibilitas belum aktif dan Shizuku (opsional) tidak terhubung"
    } else {
        "Sistem menolak dispatchGesture dan Shizuku (opsional) tidak terhubung"
    }

    private fun record(result: GestureResult): GestureResult {
        lastRoute = result.route
        lastFailure = if (result.success) "" else result.message
        if (!result.success) Log.w(TAG, result.message)
        return result
    }

    private fun pause(ms: Long) {
        if (ms <= 0L || isMainThread()) return
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun isMainThread(): Boolean = Looper.myLooper() === Looper.getMainLooper()
}
