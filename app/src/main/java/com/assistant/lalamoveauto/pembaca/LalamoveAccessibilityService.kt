package com.assistant.lalamoveauto.pembaca

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * v10 (2.3.6) — layanan aksesibilitas khusus GESTUR TAP & SWIPE.
 *
 * Lalamove Driver di Android 15 memblokir pembacaan teks layar, jadi layanan ini TIDAK membaca isi order.
 * Yang dipakai hanya sinyal tanpa teks dari Lalamove (halaman berubah, panel baru, jendela baru, scroll,
 * klik) untuk menentukan KAPAN gestur dijalankan pada posisi hasil kalibrasi:
 *
 * - GESER (SWIPE_ONLY): saat halaman detail terbuka → satu `pendingSwipeRunnable` setelah detailOpenDelayMs
 *   (hanya bila sudah lewat scrollGuardMs dari scroll terakhir & swipeCooldownMs dari geser terakhir).
 * - KLIK (TAP_ONLY) & KLIK+GESER (TAP_AND_SWIPE): dijalankan siklus [watcherRunnable].
 *
 * Gestur memakai dispatchGesture (cukup izin Aksesibilitas); Shizuku hanya cadangan opsional.
 * Semua state otomasi hanya disentuh dari satu thread latar ("asisten-gesture-worker").
 */
class LalamoveAccessibilityService : AccessibilityService() {

    /** Hasil gestur yang diminta dari luar layanan (tombol Geser di widget, Tes Geser kalibrasi). */
    class GestureOutcome(val success: Boolean, val message: String)

    private class EventSnapshot(
        val type: Int,
        val contentChangeTypes: Int,
        val windowId: Int,
        val scrollDeltaX: Int,
        val scrollDeltaY: Int,
        val at: Long
    )

    private enum class Foreground { LALAMOVE, OTHER, UNKNOWN }

    private class ForegroundProbe(
        val state: Foreground,
        val windowId: Int,
        val keyboardVisible: Boolean,
        val detail: String
    )

    companion object {
        const val TARGET_PACKAGE = LalamoveLauncher.PACKAGE

        private const val TAG = "LalamoveA11y"
        private const val WATCHER_INTERVAL_MS = 300L
        private const val SHIZUKU_KEEPALIVE_MS = 15_000L
        private const val FOCUS_QUERY_CACHE_MS = 2_500L
        private const val FOCUS_QUERY_TIMEOUT_MS = 3_000L
        private const val RECENT_EVENT_MS = 3_000L

        /** Jeda "Lalamove baru dibuka" hanya berlaku bila aplikasi lain TERBUKTI di depan dalam jeda ini. */
        private const val RECENT_OTHER_MS = 4_000L
        private const val MAX_TRACKED_WINDOWS = 24
        private const val MONITOR_CONTENT_THROTTLE_MS = 1_000L

        @Volatile
        var isServiceRunning: Boolean = false
            private set

        @Volatile
        private var instanceRef: WeakReference<LalamoveAccessibilityService>? = null

        /** Monitor tanpa teks: event Lalamove terakhir yang diterima (ditampilkan di MainActivity). */
        @Volatile
        var lastEventLabel: String = "Belum ada event dari Lalamove sejak layanan aktif"
            private set

        /** Monitor: pemicu halaman terakhir (halaman berubah / panel baru / jendela baru). */
        @Volatile
        var lastTriggerLabel: String = "Belum ada pemicu halaman"
            private set

        /** Status otomasi saat ini, mis. "Siap: ketuk kartu order…". */
        @Volatile
        var automationStatus: String = "Layanan Aksesibilitas belum aktif"
            private set

        private val uiHandler = Handler(Looper.getMainLooper())
        private val windowPackageRegex = Regex("""\s([A-Za-z][\w]*(?:\.[\w]+)+)/""")

        /** Jendela sistem yang menutupi aplikasi (fokus bukan milik Lalamove walau mFocusedApp = Lalamove). */
        private val systemWindowMarkers = listOf(
            "NotificationShade", "StatusBar", "Keyguard", "InputMethod", "NavigationBar", "Recents",
            "ShellDropTarget", "VolumeDialog", "GlobalActions", "Application Not Responding", "Application Error"
        )

        /**
         * Geser horizontal yang diminta pengguna (tombol "Geser" di pill, "Tes Geser" kalibrasi).
         * Tidak memeriksa mode/AUTO — pengguna sendiri yang menekan tombolnya. Hasil dikirim ke [callback]
         * di main thread. Tanpa layanan aksesibilitas, dicoba lewat Shizuku (bila terhubung).
         */
        fun requestSwipe(
            context: Context,
            startX: Int,
            endX: Int,
            y: Int,
            durationMs: Int,
            label: String,
            callback: ((GestureOutcome) -> Unit)?
        ) {
            val app = context.applicationContext
            val service = instanceRef?.get()
            val handler = service?.worker
            if (service != null && handler != null && isServiceRunning) {
                val posted = handler.post {
                    try {
                        service.runRequestedSwipe(startX, endX, y, durationMs, label, callback)
                    } catch (t: Throwable) {
                        Log.w(TAG, "Geser manual gagal", t)
                        deliver(callback, GestureOutcome(false, "$label gagal (${t.javaClass.simpleName})"))
                    }
                }
                if (posted) return
            }
            val thread = Thread({
                val result = try {
                    GestureExecutor.swipeHorizontalDetailed(null, startX, endX, y, durationMs)
                } catch (t: Throwable) {
                    GestureExecutor.GestureResult(false, GestureExecutor.Route.NONE, t.javaClass.simpleName)
                }
                val message = if (result.success) {
                    "$label • ${clock()}${routeSuffix(result)}"
                } else {
                    "$label GAGAL • ${clock()} • ${result.message}"
                }
                try {
                    OrderRulesStorage.saveLastActionSummary(app, message)
                } catch (_: Throwable) {
                }
                deliver(callback, GestureOutcome(result.success, message))
            }, "asisten-geser-manual")
            thread.isDaemon = true
            thread.start()
        }

        /** Geser sekali memakai posisi tersimpan (tombol "Geser" di pill floating widget). */
        fun requestSavedSwipe(context: Context, label: String, callback: ((GestureOutcome) -> Unit)?) {
            val rules = OrderRulesStorage.load(context)
            requestSwipe(context, rules.swipeStartX, rules.swipeEndX, rules.swipeY, rules.swipeDurationMs, label, callback)
        }

        /**
         * v11 (Bug 3): klik sekali pada titik tersimpan (tapX, tapY) — tombol "Klik" di pill saat mode TAP_ONLY.
         * Tidak memeriksa mode/AUTO; pengguna sendiri yang menekan tombolnya.
         */
        fun requestSavedTap(context: Context, label: String, callback: ((GestureOutcome) -> Unit)?) {
            val app = context.applicationContext
            val service = instanceRef?.get()
            val handler = service?.worker
            if (service != null && handler != null && isServiceRunning) {
                val posted = handler.post {
                    try {
                        service.runRequestedSavedTap(label, callback)
                    } catch (t: Throwable) {
                        Log.w(TAG, "Klik manual gagal", t)
                        deliver(callback, GestureOutcome(false, "$label gagal (${t.javaClass.simpleName})"))
                    }
                }
                if (posted) return
            }
            val rules = OrderRulesStorage.load(app)
            val thread = Thread({
                val result = try {
                    GestureExecutor.tapPointDetailed(null, rules.tapX, rules.tapY)
                } catch (t: Throwable) {
                    GestureExecutor.GestureResult(false, GestureExecutor.Route.NONE, t.javaClass.simpleName)
                }
                val message = if (result.success) {
                    "$label • ${clock()}${routeSuffix(result)}"
                } else {
                    "$label GAGAL • ${clock()} • ${result.message}"
                }
                try {
                    OrderRulesStorage.saveLastActionSummary(app, message)
                } catch (_: Throwable) {
                }
                deliver(callback, GestureOutcome(result.success, message))
            }, "asisten-klik-manual")
            thread.isDaemon = true
            thread.start()
        }

        /**
         * v11 (Bug 3): klik titik tersimpan, tunggu detailOpenDelayMs, lalu geser — tombol "Klik+Geser" di pill
         * saat mode TAP_AND_SWIPE.
         */
        fun requestSavedTapAndSwipe(context: Context, label: String, callback: ((GestureOutcome) -> Unit)?) {
            val app = context.applicationContext
            val service = instanceRef?.get()
            val handler = service?.worker
            if (service != null && handler != null && isServiceRunning) {
                val posted = handler.post {
                    try {
                        service.runRequestedSavedTapAndSwipe(label, callback)
                    } catch (t: Throwable) {
                        Log.w(TAG, "Klik+geser manual gagal", t)
                        deliver(callback, GestureOutcome(false, "$label gagal (${t.javaClass.simpleName})"))
                    }
                }
                if (posted) return
            }
            val rules = OrderRulesStorage.load(app)
            val thread = Thread({
                val tap = try {
                    GestureExecutor.tapPointDetailed(null, rules.tapX, rules.tapY)
                } catch (t: Throwable) {
                    GestureExecutor.GestureResult(false, GestureExecutor.Route.NONE, t.javaClass.simpleName)
                }
                val success: Boolean
                val message: String
                if (!tap.success) {
                    success = false
                    message = "$label GAGAL (klik) • ${clock()} • ${tap.message}"
                } else {
                    sleepQuietly(rules.detailOpenDelayMs.toLong())
                    val swipe = try {
                        GestureExecutor.swipeHorizontalDetailed(null, rules.swipeStartX, rules.swipeEndX, rules.swipeY, rules.swipeDurationMs)
                    } catch (t: Throwable) {
                        GestureExecutor.GestureResult(false, GestureExecutor.Route.NONE, t.javaClass.simpleName)
                    }
                    success = swipe.success
                    message = if (swipe.success) {
                        "$label • ${clock()}${routeSuffix(swipe)}"
                    } else {
                        "$label GAGAL (geser) • ${clock()} • ${swipe.message}"
                    }
                }
                try {
                    OrderRulesStorage.saveLastActionSummary(app, message)
                } catch (_: Throwable) {
                }
                deliver(callback, GestureOutcome(success, message))
            }, "asisten-klikgeser-manual")
            thread.isDaemon = true
            thread.start()
        }

        private fun sleepQuietly(ms: Long) {
            if (ms <= 0L) return
            try {
                Thread.sleep(ms)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        private fun deliver(callback: ((GestureOutcome) -> Unit)?, outcome: GestureOutcome) {
            if (callback == null) return
            uiHandler.post {
                try {
                    callback(outcome)
                } catch (t: Throwable) {
                    Log.w(TAG, "Callback hasil gestur gagal", t)
                }
            }
        }

        private fun routeSuffix(result: GestureExecutor.GestureResult): String =
            if (result.route == GestureExecutor.Route.SHIZUKU) " • via Shizuku" else ""

        private fun clock(): String = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())

        /**
         * Paket jendela yang sedang fokus menurut `dumpsys window` (lewat Shizuku, OPSIONAL), atau null.
         * Jendela sistem tanpa paket (mis. NotificationShade) dilaporkan sebagai "sistem: …".
         */
        private fun queryFocusedPackage(): String? {
            if (!ShizukuBridge.hasPermission()) return null
            val output = try {
                ShizukuBridge.runDirectShellStdout(
                    "dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'",
                    FOCUS_QUERY_TIMEOUT_MS
                )
            } catch (_: Throwable) {
                null
            } ?: return null
            return parseFocusedPackage(output)
        }

        /**
         * Prioritas: paket di mCurrentFocus. Bila fokus berupa jendela tanpa paket:
         * - jendela sistem (NotificationShade, keyboard, dll.) → "sistem: …" (Lalamove tertutup);
         * - popup aplikasi atau fokus null → pakai mFocusedApp.
         */
        private fun parseFocusedPackage(output: String): String? {
            var focusSeen = false
            var focusPackage: String? = null
            var appPackage: String? = null
            for (raw in output.lineSequence()) {
                val line = raw.trim()
                if (line.startsWith("mCurrentFocus=") && !focusSeen) {
                    focusSeen = true
                    focusPackage = windowPackageRegex.find(line)?.groupValues?.get(1)
                    if (focusPackage == null && systemWindowMarkers.any { line.contains(it) }) {
                        return "sistem: " + line.substringAfter('=').take(48)
                    }
                } else if (line.startsWith("mFocusedApp=") && appPackage == null) {
                    appPackage = windowPackageRegex.find(line)?.groupValues?.get(1)
                }
            }
            return focusPackage ?: appPackage
        }
    }

    private var workerThread: HandlerThread? = null

    @Volatile
    private var worker: Handler? = null

    // ------------------------------------------------------------------------------------------------
    // Semua field di bawah ini HANYA diakses dari thread worker.
    // ------------------------------------------------------------------------------------------------
    private var rules = OrderRules()
    private var watcherRunning = false
    private var autoOnAt = 0L
    private var tapArmedAt = 0L

    private var lastScrollAt = 0L
    private var lastSwipeAt = 0L
    private var lastTapAt = 0L
    private var lastPageSignalAt = 0L
    private var lastClickAt = 0L
    private var lastLalamoveEventAt = 0L
    private var lalamoveEventCount = 0L
    private var lastContentMonitorAt = 0L
    private var tapCount = 0

    /** Satu-satunya geser terjadwal (mode GESER, atau geser berantai mode KLIK+GESER). */
    private var pendingSwipeRunnable: Runnable? = null

    private var lalamoveForeground = false
    private var lalamoveSince = 0L

    /** Terakhir kali aplikasi/jendela lain terbukti di depan (bukan Lalamove). */
    private var lastOtherAt = 0L
    private var homeWindowId = -1
    private var activeLalamoveWindowId = -1
    private val lalamoveWindowIds = LinkedHashSet<Int>()
    private val otherWindowIds = LinkedHashSet<Int>()

    private var lastShizukuKeepAliveAt = 0L
    private var focusQueryAt = 0L
    private var focusQueryResult: String? = null
    private var lastStatus = ""

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == OrderRulesStorage.KEY_LAST_ACTION) return@OnSharedPreferenceChangeListener
        worker?.post { safely("muat aturan") { reloadRules() } }
    }

    /** Siklus pemantau (tiap 300 ms selama AUTO: ON): deteksi Lalamove di depan, jendela baru, KLIK & KLIK+GESER. */
    private val watcherRunnable = object : Runnable {
        override fun run() {
            if (!rules.enabled) {
                watcherRunning = false
                return
            }
            safely("pemantau") { watcherTick() }
            val handler = worker
            if (handler != null && rules.enabled) {
                handler.postDelayed(this, WATCHER_INTERVAL_MS)
            } else {
                watcherRunning = false
            }
        }
    }

    // ------------------------------------------------------------------------------------------------
    // Siklus hidup layanan
    // ------------------------------------------------------------------------------------------------

    override fun onServiceConnected() {
        super.onServiceConnected()
        val thread = HandlerThread("asisten-gesture-worker").also { it.start() }
        workerThread = thread
        val handler = Handler(thread.looper)
        worker = handler
        instanceRef = WeakReference(this)
        isServiceRunning = true
        automationStatus = "Layanan Aksesibilitas aktif"

        ShizukuBridge.init(applicationContext)
        OrderRulesStorage.registerListener(applicationContext, prefsListener)
        handler.post { safely("muat aturan") { reloadRules() } }

        if (ShizukuBridge.hasPermission()) {
            ShizukuBridge.bindService(applicationContext)
        }
        FloatingWidgetService.notifyAccessibilityStateChanged()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.packageName?.toString() != TARGET_PACKAGE) return
        val handler = worker ?: return
        val hasScrollDelta = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
        val snapshot = EventSnapshot(
            type = event.eventType,
            contentChangeTypes = event.contentChangeTypes,
            windowId = event.windowId,
            scrollDeltaX = if (hasScrollDelta) event.scrollDeltaX else -1,
            scrollDeltaY = if (hasScrollDelta) event.scrollDeltaY else -1,
            at = SystemClock.elapsedRealtime()
        )
        handler.post { safely("event Lalamove") { handleLalamoveEvent(snapshot) } }
    }

    override fun onInterrupt() {
        worker?.post { safely("interupsi") { cancelPendingSwipe("interupsi sistem") } }
    }

    override fun onDestroy() {
        isServiceRunning = false
        if (instanceRef?.get() === this) instanceRef = null
        automationStatus = "Layanan Aksesibilitas nonaktif"
        try {
            OrderRulesStorage.unregisterListener(applicationContext, prefsListener)
        } catch (_: Throwable) {
        }
        worker?.removeCallbacksAndMessages(null)
        worker = null
        workerThread?.quitSafely()
        workerThread = null
        ShizukuBridge.unbindService()
        FloatingWidgetService.notifyAccessibilityStateChanged()
        super.onDestroy()
    }

    // ------------------------------------------------------------------------------------------------
    // Aturan & siklus
    // ------------------------------------------------------------------------------------------------

    private fun reloadRules() {
        val previous = rules
        val next = OrderRulesStorage.load(applicationContext)
        rules = next
        if (!next.enabled) {
            stopCycle()
            setStatus("AUTO: OFF")
            return
        }
        val switchedOn = !previous.enabled
        val modeChanged = previous.actionMode != next.actionMode
        if (switchedOn || modeChanged) {
            stopCycle()
            val now = SystemClock.elapsedRealtime()
            autoOnAt = now
            tapArmedAt = now
            tapCount = 0
            armForCurrentScreen(now)
            setStatus("AUTO: ON • ${next.actionMode.label}")
        }
        ensureWatcher()
    }

    /** Saat AUTO dinyalakan: halaman Lalamove yang sedang tampil dijadikan "halaman daftar" (home). */
    private fun armForCurrentScreen(now: Long) {
        val probe = probeForeground(now)
        when (probe.state) {
            Foreground.LALAMOVE -> {
                lalamoveForeground = true
                // Lalamove sudah di depan saat AUTO dinyalakan → tidak perlu jeda "baru dibuka".
                lalamoveSince = 0L
                homeWindowId = probe.windowId
                activeLalamoveWindowId = probe.windowId
            }
            Foreground.OTHER -> {
                lalamoveForeground = false
                lalamoveSince = 0L
                homeWindowId = -1
                activeLalamoveWindowId = -1
            }
            Foreground.UNKNOWN -> {
                // Isi jendela tidak terbaca (mis. Lalamove menyembunyikan root-nya). Jendela aktif saat ini
                // dicatat SEMENTARA sebagai halaman daftar; dikonfirmasi oleh event Lalamove berikutnya.
                lalamoveForeground = false
                lalamoveSince = 0L
                homeWindowId = probe.windowId
                activeLalamoveWindowId = probe.windowId
            }
        }
    }

    /** Lalamove baru terdeteksi di depan: jeda "baru dibuka" hanya bila aplikasi lain terbukti di depan barusan. */
    private fun markLalamoveForeground(windowId: Int, at: Long) {
        val cameFromOtherApp = lastOtherAt > 0L && at - lastOtherAt <= RECENT_OTHER_MS
        lalamoveForeground = true
        lalamoveSince = if (cameFromOtherApp) at else 0L
        if (cameFromOtherApp || homeWindowId < 0) {
            homeWindowId = windowId
            activeLalamoveWindowId = windowId
        }
    }

    private fun ensureWatcher() {
        if (watcherRunning || !rules.enabled) return
        val handler = worker ?: return
        watcherRunning = true
        handler.post(watcherRunnable)
    }

    private fun stopCycle() {
        cancelPendingSwipe(null)
        lastTapAt = 0L
        lastPageSignalAt = 0L
        lastClickAt = 0L
    }

    private fun disableAutomation() {
        rules = rules.copy(enabled = false)
        stopCycle()
        OrderRulesStorage.setEnabled(applicationContext, false)
        setStatus("AUTO: OFF (dimatikan otomatis)")
    }

    private fun watcherTick() {
        val now = SystemClock.elapsedRealtime()
        keepShizukuWarm(now)
        val probe = probeForeground(now)
        trackForeground(probe, now)

        if (CalibrationOverlay.isShowing) {
            cancelPendingSwipe("kalibrasi dibuka")
            setStatus("Kalibrasi sedang terbuka — otomasi dijeda")
            return
        }
        when (rules.actionMode) {
            GestureActionMode.SWIPE_ONLY -> swipeOnlyIdleStatus(probe)
            GestureActionMode.TAP_ONLY -> tapOnlyTick(now, probe)
            GestureActionMode.TAP_AND_SWIPE -> tapAndSwipeTick(now, probe)
        }
    }

    // ------------------------------------------------------------------------------------------------
    // Event Lalamove (tanpa teks)
    // ------------------------------------------------------------------------------------------------

    private fun handleLalamoveEvent(e: EventSnapshot) {
        lalamoveEventCount++
        lastLalamoveEventAt = e.at
        if (e.windowId >= 0) {
            rememberWindow(lalamoveWindowIds, e.windowId)
            otherWindowIds.remove(e.windowId)
        }
        val signal = GesturePolicy.classify(e.type, e.contentChangeTypes)
        updateEventMonitor(signal, e)

        when (signal) {
            LalamoveSignal.SCROLL -> {
                // Scroll karena tata letak (delta 0,0) bukan gerakan pengguna → diabaikan.
                if (e.scrollDeltaX == 0 && e.scrollDeltaY == 0) return
                lastScrollAt = e.at
                cancelPendingSwipe("layar di-scroll")
            }
            LalamoveSignal.CLICK -> lastClickAt = e.at
            LalamoveSignal.PAGE_STATE, LalamoveSignal.PANE_APPEARED -> {
                if (!rules.enabled) return
                if (!lalamoveForeground) {
                    // Lalamove baru terdeteksi di depan (dibuka dari aplikasi lain, atau root-nya tidak terbaca).
                    markLalamoveForeground(e.windowId, e.at)
                }
                if (GesturePolicy.acceptsPageEvent(e.windowId, activeLalamoveWindowId, homeWindowId)) {
                    onPageSignal(signal, e.windowId, e.at)
                } else {
                    setStatus("Kembali ke daftar order — pemicu diabaikan")
                }
            }
            else -> Unit
        }
    }

    private fun onPageSignal(signal: LalamoveSignal, windowId: Int, at: Long) {
        lastTriggerLabel = "${signal.label} • ${clock()} • jendela #$windowId"
        if (!rules.enabled) return
        if (lalamoveSince > 0L && at - lalamoveSince < GesturePolicy.LALAMOVE_SETTLE_MS) {
            setStatus("Pemicu diabaikan: Lalamove baru dibuka")
            return
        }
        when (rules.actionMode) {
            GestureActionMode.SWIPE_ONLY -> {
                lastPageSignalAt = at
                maybeScheduleAutoSwipe(signal)
            }
            GestureActionMode.TAP_ONLY, GestureActionMode.TAP_AND_SWIPE -> {
                if (lastTapAt <= 0L || lastTapAt < tapArmedAt) {
                    // Belum ada klik pada siklus ini: pengguna sendiri yang berpindah halaman.
                    // Halaman baru dijadikan "halaman daftar" dan klik ditunda sampai tampilan stabil.
                    if (windowId >= 0) {
                        homeWindowId = windowId
                        activeLalamoveWindowId = windowId
                    }
                    lalamoveSince = at
                    setStatus("Halaman berubah sebelum klik pertama — menunggu tampilan stabil")
                } else {
                    lastPageSignalAt = at
                }
            }
        }
    }

    private fun updateEventMonitor(signal: LalamoveSignal, e: EventSnapshot) {
        if (signal == LalamoveSignal.CONTENT) {
            if (e.at - lastContentMonitorAt < MONITOR_CONTENT_THROTTLE_MS) return
            lastContentMonitorAt = e.at
        }
        lastEventLabel = "${signal.label} • ${clock()} • jendela #${e.windowId} • total $lalamoveEventCount event"
    }

    // ------------------------------------------------------------------------------------------------
    // Mode GESER (SWIPE_ONLY)
    // ------------------------------------------------------------------------------------------------

    private fun maybeScheduleAutoSwipe(signal: LalamoveSignal) {
        val handler = worker ?: return
        val now = SystemClock.elapsedRealtime()
        val block = GesturePolicy.autoSwipeBlockReason(
            now = now,
            rules = rules,
            lalamoveForeground = lalamoveForeground,
            lalamoveSince = lalamoveSince,
            lastScrollAt = lastScrollAt,
            lastSwipeAt = lastSwipeAt,
            pending = pendingSwipeRunnable != null,
            calibrating = CalibrationOverlay.isShowing
        )
        if (block != null) {
            setStatus("Pemicu ${signal.label} diabaikan: $block")
            return
        }
        val delay = rules.detailOpenDelayMs.toLong()
        val runnable = object : Runnable {
            override fun run() {
                if (pendingSwipeRunnable === this) pendingSwipeRunnable = null
                safely("geser otomatis") { executeAutoSwipe() }
            }
        }
        pendingSwipeRunnable = runnable
        handler.postDelayed(runnable, delay)
        setStatus("Detail terbuka (${signal.label}) — geser dalam $delay ms")
    }

    private fun executeAutoSwipe() {
        val current = rules
        if (!current.enabled || current.actionMode != GestureActionMode.SWIPE_ONLY) return
        if (CalibrationOverlay.isShowing) {
            setStatus("Geser dibatalkan: kalibrasi sedang terbuka")
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (lastScrollAt > 0L && now - lastScrollAt < current.scrollGuardMs) {
            setStatus("Geser dibatalkan: baru saja di-scroll")
            return
        }
        if (lastSwipeAt > 0L && now - lastSwipeAt < current.swipeCooldownMs) {
            setStatus("Geser dibatalkan: jeda antar-geser (cooldown)")
            return
        }
        val probe = probeForeground(now)
        // v11 (Bug 1): hanya batalkan bila TERBUKTI aplikasi lain / sistem di depan. Saat Lalamove di depan
        // ATAU statusnya UNKNOWN (Android 15 sering menyembunyikan root Lalamove), gestur tetap dijalankan.
        if (probe.state == Foreground.OTHER) {
            setStatus("Geser dibatalkan: ${probe.detail}")
            return
        }
        if (probe.keyboardVisible) {
            setStatus("Geser dibatalkan: keyboard sedang terbuka")
            return
        }

        val result = GestureExecutor.swipeHorizontalDetailed(
            this,
            current.swipeStartX,
            current.swipeEndX,
            current.swipeY,
            current.swipeDurationMs
        )
        lastSwipeAt = SystemClock.elapsedRealtime()
        if (result.success) {
            val stop = current.stopAfterAction
            saveSummary(
                "Geser otomatis • ${clock()}${routeSuffix(result)}" +
                    if (stop) " • AUTO dimatikan (pengaman)" else ""
            )
            if (stop) {
                disableAutomation()
            } else {
                setStatus("Geser otomatis selesai • ${clock()}")
            }
        } else {
            saveSummary("Geser otomatis GAGAL • ${clock()} • ${result.message}")
            setStatus("Geser otomatis gagal: ${result.message}")
        }
    }

    private fun swipeOnlyIdleStatus(probe: ForegroundProbe) {
        when {
            pendingSwipeRunnable != null -> Unit
            probe.state != Foreground.LALAMOVE -> setStatus("Menunggu Lalamove di layar (${probe.detail})")
            else -> setStatus("Siap: ketuk kartu order, detail akan digeser otomatis")
        }
    }

    // ------------------------------------------------------------------------------------------------
    // Mode KLIK (TAP_ONLY)
    // ------------------------------------------------------------------------------------------------

    private fun tapOnlyTick(now: Long, probe: ForegroundProbe) {
        val current = rules
        if (lastTapAt > 0L && lastTapAt >= tapArmedAt) {
            val signal = GesturePolicy.signalAfterTap(lastTapAt, lastPageSignalAt, lastClickAt, current)
            when (GesturePolicy.tapOnlyOutcome(now, lastTapAt, current, signal)) {
                GesturePolicy.TapOutcome.WAITING -> {
                    setStatus("Menunggu detail terbuka setelah klik #$tapCount…")
                    return
                }
                GesturePolicy.TapOutcome.DETAIL_OPENED -> {
                    saveSummary(
                        "Klik otomatis • detail order terbuka • ${clock()} • AUTO dimatikan, " +
                            "periksa order lalu geser manual"
                    )
                    disableAutomation()
                    return
                }
                // v11 (Bug 3): NO_CHANGE — termasuk saat Lalamove tak mengirim event — terus mengetuk
                // sesuai tapIntervalMs sampai pengguna mematikan AUTO sendiri.
                GesturePolicy.TapOutcome.NO_CHANGE -> Unit
            }
        }
        val block = GesturePolicy.tapBlockReason(
            now = now,
            rules = current,
            lalamoveForeground = probe.state != Foreground.OTHER,
            keyboardVisible = probe.keyboardVisible,
            onHomeWindow = isOnHomeWindow(probe),
            autoOnAt = autoOnAt,
            lalamoveSince = lalamoveSince,
            lastScrollAt = lastScrollAt,
            lastTapAt = lastTapAt,
            lastSwipeAt = lastSwipeAt,
            busy = false,
            calibrating = CalibrationOverlay.isShowing
        )
        if (block != null) {
            setStatus("Klik ditahan: $block")
            return
        }
        performCardTap("Klik otomatis")
    }

    // ------------------------------------------------------------------------------------------------
    // Mode KLIK + GESER (TAP_AND_SWIPE)
    // ------------------------------------------------------------------------------------------------

    private fun tapAndSwipeTick(now: Long, probe: ForegroundProbe) {
        if (pendingSwipeRunnable != null) {
            setStatus("Klik #$tapCount terkirim — menunggu jeda detail…")
            return
        }
        val block = GesturePolicy.tapBlockReason(
            now = now,
            rules = rules,
            lalamoveForeground = probe.state != Foreground.OTHER,
            keyboardVisible = probe.keyboardVisible,
            onHomeWindow = isOnHomeWindow(probe),
            autoOnAt = autoOnAt,
            lalamoveSince = lalamoveSince,
            lastScrollAt = lastScrollAt,
            lastTapAt = lastTapAt,
            lastSwipeAt = lastSwipeAt,
            busy = false,
            calibrating = CalibrationOverlay.isShowing
        )
        if (block != null) {
            setStatus("Klik ditahan: $block")
            return
        }
        if (!performCardTap("Klik + Geser")) return
        scheduleChainedSwipe(lastTapAt)
    }

    private fun scheduleChainedSwipe(tapAt: Long) {
        val handler = worker ?: return
        val runnable = object : Runnable {
            override fun run() {
                if (pendingSwipeRunnable === this) pendingSwipeRunnable = null
                safely("geser berantai") { executeChainedSwipe(tapAt) }
            }
        }
        pendingSwipeRunnable = runnable
        handler.postDelayed(runnable, rules.detailOpenDelayMs.toLong())
    }

    private fun executeChainedSwipe(tapAt: Long) {
        val current = rules
        if (!current.enabled || current.actionMode != GestureActionMode.TAP_AND_SWIPE) return
        if (CalibrationOverlay.isShowing) return
        val now = SystemClock.elapsedRealtime()
        if (lastScrollAt >= tapAt) {
            setStatus("Geser berantai dibatalkan: layar di-scroll")
            return
        }
        val probe = probeForeground(now)
        // v11 (Bug 1): batal hanya bila aplikasi lain/sistem terbukti di depan; UNKNOWN tetap dijalankan.
        if (probe.state == Foreground.OTHER) {
            setStatus("Geser berantai dibatalkan: ${probe.detail}")
            return
        }
        if (probe.keyboardVisible) {
            setStatus("Geser berantai dibatalkan: keyboard sedang terbuka")
            return
        }
        val signal = GesturePolicy.signalAfterTap(tapAt, lastPageSignalAt, lastClickAt, current)
        val decision = GesturePolicy.chainedSwipeDecision(signal, lalamoveEventCount > 0L)
        if (decision == GesturePolicy.ChainDecision.SKIP_NO_DETAIL) {
            setStatus("Klik #$tapCount: detail tidak terdeteksi, geser dilewati • ${clock()}")
            return
        }

        val result = GestureExecutor.swipeHorizontalDetailed(
            this,
            current.swipeStartX,
            current.swipeEndX,
            current.swipeY,
            current.swipeDurationMs
        )
        lastSwipeAt = SystemClock.elapsedRealtime()
        if (result.success) {
            val stop = current.stopAfterAction
            val blindNote = if (decision == GesturePolicy.ChainDecision.SWIPE_BLIND) {
                " • tanpa konfirmasi (Lalamove tidak mengirim event)"
            } else {
                ""
            }
            saveSummary(
                "Klik + geser otomatis • ${clock()}$blindNote${routeSuffix(result)}" +
                    if (stop) " • AUTO dimatikan (pengaman)" else ""
            )
            if (stop) {
                disableAutomation()
            } else {
                setStatus("Klik + geser selesai • ${clock()}")
            }
        } else {
            saveSummary("Klik + geser GAGAL • ${clock()} • ${result.message}")
            setStatus("Geser berantai gagal: ${result.message}")
        }
    }

    // ------------------------------------------------------------------------------------------------
    // Gestur
    // ------------------------------------------------------------------------------------------------

    /** Ketuk kartu teratas (tapX, tapY). True bila gestur terkirim. */
    private fun performCardTap(label: String): Boolean {
        val current = rules
        val result = GestureExecutor.tapPointDetailed(this, current.tapX, current.tapY)
        lastTapAt = SystemClock.elapsedRealtime()
        if (result.success) {
            tapCount++
            setStatus("$label #$tapCount • ${clock()}${routeSuffix(result)}")
        } else {
            saveSummary("$label GAGAL • ${clock()} • ${result.message}")
            setStatus("$label gagal: ${result.message}")
        }
        return result.success
    }

    private fun runRequestedSwipe(
        startX: Int,
        endX: Int,
        y: Int,
        durationMs: Int,
        label: String,
        callback: ((GestureOutcome) -> Unit)?
    ) {
        cancelPendingSwipe(label)
        val result = GestureExecutor.swipeHorizontalDetailed(this, startX, endX, y, durationMs)
        lastSwipeAt = SystemClock.elapsedRealtime()
        val message = if (result.success) {
            "$label • ${clock()}${routeSuffix(result)}"
        } else {
            "$label GAGAL • ${clock()} • ${result.message}"
        }
        saveSummary(message)
        deliver(callback, GestureOutcome(result.success, message))
    }

    /** Klik titik tersimpan (dipicu tombol "Klik" di pill), dijalankan di thread worker. */
    private fun runRequestedSavedTap(label: String, callback: ((GestureOutcome) -> Unit)?) {
        cancelPendingSwipe(label)
        val current = rules
        val result = GestureExecutor.tapPointDetailed(this, current.tapX, current.tapY)
        lastTapAt = SystemClock.elapsedRealtime()
        val message = if (result.success) {
            "$label • ${clock()}${routeSuffix(result)}"
        } else {
            "$label GAGAL • ${clock()} • ${result.message}"
        }
        saveSummary(message)
        deliver(callback, GestureOutcome(result.success, message))
    }

    /** Klik titik tersimpan lalu geser setelah jeda detail (tombol "Klik+Geser" di pill). */
    private fun runRequestedSavedTapAndSwipe(label: String, callback: ((GestureOutcome) -> Unit)?) {
        cancelPendingSwipe(label)
        val current = rules
        val tap = GestureExecutor.tapPointDetailed(this, current.tapX, current.tapY)
        lastTapAt = SystemClock.elapsedRealtime()
        if (!tap.success) {
            val msg = "$label GAGAL (klik) • ${clock()} • ${tap.message}"
            saveSummary(msg)
            deliver(callback, GestureOutcome(false, msg))
            return
        }
        val swipeStep = Runnable {
            safely("klik+geser manual") {
                val swipe = GestureExecutor.swipeHorizontalDetailed(
                    this,
                    current.swipeStartX,
                    current.swipeEndX,
                    current.swipeY,
                    current.swipeDurationMs
                )
                lastSwipeAt = SystemClock.elapsedRealtime()
                val msg = if (swipe.success) {
                    "$label • ${clock()}${routeSuffix(swipe)}"
                } else {
                    "$label GAGAL (geser) • ${clock()} • ${swipe.message}"
                }
                saveSummary(msg)
                deliver(callback, GestureOutcome(swipe.success, msg))
            }
        }
        val handler = worker
        if (handler != null) {
            handler.postDelayed(swipeStep, current.detailOpenDelayMs.toLong())
        } else {
            swipeStep.run()
        }
    }

    private fun cancelPendingSwipe(reason: String?) {
        val runnable = pendingSwipeRunnable ?: return
        pendingSwipeRunnable = null
        worker?.removeCallbacks(runnable)
        if (reason != null) setStatus("Geser terjadwal dibatalkan: $reason")
    }

    // ------------------------------------------------------------------------------------------------
    // Deteksi Lalamove di depan (tanpa membaca teks)
    // ------------------------------------------------------------------------------------------------

    private fun isOnHomeWindow(probe: ForegroundProbe): Boolean =
        homeWindowId < 0 || probe.windowId < 0 || probe.windowId == homeWindowId

    private fun trackForeground(probe: ForegroundProbe, now: Long) {
        when (probe.state) {
            Foreground.LALAMOVE -> {
                if (!lalamoveForeground) {
                    markLalamoveForeground(probe.windowId, now)
                    if (activeLalamoveWindowId < 0) activeLalamoveWindowId = probe.windowId
                    return
                }
                val windowId = probe.windowId
                if (windowId < 0 || windowId == activeLalamoveWindowId) return
                activeLalamoveWindowId = windowId
                when {
                    homeWindowId < 0 -> homeWindowId = windowId
                    windowId == homeWindowId -> setStatus("Kembali ke daftar order")
                    else -> onPageSignal(LalamoveSignal.NEW_WINDOW, windowId, now)
                }
            }
            Foreground.OTHER -> {
                if (lalamoveForeground) {
                    lalamoveForeground = false
                    lalamoveSince = 0L
                    homeWindowId = -1
                    activeLalamoveWindowId = -1
                    cancelPendingSwipe("Lalamove tidak di depan")
                }
            }
            Foreground.UNKNOWN -> Unit
        }
    }

    /**
     * Menentukan apakah Lalamove sedang di depan. Urutan bukti:
     * 1. paket root jendela aktif (pasti);
     * 2. jenis jendela aktif bukan aplikasi (notification shade, keyboard, dll.) → bukan Lalamove;
     * 3. judul jendela / id jendela yang sudah dikenal dari event Lalamove;
     * 4. (opsional) fokus jendela dari `dumpsys window` lewat Shizuku;
     * 5. event Lalamove dalam 3 detik terakhir (hanya bila info jendela tidak tersedia sama sekali).
     */
    private fun probeForeground(now: Long): ForegroundProbe {
        val probe = detectForeground(now)
        if (probe.state == Foreground.OTHER) lastOtherAt = now
        return probe
    }

    private fun detectForeground(now: Long): ForegroundProbe {
        var keyboard = false
        var active: AccessibilityWindowInfo? = null
        var focused: AccessibilityWindowInfo? = null
        val windowList: List<AccessibilityWindowInfo> = try {
            windows.orEmpty()
        } catch (_: Throwable) {
            emptyList()
        }
        for (window in windowList) {
            if (window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) keyboard = true
            if (active == null && window.isActive) active = window
            if (focused == null && window.isFocused) focused = window
        }
        val target = active ?: focused
        val root = try {
            rootInActiveWindow
        } catch (_: Throwable) {
            null
        }
        val rootPackage = root?.packageName?.toString()
        val windowId = target?.id ?: (root?.windowId ?: -1)
        val windowType = target?.type ?: -1

        if (rootPackage != null) {
            return if (rootPackage == TARGET_PACKAGE) {
                rememberWindow(lalamoveWindowIds, windowId)
                otherWindowIds.remove(windowId)
                ForegroundProbe(Foreground.LALAMOVE, windowId, keyboard, "Lalamove di depan")
            } else {
                rememberWindow(otherWindowIds, windowId)
                lalamoveWindowIds.remove(windowId)
                ForegroundProbe(Foreground.OTHER, windowId, keyboard, "aplikasi lain di depan ($rootPackage)")
            }
        }
        if (windowType >= 0 && windowType != AccessibilityWindowInfo.TYPE_APPLICATION) {
            return ForegroundProbe(Foreground.OTHER, windowId, keyboard, "jendela sistem di depan")
        }
        val title = try {
            target?.title?.toString()
        } catch (_: Throwable) {
            null
        }
        if (title != null && title.contains("lalamove", ignoreCase = true)) {
            rememberWindow(lalamoveWindowIds, windowId)
            return ForegroundProbe(Foreground.LALAMOVE, windowId, keyboard, "judul jendela Lalamove")
        }
        if (windowId >= 0 && windowId in lalamoveWindowIds) {
            return ForegroundProbe(Foreground.LALAMOVE, windowId, keyboard, "jendela Lalamove dikenal")
        }
        if (windowId >= 0 && windowId in otherWindowIds) {
            return ForegroundProbe(Foreground.OTHER, windowId, keyboard, "jendela aplikasi lain")
        }
        val focusPackage = focusedPackageViaShizuku(now)
        if (focusPackage != null) {
            return if (focusPackage == TARGET_PACKAGE) {
                rememberWindow(lalamoveWindowIds, windowId)
                ForegroundProbe(Foreground.LALAMOVE, windowId, keyboard, "fokus Lalamove (Shizuku)")
            } else {
                ForegroundProbe(Foreground.OTHER, windowId, keyboard, "fokus $focusPackage (Shizuku)")
            }
        }
        if (windowId < 0 && lastLalamoveEventAt > 0L && now - lastLalamoveEventAt <= RECENT_EVENT_MS) {
            return ForegroundProbe(Foreground.LALAMOVE, windowId, keyboard, "event Lalamove terbaru")
        }
        return ForegroundProbe(Foreground.UNKNOWN, windowId, keyboard, "Lalamove tidak terdeteksi di layar")
    }

    private fun focusedPackageViaShizuku(now: Long): String? {
        if (!ShizukuBridge.hasPermission()) return null
        if (focusQueryAt > 0L && now - focusQueryAt < FOCUS_QUERY_CACHE_MS) return focusQueryResult
        focusQueryAt = now
        focusQueryResult = queryFocusedPackage()
        return focusQueryResult
    }

    private fun rememberWindow(set: LinkedHashSet<Int>, windowId: Int) {
        if (windowId < 0) return
        set.remove(windowId)
        set.add(windowId)
        while (set.size > MAX_TRACKED_WINDOWS) {
            val oldest = set.iterator().next()
            set.remove(oldest)
        }
    }

    private fun keepShizukuWarm(now: Long) {
        if (now - lastShizukuKeepAliveAt < SHIZUKU_KEEPALIVE_MS) return
        lastShizukuKeepAliveAt = now
        try {
            ShizukuBridge.ensureBound(applicationContext)
        } catch (_: Throwable) {
        }
    }

    // ------------------------------------------------------------------------------------------------
    // Utilitas
    // ------------------------------------------------------------------------------------------------

    private fun saveSummary(text: String) {
        try {
            OrderRulesStorage.saveLastActionSummary(applicationContext, text)
        } catch (t: Throwable) {
            Log.w(TAG, "Gagal menyimpan ringkasan aksi", t)
        }
    }

    private fun setStatus(text: String) {
        if (text == lastStatus) return
        lastStatus = text
        automationStatus = text
    }

    private inline fun safely(label: String, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            Log.w(TAG, "Kesalahan saat $label", t)
        }
    }
}
