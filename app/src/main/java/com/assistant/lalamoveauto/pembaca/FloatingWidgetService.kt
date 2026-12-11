package com.assistant.lalamoveauto.pembaca

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.math.abs

/**
 * Floating widget overlay (pill ringkas) + pengelola [CalibrationOverlay].
 *
 * Urutan aman untuk Android 14/15 (targetSdk 35):
 * 1. startForeground() SELALU dipanggil lebih dulu di onStartCommand (wajib setelah startForegroundService),
 *    dengan tipe FOREGROUND_SERVICE_TYPE_SPECIAL_USE yang sama dengan manifest.
 * 2. Layout overlay di-inflate memakai ContextThemeWrapper bertema aplikasi (Service tidak punya tema).
 * 3. Semua langkah dibungkus try-catch(Throwable). Bila gagal: Toast penjelasan + overlay otomatis dimatikan
 *    (commit sinkron) sehingga tidak pernah terjadi crash loop saat aplikasi dibuka ulang.
 *
 * v10 (2.3.6): pill berisi AUTO: ON/OFF, mode gestur, tombol Geser (swipe instan), Kalibrasi, Lalamove,
 * buka aplikasi, dan tutup. Selama gestur berjalan pill dibuat transparan & tembus sentuh
 * ([beginGesturePassThrough]) agar tidak menghalangi atau "menutupi" tombol Lalamove.
 */
class FloatingWidgetService : Service() {

    fun interface StateListener {
        fun onOverlayStateChanged(running: Boolean, error: String?)
    }

    companion object {
        private const val TAG = "FloatingWidget"
        private const val CHANNEL_ID = "asisten_order_overlay_channel"
        private const val NOTIFICATION_ID = 2341
        private const val ACTION_START = "com.assistant.lalamoveauto.pembaca.action.OVERLAY_START"
        private const val ACTION_STOP = "com.assistant.lalamoveauto.pembaca.action.OVERLAY_STOP"
        private const val ACTION_CALIBRATE = "com.assistant.lalamoveauto.pembaca.action.OVERLAY_CALIBRATE"
        private const val REQUEST_OPEN_APP = 10
        private const val REQUEST_OPEN_LALAMOVE = 11
        private const val REQUEST_STOP = 12

        /** Jeda agar alpha 0 + FLAG_NOT_TOUCHABLE pill sampai ke sistem input sebelum gestur dikirim. */
        private const val PILL_HIDE_SETTLE_MS = 120L
        private const val PILL_RESTORE_DELAY_MS = 150L

        /** Pengaman: pill pasti muncul lagi paling lambat setelah jeda ini walau gestur macet. */
        private const val PILL_HIDE_MAX_MS = 9_000L
        private const val FEEDBACK_FLASH_MS = 1_600L

        private const val HIDE_REASON_GESTURE = "gesture"
        private const val HIDE_REASON_CALIBRATION = "calibration"

        @Volatile
        var isOverlayRunning: Boolean = false
            private set

        /** True sejak start() dipanggil sampai overlay tampil/gagal. Dipakai penangan crash global. */
        @Volatile
        var isOverlayStarting: Boolean = false
            private set

        /** Pesan kegagalan terakhir (null bila sukses). */
        @Volatile
        var lastError: String? = null
            private set

        @Volatile
        private var activeInstance: WeakReference<FloatingWidgetService>? = null

        private val mainHandler = Handler(Looper.getMainLooper())
        private val stateListeners = CopyOnWriteArraySet<StateListener>()

        fun addStateListener(listener: StateListener) {
            stateListeners.add(listener)
        }

        fun removeStateListener(listener: StateListener) {
            stateListeners.remove(listener)
        }

        /**
         * Menyalakan pill. Tidak pernah melempar exception.
         * @return false bila gagal (Toast sudah ditampilkan dan saklar overlay sudah dimatikan otomatis).
         */
        fun start(context: Context): Boolean {
            val app = context.applicationContext
            if (!Settings.canDrawOverlays(app)) {
                reportFailure(app, "Izin \"Tampilkan di atas aplikasi lain\" belum aktif. Floating widget dimatikan.")
                return false
            }
            isOverlayStarting = true
            return try {
                val intent = Intent(app, FloatingWidgetService::class.java).setAction(ACTION_START)
                ContextCompat.startForegroundService(app, intent)
                true
            } catch (t: Throwable) {
                reportFailure(app, describeStartError(t))
                false
            }
        }

        /**
         * Membuka overlay kalibrasi (dari MainActivity atau pill). Pill tidak wajib menyala: bila saklar widget
         * mati, layanan hanya hidup selama kalibrasi lalu berhenti sendiri. Tidak pernah melempar exception.
         */
        fun startCalibration(context: Context): Boolean {
            val app = context.applicationContext
            if (!Settings.canDrawOverlays(app)) {
                showToast(app, "Izin \"Tampilkan di atas aplikasi lain\" belum aktif. Kalibrasi tidak bisa dibuka.")
                return false
            }
            return try {
                val intent = Intent(app, FloatingWidgetService::class.java).setAction(ACTION_CALIBRATE)
                ContextCompat.startForegroundService(app, intent)
                true
            } catch (t: Throwable) {
                showToast(app, describeStartError(t))
                false
            }
        }

        fun stop(context: Context) {
            val app = context.applicationContext
            isOverlayStarting = false
            try {
                app.stopService(Intent(app, FloatingWidgetService::class.java))
            } catch (t: Throwable) {
                Log.w(TAG, "stopService gagal", t)
            }
        }

        /**
         * Dipanggil GestureExecutor (thread mana pun) tepat sebelum gestur: pill dibuat transparan (alpha 0) dan
         * tembus sentuh (FLAG_NOT_TOUCHABLE) sehingga sistem tidak menganggap Lalamove "tertutup overlay".
         * @return jeda (ms) yang perlu ditunggu pemanggil sebelum mengirim gestur.
         */
        fun beginGesturePassThrough(): Long {
            val instance = activeInstance?.get() ?: return 0L
            val needsSettle = instance.pillVisibleOnScreen
            mainHandler.post { instance.onGestureBegin() }
            return if (needsSettle) PILL_HIDE_SETTLE_MS else 0L
        }

        /** Pasangan [beginGesturePassThrough]: pill dimunculkan kembali sesaat setelah gestur selesai. */
        fun endGesturePassThrough() {
            val instance = activeInstance?.get() ?: return
            mainHandler.postDelayed({ instance.onGestureEnd() }, PILL_RESTORE_DELAY_MS)
        }

        /** Layanan aksesibilitas aktif/nonaktif → perbarui warna titik status pill. */
        fun notifyAccessibilityStateChanged() {
            val instance = activeInstance?.get() ?: return
            mainHandler.post { instance.refreshPillUi() }
        }

        internal fun describeStartError(t: Throwable): String {
            val name = t.javaClass.name
            val detail = t.message?.take(160).orEmpty()
            return when {
                name == "android.app.ForegroundServiceStartNotAllowedException" ->
                    "Android menolak menyalakan layanan widget dari latar belakang. Buka aplikasi lalu aktifkan ulang saklar widget."
                name == "android.app.MissingForegroundServiceTypeException" ||
                    name == "android.app.InvalidForegroundServiceTypeException" ->
                    "Tipe layanan latar depan ditolak sistem ($detail)."
                t is SecurityException ->
                    "Izin layanan latar depan ditolak sistem: $detail"
                t is WindowManager.BadTokenException ->
                    "Izin overlay ditolak saat menampilkan widget: $detail"
                t is IllegalStateException ->
                    "Sistem menolak memulai layanan widget: $detail"
                else ->
                    "Gagal menyalakan widget (${t.javaClass.simpleName}): $detail"
            }
        }

        internal fun reportFailure(context: Context, message: String) {
            Log.w(TAG, message)
            lastError = message
            isOverlayRunning = false
            isOverlayStarting = false
            try {
                OrderRulesStorage.setOverlayEnabledNow(context, false)
            } catch (_: Throwable) {
            }
            showToast(context, message)
            notifyStateChanged()
        }

        private fun showToast(context: Context, message: String) {
            mainHandler.post {
                try {
                    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                } catch (_: Throwable) {
                }
            }
        }

        internal fun markRunning() {
            isOverlayRunning = true
            isOverlayStarting = false
            lastError = null
            notifyStateChanged()
        }

        internal fun markStopped() {
            isOverlayRunning = false
            isOverlayStarting = false
            notifyStateChanged()
        }

        private fun notifyStateChanged() {
            val running = isOverlayRunning
            val error = lastError
            mainHandler.post {
                for (listener in stateListeners) {
                    try {
                        listener.onOverlayStateChanged(running, error)
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    }

    private val serviceHandler = Handler(Looper.getMainLooper())
    private var windowManager: WindowManager? = null
    private var floatingView: View? = null
    private var pillParams: WindowManager.LayoutParams? = null
    private var txtToggle: TextView? = null
    private var txtMode: TextView? = null
    private var pulseView: View? = null
    private var btnSwipe: TextView? = null
    private var pulseAnimator: ObjectAnimator? = null
    private var listenersRegistered = false
    private var calibration: CalibrationOverlay? = null
    private var destroying = false
    private var shuttingDown = false
    private var manualActionRunning = false

    /** Umpan balik singkat yang ditampilkan PADA TOMBOL AKSI UTAMA (bukan pada chip mode). */
    private var feedbackText: String? = null

    /** Alasan pill disembunyikan (gestur sedang berjalan, kalibrasi terbuka). Hanya diakses di main thread. */
    private val hideReasons = LinkedHashSet<String>()
    private var activeGestures = 0

    /** Dibaca dari thread gestur; ditulis di main thread. */
    @Volatile
    private var pillVisibleOnScreen = false

    private val gestureSafetyRunnable = Runnable {
        activeGestures = 0
        removeHideReason(HIDE_REASON_GESTURE)
    }

    private val clearFeedbackRunnable = Runnable {
        feedbackText = null
        refreshPillUi()
    }

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            null, OrderRulesStorage.KEY_ENABLED, OrderRulesStorage.KEY_ACTION_MODE ->
                serviceHandler.post { refreshPillUi() }
            OrderRulesStorage.KEY_LAST_ACTION ->
                serviceHandler.post { onLastActionChanged() }
            else -> Unit
        }
    }

    override fun onCreate() {
        super.onCreate()
        activeInstance = WeakReference(this)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        activeInstance = WeakReference(this)
        when (intent?.action) {
            ACTION_STOP -> {
                // Tetap penuhi kontrak foreground bila (secara teori) dipanggil via startForegroundService.
                promoteToForeground()
                OrderRulesStorage.setOverlayEnabledNow(applicationContext, false)
                shutdown()
                return START_NOT_STICKY
            }
            ACTION_CALIBRATE -> {
                handleCalibrateCommand()
                return START_NOT_STICKY
            }
        }

        // 1) Foreground dulu — wajib setelah startForegroundService().
        val foregroundError = promoteToForeground()
        if (foregroundError != null) {
            failAndStop(foregroundError)
            return START_NOT_STICKY
        }

        // 2) Izin overlay bisa dicabut kapan saja.
        if (!Settings.canDrawOverlays(this)) {
            failAndStop("Izin \"Tampilkan di atas aplikasi lain\" dicabut. Floating widget dimatikan.")
            return START_NOT_STICKY
        }

        // 3) Pasang pill sekali saja.
        if (floatingView == null) {
            val overlayError = setupFloatingOverlay()
            if (overlayError != null) {
                failAndStop(overlayError)
                return START_NOT_STICKY
            }
        } else {
            refreshPillUi()
        }

        markRunning()
        // NOT_STICKY: jangan biarkan sistem menghidupkan ulang service dari latar belakang
        // (di Android 15 itu memicu ForegroundServiceStartNotAllowedException).
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        destroying = true
        dismissCalibration()
        removeOverlay()
        if (activeInstance?.get() === this) activeInstance = null
        markStopped()
        super.onDestroy()
    }

    // ---------------------------------------------------------------------------------------------
    // Foreground & notifikasi
    // ---------------------------------------------------------------------------------------------

    /** @return null bila sukses, atau pesan error yang jelas bila gagal. */
    private fun promoteToForeground(): String? {
        return try {
            ensureNotificationChannel()
            val notification = buildNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            null
        } catch (t: Throwable) {
            Log.e(TAG, "startForeground gagal", t)
            describeStartError(t)
        }
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Kontrol Mengambang Asisten Order ID",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Notifikasi wajib agar widget gestur tetap berjalan di atas Lalamove Driver."
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val piFlags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

        val openAppIntent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val openAppPending = PendingIntent.getActivity(this, REQUEST_OPEN_APP, openAppIntent, piFlags)

        val stopIntent = Intent(this, FloatingWidgetService::class.java).setAction(ACTION_STOP)
        val stopPending = PendingIntent.getService(this, REQUEST_STOP, stopIntent, piFlags)

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Asisten Order ID aktif")
            .setContentText("Widget gestur tap & swipe siap di atas Lalamove Driver.")
            .setContentIntent(openAppPending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setColor(ContextCompat.getColor(this, R.color.brand_orange))
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, "Tutup Widget", stopPending)

        val lalamoveIntent = try {
            packageManager.getLaunchIntentForPackage(LalamoveLauncher.PACKAGE)
        } catch (_: Throwable) {
            null
        }
        if (lalamoveIntent != null) {
            lalamoveIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            val lalamovePending = PendingIntent.getActivity(this, REQUEST_OPEN_LALAMOVE, lalamoveIntent, piFlags)
            builder.addAction(0, "Buka Lalamove", lalamovePending)
        }
        return builder.build()
    }

    // ---------------------------------------------------------------------------------------------
    // Kalibrasi
    // ---------------------------------------------------------------------------------------------

    private fun handleCalibrateCommand() {
        val foregroundError = promoteToForeground()
        if (foregroundError != null) {
            Toast.makeText(applicationContext, foregroundError, Toast.LENGTH_LONG).show()
            stopIfIdle()
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(
                applicationContext,
                "Izin \"Tampilkan di atas aplikasi lain\" belum aktif. Kalibrasi tidak bisa dibuka.",
                Toast.LENGTH_LONG
            ).show()
            stopIfIdle()
            return
        }
        // Pill ikut dipulihkan bila saklarnya aktif (disembunyikan selama kalibrasi).
        if (floatingView == null && OrderRulesStorage.isOverlayEnabled(applicationContext)) {
            val pillError = setupFloatingOverlay()
            if (pillError == null) {
                markRunning()
            } else {
                reportFailure(applicationContext, pillError)
            }
        }
        openCalibration()
    }

    private fun openCalibration() {
        val existing = calibration
        if (existing != null && !existing.isDismissed) return
        val wm = windowManager ?: (getSystemService(Context.WINDOW_SERVICE) as? WindowManager)?.also {
            windowManager = it
        }
        if (wm == null) {
            Toast.makeText(applicationContext, "WindowManager tidak tersedia, kalibrasi tidak bisa dibuka.", Toast.LENGTH_LONG).show()
            stopIfIdle()
            return
        }
        val overlay = CalibrationOverlay(this, wm) { saved -> onCalibrationClosed(saved) }
        calibration = overlay
        addHideReason(HIDE_REASON_CALIBRATION)
        val error = overlay.show()
        if (error != null) {
            calibration = null
            removeHideReason(HIDE_REASON_CALIBRATION)
            Toast.makeText(applicationContext, error, Toast.LENGTH_LONG).show()
            stopIfIdle()
        }
    }

    private fun onCalibrationClosed(saved: Boolean) {
        calibration = null
        removeHideReason(HIDE_REASON_CALIBRATION)
        if (saved) flashActionFeedback("✓ POSISI")
        refreshPillUi()
        if (!destroying && !shuttingDown) stopIfIdle()
    }

    private fun dismissCalibration() {
        val overlay = calibration ?: return
        calibration = null
        try {
            overlay.dismiss(saved = false)
        } catch (_: Throwable) {
        }
    }

    /** Layanan dihentikan bila pill tidak tampil dan kalibrasi sudah ditutup. */
    private fun stopIfIdle() {
        if (floatingView == null && calibration == null) {
            shutdown()
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Pill overlay
    // ---------------------------------------------------------------------------------------------

    /** @return null bila sukses, atau pesan error yang jelas bila gagal. */
    private fun setupFloatingOverlay(): String? {
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            ?: return "WindowManager tidak tersedia di perangkat ini."
        var addedView: View? = null
        return try {
            // Service tidak memiliki tema AppCompat/Material → wajib dibungkus ContextThemeWrapper.
            val themedContext = ContextThemeWrapper(this, R.style.Theme_AsistenOrderID_Overlay)
            val view = LayoutInflater.from(themedContext).inflate(R.layout.layout_floating_widget, null, false)

            val toggle = view.findViewById<TextView>(R.id.txtFloatingToggle)
            val mode = view.findViewById<TextView>(R.id.txtFloatingMode)
            val pulse = view.findViewById<View>(R.id.viewFloatingPulse)
            val swipe = view.findViewById<TextView>(R.id.btnFloatingSwipe)
            val calibrate = view.findViewById<View>(R.id.btnFloatingCalibrate)
            val lalamove = view.findViewById<View>(R.id.btnFloatingOpenLalamove)
            val openApp = view.findViewById<View>(R.id.btnFloatingOpenApp)
            val close = view.findViewById<View>(R.id.btnFloatingClose)

            toggle.setOnClickListener { toggleAutomation() }
            mode.setOnClickListener { cycleMode() }
            swipe.setOnClickListener { runMainAction() }
            calibrate.setOnClickListener { openCalibration() }
            lalamove.setOnClickListener { LalamoveLauncher.open(applicationContext) }
            openApp.setOnClickListener { openSettingsScreen() }
            close.setOnClickListener { closeWidget() }

            val params = buildLayoutParams()
            view.setOnTouchListener(DragTouchListener(params))

            wm.addView(view, params)
            addedView = view

            windowManager = wm
            floatingView = view
            pillParams = params
            txtToggle = toggle
            txtMode = mode
            pulseView = pulse
            btnSwipe = swipe

            OrderRulesStorage.registerListener(applicationContext, prefsListener)
            listenersRegistered = true

            applyPillVisibility()
            refreshPillUi()
            null
        } catch (t: Throwable) {
            Log.e(TAG, "Gagal memasang overlay", t)
            if (addedView != null) {
                try {
                    wm.removeView(addedView)
                } catch (_: Throwable) {
                }
            }
            floatingView = null
            pillParams = null
            if (t is WindowManager.BadTokenException || t is SecurityException) {
                describeStartError(t)
            } else {
                "Gagal menampilkan widget mengambang (${t.javaClass.simpleName}): ${t.message?.take(160) ?: "-"}"
            }
        }
    }

    private fun buildLayoutParams(): WindowManager.LayoutParams {
        val metrics = resources.displayMetrics
        val saved = OrderRulesStorage.getOverlayPosition(this)
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (saved?.first ?: (16 * metrics.density).toInt()).coerceAtLeast(0)
            y = (saved?.second ?: (metrics.heightPixels * 0.28f).toInt()).coerceAtLeast(0)
            windowAnimations = android.R.style.Animation_Toast
        }
    }

    private fun removeOverlay() {
        pulseAnimator?.cancel()
        pulseAnimator = null
        serviceHandler.removeCallbacks(gestureSafetyRunnable)
        serviceHandler.removeCallbacks(clearFeedbackRunnable)
        if (listenersRegistered) {
            OrderRulesStorage.unregisterListener(applicationContext, prefsListener)
            listenersRegistered = false
        }
        val view = floatingView
        if (view != null) {
            try {
                windowManager?.removeView(view)
            } catch (_: Throwable) {
            }
        }
        floatingView = null
        pillParams = null
        txtToggle = null
        txtMode = null
        pulseView = null
        btnSwipe = null
        pillVisibleOnScreen = false
    }

    private fun failAndStop(message: String) {
        reportFailure(applicationContext, message)
        shutdown()
    }

    private fun shutdown() {
        // Penjaga re-entrancy: menutup kalibrasi di sini memanggil onCalibrationClosed secara sinkron.
        if (shuttingDown) return
        shuttingDown = true
        try {
            dismissCalibration()
            removeOverlay()
            try {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            } catch (_: Throwable) {
            }
            markStopped()
            stopSelf()
        } finally {
            shuttingDown = false
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Pill transparan & tembus sentuh (selama gestur / kalibrasi)
    // ---------------------------------------------------------------------------------------------

    private fun onGestureBegin() {
        activeGestures++
        addHideReason(HIDE_REASON_GESTURE)
        serviceHandler.removeCallbacks(gestureSafetyRunnable)
        serviceHandler.postDelayed(gestureSafetyRunnable, PILL_HIDE_MAX_MS)
    }

    private fun onGestureEnd() {
        activeGestures = (activeGestures - 1).coerceAtLeast(0)
        if (activeGestures == 0) {
            serviceHandler.removeCallbacks(gestureSafetyRunnable)
            removeHideReason(HIDE_REASON_GESTURE)
        }
    }

    private fun addHideReason(reason: String) {
        if (hideReasons.add(reason)) applyPillVisibility()
    }

    private fun removeHideReason(reason: String) {
        if (hideReasons.remove(reason)) applyPillVisibility()
    }

    private fun applyPillVisibility() {
        val view = floatingView
        val params = pillParams
        if (view == null || params == null) {
            pillVisibleOnScreen = false
            return
        }
        val hidden = hideReasons.isNotEmpty()
        val newAlpha = if (hidden) 0f else 1f
        val newFlags = if (hidden) {
            params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        } else {
            params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        }
        if (params.alpha != newAlpha || params.flags != newFlags) {
            params.alpha = newAlpha
            params.flags = newFlags
            try {
                windowManager?.updateViewLayout(view, params)
            } catch (t: Throwable) {
                Log.w(TAG, "updateViewLayout pill gagal", t)
            }
        }
        pillVisibleOnScreen = !hidden
    }

    // ---------------------------------------------------------------------------------------------
    // Aksi tombol pill
    // ---------------------------------------------------------------------------------------------

    private fun toggleAutomation() {
        val nextState = !OrderRulesStorage.isEnabled(applicationContext)
        OrderRulesStorage.setEnabled(applicationContext, nextState)
        refreshPillUi()
        // Sengaja tanpa Toast saat AUTO menyala: Toast di bagian bawah bisa menutupi tombol "Ambil Order".
        if (nextState && !LalamoveAccessibilityService.isServiceRunning) {
            Toast.makeText(
                applicationContext,
                "AUTO: ON, tetapi Layanan Aksesibilitas belum aktif. Aktifkan dulu di aplikasi Asisten Order ID.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun cycleMode() {
        val next = OrderRulesStorage.load(applicationContext).actionMode.next()
        OrderRulesStorage.setActionMode(applicationContext, next)
        feedbackText = null
        serviceHandler.removeCallbacks(clearFeedbackRunnable)
        refreshPillUi()
    }

    /** Label tombol aksi utama sesuai mode (v11, Bug 2). */
    private fun mainActionLabel(mode: GestureActionMode): String = when (mode) {
        GestureActionMode.SWIPE_ONLY -> "Geser"
        GestureActionMode.TAP_ONLY -> "Klik"
        GestureActionMode.TAP_AND_SWIPE -> "Klik+Geser"
    }

    /**
     * Tombol aksi utama: menjalankan aksi instan sesuai mode terpilih (v11, Bug 2).
     * - SWIPE_ONLY → geser instan di posisi tersimpan.
     * - TAP_ONLY → klik instan di (tapX, tapY).
     * - TAP_AND_SWIPE → klik (tapX, tapY), jeda detailOpenDelayMs, lalu geser.
     * Umpan balik ("✓ OK" / "✗ GAGAL") muncul di tombol ini; label mode pada chip tetap terlihat.
     */
    private fun runMainAction() {
        if (manualActionRunning) return
        val app = applicationContext
        val mode = OrderRulesStorage.load(app).actionMode
        manualActionRunning = true
        btnSwipe?.alpha = 0.5f
        val label = "${mainActionLabel(mode)} manual (widget)"
        val callback: (LalamoveAccessibilityService.GestureOutcome) -> Unit = { outcome ->
            manualActionRunning = false
            btnSwipe?.alpha = 1f
            flashActionFeedback(if (outcome.success) "✓ OK" else "✗ GAGAL")
            if (!outcome.success) {
                Toast.makeText(app, "Asisten Order: ${outcome.message}", Toast.LENGTH_LONG).show()
            }
        }
        when (mode) {
            GestureActionMode.SWIPE_ONLY -> LalamoveAccessibilityService.requestSavedSwipe(app, label, callback)
            GestureActionMode.TAP_ONLY -> LalamoveAccessibilityService.requestSavedTap(app, label, callback)
            GestureActionMode.TAP_AND_SWIPE -> LalamoveAccessibilityService.requestSavedTapAndSwipe(app, label, callback)
        }
    }

    private fun closeWidget() {
        OrderRulesStorage.setOverlayEnabledNow(applicationContext, false)
        shutdown()
    }

    private fun openSettingsScreen() {
        try {
            val intent = Intent(applicationContext, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            )
            startActivity(intent)
        } catch (t: Throwable) {
            Toast.makeText(
                applicationContext,
                "Gagal membuka pengaturan: ${t.message ?: t.javaClass.simpleName}",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun onLastActionChanged() {
        if (manualActionRunning) return
        val summary = OrderRulesStorage.getLastActionSummary(applicationContext)
        flashActionFeedback(if (summary.contains("GAGAL")) "✗ GAGAL" else "✓ OK")
    }

    /** Umpan balik singkat pada tombol aksi utama; chip mode tidak disentuh (v11, Bug 2). */
    private fun flashActionFeedback(text: String) {
        if (btnSwipe == null) return
        feedbackText = text
        refreshPillUi()
        serviceHandler.removeCallbacks(clearFeedbackRunnable)
        serviceHandler.postDelayed(clearFeedbackRunnable, FEEDBACK_FLASH_MS)
    }

    private fun refreshPillUi() {
        val toggle = txtToggle ?: return
        val rules = OrderRulesStorage.load(applicationContext)
        val enabled = rules.enabled
        toggle.text = if (enabled) "AUTO: ON" else "AUTO: OFF"
        toggle.setBackgroundResource(if (enabled) R.drawable.bg_status_badge else R.drawable.bg_status_badge_off)
        updatePulse(enabled, LalamoveAccessibilityService.isServiceRunning)

        // Chip mode SELALU menampilkan mode terpilih (GESER / KLIK / KLIK+GESER), tidak pernah ditimpa.
        txtMode?.let { chip ->
            chip.text = rules.actionMode.shortLabel
            chip.setTextColor(ContextCompat.getColor(this, R.color.accent_cyan))
        }

        // Tombol aksi utama mengikuti mode; umpan balik singkat tampil di tombol ini.
        btnSwipe?.text = feedbackText ?: mainActionLabel(rules.actionMode)
    }

    private fun updatePulse(enabled: Boolean, accessibilityRunning: Boolean) {
        val dot = pulseView ?: return
        if (enabled && accessibilityRunning) {
            dot.setBackgroundResource(R.drawable.bg_pulse_dot_on)
            if (pulseAnimator == null && ValueAnimator.areAnimatorsEnabled()) {
                pulseAnimator = ObjectAnimator.ofPropertyValuesHolder(
                    dot,
                    PropertyValuesHolder.ofFloat(View.ALPHA, 1f, 0.35f),
                    PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.4f),
                    PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.4f)
                ).apply {
                    duration = 900L
                    repeatCount = ValueAnimator.INFINITE
                    repeatMode = ValueAnimator.REVERSE
                    interpolator = AccelerateDecelerateInterpolator()
                    start()
                }
            }
        } else {
            pulseAnimator?.cancel()
            pulseAnimator = null
            dot.alpha = 1f
            dot.scaleX = 1f
            dot.scaleY = 1f
            dot.setBackgroundResource(if (enabled) R.drawable.bg_pulse_dot_warn else R.drawable.bg_pulse_dot_off)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Geser (drag) pill
    // ---------------------------------------------------------------------------------------------

    private inner class DragTouchListener(
        private val params: WindowManager.LayoutParams
    ) : View.OnTouchListener {
        private val touchSlop = 8f * resources.displayMetrics.density
        private var startX = 0
        private var startY = 0
        private var downRawX = 0f
        private var downRawY = 0f
        private var dragging = false

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    downRawX = event.rawX
                    downRawY = event.rawY
                    dragging = false
                    // Wajib true agar ACTION_MOVE berikutnya diterima.
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        dragging = true
                    }
                    if (dragging) {
                        params.x = clamp(startX + dx.toInt(), resources.displayMetrics.widthPixels - v.width)
                        params.y = clamp(startY + dy.toInt(), resources.displayMetrics.heightPixels - v.height)
                        try {
                            windowManager?.updateViewLayout(v, params)
                        } catch (_: Throwable) {
                        }
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        OrderRulesStorage.saveOverlayPosition(applicationContext, params.x, params.y)
                    } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                        v.performClick()
                    }
                    dragging = false
                    return true
                }
            }
            return false
        }

        private fun clamp(value: Int, max: Int): Int = value.coerceIn(0, max.coerceAtLeast(0))
    }
}
