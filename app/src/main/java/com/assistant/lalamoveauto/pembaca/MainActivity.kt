package com.assistant.lalamoveauto.pembaca

import android.Manifest
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.CompoundButton
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.assistant.lalamoveauto.pembaca.databinding.ActivityMainBinding
import com.assistant.lalamoveauto.pembaca.ui.GlowClock
import com.assistant.lalamoveauto.pembaca.ui.PulseDotView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import rikka.shizuku.Shizuku

class MainActivity : AppCompatActivity() {

    companion object {
        private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
        private const val MONITOR_REFRESH_MS = 1_000L
    }

    private lateinit var binding: ActivityMainBinding
    private val shizukuPermissionRequestCode = 2340

    /** true saat UI diubah dari kode, agar listener saklar/radio tidak ikut terpicu. */
    private var suppressUiCallbacks = false

    /** Pengguna menyalakan saklar overlay tetapi harus memberi izin overlay dulu. */
    private var pendingOverlayEnable = false

    /** Pengguna menekan Kalibrasi tetapi harus memberi izin overlay dulu. */
    private var pendingCalibration = false

    /** Tampilkan Toast hasil koneksi Shizuku hanya bila pengguna yang memintanya. */
    private var userRequestedShizukuConnect = false

    private var lalamoveInstalled = false
    private var shizukuListenerRegistered = false

    /** Cap waktu kalibrasi yang sudah dimuat ke kolom koordinat (untuk memuat ulang setelah kalibrasi overlay). */
    private var loadedCalibrationStamp = 0L

    private val monitorHandler = Handler(Looper.getMainLooper())
    private val monitorRunnable = object : Runnable {
        override fun run() {
            if (!isFinishing && !isDestroyed) {
                refreshMonitor()
                monitorHandler.postDelayed(this, MONITOR_REFRESH_MS)
            }
        }
    }

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) {
                toast(
                    "Izin notifikasi ditolak. Widget tetap berjalan, tetapi notifikasi layanannya tidak tampil.",
                    long = true
                )
            }
            startOverlayService()
        }

    private val shizukuPermissionListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == shizukuPermissionRequestCode) {
                runOnUiThread {
                    onShizukuPermissionResult(grantResult == PackageManager.PERMISSION_GRANTED)
                }
            }
        }

    /** Dipicu langsung saat onServiceConnected / onServiceDisconnected / gagal / timeout. */
    private val shizukuConnectionListener = ShizukuBridge.ConnectionListener { state, message ->
        runOnUiThread { onShizukuStateChanged(state, message) }
    }

    private val overlayStateListener = FloatingWidgetService.StateListener { _, _ ->
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                syncSwitchesFromStorage()
                refreshStatuses()
            }
        }
    }

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            when (key) {
                OrderRulesStorage.KEY_CALIBRATION_STAMP -> reloadPointsIfCalibrated()
                OrderRulesStorage.KEY_ACTION_MODE -> syncModeFromStorage()
                else -> Unit
            }
            syncSwitchesFromStorage()
            refreshStatuses()
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------------------------------------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        applyWindowInsets()

        ShizukuBridge.init(applicationContext)
        try {
            Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
            shizukuListenerRegistered = true
        } catch (_: Throwable) {
        }

        lalamoveInstalled = LalamoveLauncher.isInstalled(this)
        loadSavedRulesToUi()
        setupListeners()
        refreshStatuses()

        if (savedInstanceState == null) {
            playEntranceAnimation()
        }
        showCrashNoteIfAny()
    }

    override fun onStart() {
        super.onStart()
        GlowClock.setPaused(false)
        ShizukuBridge.addConnectionListener(shizukuConnectionListener)
        FloatingWidgetService.addStateListener(overlayStateListener)
        OrderRulesStorage.registerListener(this, prefsListener)
        monitorHandler.removeCallbacks(monitorRunnable)
        monitorHandler.post(monitorRunnable)
    }

    override fun onResume() {
        super.onResume()
        lalamoveInstalled = LalamoveLauncher.isInstalled(this)

        if (ShizukuBridge.hasPermission()) {
            ShizukuBridge.bindService(applicationContext)
        }
        syncSwitchesFromStorage()
        syncModeFromStorage()
        reloadPointsIfCalibrated()

        if (pendingOverlayEnable) {
            pendingOverlayEnable = false
            if (Settings.canDrawOverlays(this)) {
                beginEnableOverlay()
            } else {
                toast("Izin \"Tampilkan di atas aplikasi lain\" belum diberikan, widget tetap mati.", long = true)
            }
        } else {
            autoRestoreOverlay()
        }

        if (pendingCalibration) {
            pendingCalibration = false
            if (Settings.canDrawOverlays(this)) {
                launchCalibration()
            } else {
                toast("Izin \"Tampilkan di atas aplikasi lain\" belum diberikan, kalibrasi dibatalkan.", long = true)
            }
        }
        refreshStatuses()
    }

    override fun onStop() {
        monitorHandler.removeCallbacks(monitorRunnable)
        ShizukuBridge.removeConnectionListener(shizukuConnectionListener)
        FloatingWidgetService.removeStateListener(overlayStateListener)
        OrderRulesStorage.unregisterListener(this, prefsListener)
        GlowClock.setPaused(true)
        super.onStop()
    }

    override fun onDestroy() {
        monitorHandler.removeCallbacks(monitorRunnable)
        if (shizukuListenerRegistered) {
            try {
                Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
            } catch (_: Throwable) {
            }
            shizukuListenerRegistered = false
        }
        super.onDestroy()
    }

    // ---------------------------------------------------------------------------------------------
    // Setup UI
    // ---------------------------------------------------------------------------------------------

    /** Android 15 (targetSdk 35) memaksa edge-to-edge: beri padding sesuai status bar, nav bar & keyboard. */
    private fun applyWindowInsets() {
        val scroll = binding.scrollContent
        val baseLeft = scroll.paddingLeft
        val baseTop = scroll.paddingTop
        val baseRight = scroll.paddingRight
        val baseBottom = scroll.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val keyboardVisible = ime.bottom > bars.bottom

            scroll.setPadding(
                baseLeft + bars.left,
                baseTop + bars.top,
                baseRight + bars.right,
                baseBottom + if (keyboardVisible) 0 else bars.bottom
            )
            val params = scroll.layoutParams as ViewGroup.MarginLayoutParams
            val newBottomMargin = if (keyboardVisible) ime.bottom else 0
            if (params.bottomMargin != newBottomMargin) {
                params.bottomMargin = newBottomMargin
                scroll.layoutParams = params
            }
            WindowInsetsCompat.CONSUMED
        }
    }

    private fun loadSavedRulesToUi() {
        val rules = OrderRulesStorage.load(this)
        withSuppressedCallbacks {
            binding.switchEnableService.isChecked = rules.enabled
            binding.switchFloatingOverlay.isChecked = rules.floatingOverlayEnabled
            binding.switchStopAfterAction.isChecked = rules.stopAfterAction
            checkModeRadio(rules.actionMode)
            fillPointFields(rules.points)
            fillTimingFields(rules)
        }
        loadedCalibrationStamp = OrderRulesStorage.getCalibrationStamp(this)
        updateModeDescription(rules.actionMode)
        updateScreenInfo()
        clearFieldErrors()
    }

    private fun setupListeners() {
        binding.btnOpenLalamove.setOnClickListener {
            LalamoveLauncher.open(this)
        }

        binding.btnOpenAccessibility.setOnClickListener {
            openAccessibilitySettings()
        }

        binding.btnRequestShizuku.setOnClickListener {
            onShizukuButtonClicked()
        }

        binding.switchFloatingOverlay.setOnCheckedChangeListener { _, isChecked ->
            if (suppressUiCallbacks) return@setOnCheckedChangeListener
            if (isChecked) beginEnableOverlay() else disableOverlay()
        }

        binding.switchEnableService.setOnCheckedChangeListener { _, isChecked ->
            if (suppressUiCallbacks) return@setOnCheckedChangeListener
            OrderRulesStorage.setEnabled(this, isChecked)
            if (isChecked && !LalamoveAccessibilityService.isServiceRunning) {
                toast(
                    "AUTO: ON, tetapi Layanan Aksesibilitas belum aktif. Aktifkan agar gestur bisa dijalankan.",
                    long = true
                )
            }
            refreshStatuses()
        }

        binding.radioGroupMode.setOnCheckedChangeListener { _, checkedId ->
            if (suppressUiCallbacks) return@setOnCheckedChangeListener
            val mode = modeForRadio(checkedId)
            OrderRulesStorage.setActionMode(this, mode)
            updateModeDescription(mode)
            toast("Mode: ${mode.label}")
        }

        binding.switchStopAfterAction.setOnCheckedChangeListener { _, isChecked ->
            if (suppressUiCallbacks) return@setOnCheckedChangeListener
            OrderRulesStorage.setStopAfterAction(this, isChecked)
            if (!isChecked) {
                toast(
                    "Pengaman dimatikan: AUTO tetap menyala setelah geser otomatis. Hati-hati dengan slider " +
                        "Tiba / Ambil Barang / Selesai saat order berjalan.",
                    long = true
                )
            }
        }

        binding.btnCalibrate.setOnClickListener {
            startCalibrationFlow()
        }

        binding.btnResetDefaults.setOnClickListener {
            confirmResetDefaults()
        }

        binding.btnSaveRules.setOnClickListener {
            saveGestureSettingsFromUi()
        }
    }

    private fun playEntranceAnimation() {
        val column = binding.contentColumn
        val offset = 26f * resources.displayMetrics.density
        for (index in 0 until column.childCount) {
            val child = column.getChildAt(index)
            child.alpha = 0f
            child.translationY = offset
            child.animate()
                .alpha(1f)
                .translationY(0f)
                .setStartDelay(55L * index.coerceAtMost(8))
                .setDuration(420L)
                .setInterpolator(DecelerateInterpolator(1.6f))
                .start()
        }
    }

    private fun showCrashNoteIfAny() {
        val note = OrderRulesStorage.consumeCrashNote(this) ?: return
        try {
            MaterialAlertDialogBuilder(this)
                .setTitle("Floating Widget dimatikan otomatis")
                .setMessage(note)
                .setPositiveButton("Mengerti", null)
                .show()
        } catch (_: Throwable) {
            toast(note, long = true)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Mode, posisi & waktu gestur
    // ---------------------------------------------------------------------------------------------

    private fun modeForRadio(checkedId: Int): GestureActionMode = when (checkedId) {
        R.id.radioModeTap -> GestureActionMode.TAP_ONLY
        R.id.radioModeTapSwipe -> GestureActionMode.TAP_AND_SWIPE
        else -> GestureActionMode.SWIPE_ONLY
    }

    private fun checkModeRadio(mode: GestureActionMode) {
        when (mode) {
            GestureActionMode.SWIPE_ONLY -> binding.radioModeSwipe.isChecked = true
            GestureActionMode.TAP_ONLY -> binding.radioModeTap.isChecked = true
            GestureActionMode.TAP_AND_SWIPE -> binding.radioModeTapSwipe.isChecked = true
        }
    }

    private fun updateModeDescription(mode: GestureActionMode) {
        binding.textModeDescription.text = mode.description
    }

    /** Mode diganti dari pill floating widget → samakan radio di layar ini (tanpa memicu listener). */
    private fun syncModeFromStorage() {
        val mode = OrderRulesStorage.load(this).actionMode
        if (modeForRadio(binding.radioGroupMode.checkedRadioButtonId) != mode) {
            withSuppressedCallbacks { checkModeRadio(mode) }
        }
        updateModeDescription(mode)
    }

    private fun fillPointFields(points: GesturePoints) {
        binding.editTapX.setText(points.tapX.toString())
        binding.editTapY.setText(points.tapY.toString())
        binding.editSwipeStartX.setText(points.swipeStartX.toString())
        binding.editSwipeEndX.setText(points.swipeEndX.toString())
        binding.editSwipeY.setText(points.swipeY.toString())
    }

    private fun fillTimingFields(rules: OrderRules) {
        binding.editDetailDelay.setText(rules.detailOpenDelayMs.toString())
        binding.editSwipeDuration.setText(rules.swipeDurationMs.toString())
        binding.editScrollGuard.setText(rules.scrollGuardMs.toString())
        binding.editSwipeCooldown.setText(rules.swipeCooldownMs.toString())
        binding.editTapInterval.setText(rules.tapIntervalMs.toString())
    }

    /** Kalibrasi overlay baru saja menyimpan posisi → isi ulang kolom koordinat. */
    private fun reloadPointsIfCalibrated() {
        val stamp = OrderRulesStorage.getCalibrationStamp(this)
        if (stamp == loadedCalibrationStamp) return
        loadedCalibrationStamp = stamp
        val rules = OrderRulesStorage.load(this)
        withSuppressedCallbacks { fillPointFields(rules.points) }
        for (layout in pointLayouts()) layout.error = null
    }

    private fun updateScreenInfo() {
        val screen = GestureExecutor.screenSize(this)
        binding.textScreenInfo.text = "${screen.x}×${screen.y}"
        val reference = screen.x == GestureDefaults.REFERENCE_WIDTH && screen.y == GestureDefaults.REFERENCE_HEIGHT
        binding.textScreenHint.text = if (reference) {
            "Koordinat dalam piksel layar penuh. Nilai bawaan dibuat untuk layar ini (1080 × 2436). " +
                "Gunakan Kalibrasi bila posisi kartu/tombol Lalamove berbeda."
        } else {
            "Koordinat dalam piksel layar penuh. Layar HP ini ${screen.x} × ${screen.y}, berbeda dari acuan " +
                "1080 × 2436, jadi nilai bawaan sudah disesuaikan — sebaiknya tetap lakukan Kalibrasi."
        }
    }

    private fun pointLayouts(): List<TextInputLayout> = listOf(
        binding.layoutTapX,
        binding.layoutTapY,
        binding.layoutSwipeStartX,
        binding.layoutSwipeEndX,
        binding.layoutSwipeY
    )

    private fun clearFieldErrors() {
        val all = pointLayouts() + listOf(
            binding.layoutDetailDelay,
            binding.layoutSwipeDuration,
            binding.layoutScrollGuard,
            binding.layoutSwipeCooldown,
            binding.layoutTapInterval
        )
        for (layout in all) layout.error = null
    }

    /**
     * Membaca angka dari kolom. Kolom kosong → [fallback]; nilai di luar batas dikunci ke [range]
     * dan dicatat di [adjusted] agar pengguna tahu.
     */
    private fun readField(
        edit: TextInputEditText,
        fallback: Int,
        range: IntRange,
        label: String,
        adjusted: MutableList<String>
    ): Int {
        val digits = edit.text?.toString().orEmpty().filter { it.isDigit() }.take(6)
        val parsed = digits.toIntOrNull()
        if (parsed == null) {
            val safeFallback = fallback.coerceIn(range)
            adjusted.add("$label kosong → $safeFallback")
            return safeFallback
        }
        val safe = parsed.coerceIn(range)
        if (safe != parsed) adjusted.add("$label → $safe")
        return safe
    }

    private fun saveGestureSettingsFromUi() {
        clearFieldErrors()
        val stored = OrderRulesStorage.load(this)
        val screen = GestureExecutor.screenSize(this)
        val xRange = 0..(screen.x - 1).coerceAtLeast(0)
        val yRange = 0..(screen.y - 1).coerceAtLeast(0)
        val adjusted = mutableListOf<String>()

        val tapX = readField(binding.editTapX, stored.tapX, xRange, "Klik X", adjusted)
        val tapY = readField(binding.editTapY, stored.tapY, yRange, "Klik Y", adjusted)
        val swipeStartX = readField(binding.editSwipeStartX, stored.swipeStartX, xRange, "Mulai X", adjusted)
        val swipeEndX = readField(binding.editSwipeEndX, stored.swipeEndX, xRange, "Akhir X", adjusted)
        val swipeY = readField(binding.editSwipeY, stored.swipeY, yRange, "Geser Y", adjusted)
        val detailDelay = readField(
            binding.editDetailDelay, stored.detailOpenDelayMs, GestureDefaults.DETAIL_OPEN_DELAY_RANGE,
            "Jeda detail", adjusted
        )
        val swipeDuration = readField(
            binding.editSwipeDuration, stored.swipeDurationMs, GestureDefaults.SWIPE_DURATION_RANGE,
            "Durasi geser", adjusted
        )
        val scrollGuard = readField(
            binding.editScrollGuard, stored.scrollGuardMs, GestureDefaults.SCROLL_GUARD_RANGE,
            "Jeda scroll", adjusted
        )
        val swipeCooldown = readField(
            binding.editSwipeCooldown, stored.swipeCooldownMs, GestureDefaults.SWIPE_COOLDOWN_RANGE,
            "Jeda antar-geser", adjusted
        )
        val tapInterval = readField(
            binding.editTapInterval, stored.tapIntervalMs, GestureDefaults.TAP_INTERVAL_RANGE,
            "Interval klik", adjusted
        )

        if (swipeEndX - swipeStartX < GestureDefaults.MIN_SWIPE_SPAN_PX) {
            val message = "Minimal ${GestureDefaults.MIN_SWIPE_SPAN_PX} px di kanan Mulai X"
            binding.layoutSwipeEndX.error = message
            binding.layoutSwipeStartX.error = " "
            toast(
                "Akhir X harus lebih besar dari Mulai X (minimal ${GestureDefaults.MIN_SWIPE_SPAN_PX} px). " +
                    "Pengaturan belum disimpan.",
                long = true
            )
            return
        }

        val updated = stored.copy(
            actionMode = modeForRadio(binding.radioGroupMode.checkedRadioButtonId),
            tapX = tapX,
            tapY = tapY,
            swipeStartX = swipeStartX,
            swipeEndX = swipeEndX,
            swipeY = swipeY,
            detailOpenDelayMs = detailDelay,
            swipeDurationMs = swipeDuration,
            scrollGuardMs = scrollGuard,
            swipeCooldownMs = swipeCooldown,
            tapIntervalMs = tapInterval,
            stopAfterAction = binding.switchStopAfterAction.isChecked
        )
        OrderRulesStorage.saveGestureSettings(this, updated)
        loadSavedRulesToUi()

        if (adjusted.isEmpty()) {
            toast("Semua pengaturan gestur tersimpan")
        } else {
            toast("Tersimpan. Disesuaikan ke batas aman: ${adjusted.joinToString(", ")}", long = true)
        }
        refreshStatuses()
    }

    private fun confirmResetDefaults() {
        val screen = GestureExecutor.screenSize(this)
        val defaults = GestureDefaults.pointsForScreen(screen.x, screen.y)
        val message = "Posisi & semua waktu gestur dikembalikan ke bawaan:\n\n" +
            "• Klik kartu: X ${defaults.tapX}, Y ${defaults.tapY}\n" +
            "• Geser: X ${defaults.swipeStartX} → ${defaults.swipeEndX}, Y ${defaults.swipeY}\n" +
            "• Jeda detail ${GestureDefaults.DETAIL_OPEN_DELAY_MS} ms • durasi geser ${GestureDefaults.SWIPE_DURATION_MS} ms\n" +
            "• Jeda scroll ${GestureDefaults.SCROLL_GUARD_MS} ms • jeda antar-geser ${GestureDefaults.SWIPE_COOLDOWN_MS} ms\n" +
            "• Interval klik ${GestureDefaults.TAP_INTERVAL_MS} ms\n\n" +
            "Mode aksi, saklar AUTO, dan pengaman tidak berubah."
        try {
            MaterialAlertDialogBuilder(this)
                .setTitle("Reset ke Default?")
                .setMessage(message)
                .setPositiveButton("Reset") { _, _ -> resetDefaultsNow() }
                .setNegativeButton("Batal", null)
                .show()
        } catch (_: Throwable) {
            resetDefaultsNow()
        }
    }

    private fun resetDefaultsNow() {
        OrderRulesStorage.resetGestureDefaults(this)
        loadSavedRulesToUi()
        toast("Posisi & waktu gestur dikembalikan ke default")
        refreshStatuses()
    }

    // ---------------------------------------------------------------------------------------------
    // Kalibrasi
    // ---------------------------------------------------------------------------------------------

    private fun startCalibrationFlow() {
        if (!Settings.canDrawOverlays(this)) {
            pendingCalibration = true
            toast(
                "Izinkan \"Tampilkan di atas aplikasi lain\" untuk Asisten Order ID, lalu kembali ke aplikasi ini.",
                long = true
            )
            openOverlayPermissionSettings()
            return
        }
        launchCalibration()
    }

    /** Overlay kalibrasi dibuka lewat FloatingWidgetService, lalu Lalamove dibuka di bawahnya. */
    private fun launchCalibration() {
        if (!FloatingWidgetService.startCalibration(this)) return
        if (lalamoveInstalled) {
            LalamoveLauncher.open(this)
        } else {
            toast(
                "Lalamove Driver belum terpasang — overlay kalibrasi tampil di atas layar saat ini.",
                long = true
            )
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Floating overlay
    // ---------------------------------------------------------------------------------------------

    private fun beginEnableOverlay() {
        if (!Settings.canDrawOverlays(this)) {
            pendingOverlayEnable = true
            OrderRulesStorage.setOverlayEnabledNow(this, false)
            setCheckedSilently(binding.switchFloatingOverlay, false)
            toast(
                "Izinkan \"Tampilkan di atas aplikasi lain\" untuk Asisten Order ID, lalu kembali ke aplikasi ini.",
                long = true
            )
            openOverlayPermissionSettings()
            return
        }

        // Android 13+: minta izin notifikasi dulu (notifikasi layanan latar depan).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            setCheckedSilently(binding.switchFloatingOverlay, true)
            try {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } catch (_: Throwable) {
                startOverlayService()
            }
            return
        }

        startOverlayService()
    }

    private fun startOverlayService() {
        if (!Settings.canDrawOverlays(this)) {
            OrderRulesStorage.setOverlayEnabledNow(this, false)
            setCheckedSilently(binding.switchFloatingOverlay, false)
            refreshStatuses()
            return
        }
        OrderRulesStorage.setOverlayEnabledNow(this, true)
        // start() tidak pernah melempar; bila gagal ia sudah menampilkan Toast & mematikan saklar di storage.
        val started = FloatingWidgetService.start(this)
        setCheckedSilently(binding.switchFloatingOverlay, started)
        refreshStatuses()
    }

    private fun disableOverlay() {
        pendingOverlayEnable = false
        OrderRulesStorage.setOverlayEnabledNow(this, false)
        FloatingWidgetService.stop(this)
        refreshStatuses()
    }

    /** Menyalakan ulang overlay yang tersimpan aktif — dengan aman (tanpa crash loop). */
    private fun autoRestoreOverlay() {
        if (!OrderRulesStorage.isOverlayEnabled(this) || FloatingWidgetService.isOverlayRunning) return
        if (!Settings.canDrawOverlays(this)) {
            OrderRulesStorage.setOverlayEnabledNow(this, false)
            setCheckedSilently(binding.switchFloatingOverlay, false)
            toast("Izin overlay dicabut, Floating Widget dimatikan otomatis.", long = true)
            return
        }
        val started = FloatingWidgetService.start(this)
        if (!started) {
            setCheckedSilently(binding.switchFloatingOverlay, false)
        }
    }

    private fun openOverlayPermissionSettings() {
        try {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
        } catch (_: Throwable) {
            openAppDetailsSettings()
        }
    }

    private fun openAppDetailsSettings() {
        try {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
            )
        } catch (_: Throwable) {
            toast("Tidak bisa membuka pengaturan aplikasi di perangkat ini.")
        }
    }

    private fun openAccessibilitySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (_: Throwable) {
            toast("Tidak bisa membuka Pengaturan Aksesibilitas di perangkat ini.")
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Shizuku (opsional)
    // ---------------------------------------------------------------------------------------------

    private fun onShizukuButtonClicked() {
        when (ShizukuBridge.currentState()) {
            ShizukuBridge.State.UNAVAILABLE -> {
                toast(
                    "Shizuku opsional. Bila ingin dipakai: buka aplikasi Shizuku lalu tekan Start (Wireless debugging / root).",
                    long = true
                )
                openShizukuApp()
            }
            ShizukuBridge.State.NO_PERMISSION -> {
                if (ShizukuBridge.isPermissionPermanentlyDenied()) {
                    toast(
                        "Izin Shizuku ditolak permanen. Buka aplikasi Shizuku → aplikasi terotorisasi → izinkan Asisten Order ID.",
                        long = true
                    )
                    openShizukuApp()
                } else {
                    userRequestedShizukuConnect = true
                    ShizukuBridge.requestPermission(shizukuPermissionRequestCode)
                }
            }
            ShizukuBridge.State.CONNECTED -> {
                userRequestedShizukuConnect = true
                toast("Mengecek ulang koneksi ${ShizukuBridge.shell?.modeName ?: "Shizuku"}…")
                ShizukuBridge.verifyAsync(applicationContext)
            }
            ShizukuBridge.State.BINDING -> {
                toast("Sedang menghubungkan Shizuku Shell, tunggu beberapa detik…")
            }
            ShizukuBridge.State.IDLE, ShizukuBridge.State.FAILED -> {
                userRequestedShizukuConnect = true
                toast("Menghubungkan Shizuku Shell (UserService → Direct Shell)…")
                ShizukuBridge.reconnect(applicationContext)
            }
        }
        refreshStatuses()
    }

    private fun onShizukuPermissionResult(granted: Boolean) {
        if (isFinishing || isDestroyed) return
        if (granted) {
            userRequestedShizukuConnect = true
            toast("Izin Shizuku diberikan. Menghubungkan shell…")
            ShizukuBridge.reconnect(applicationContext)
        } else {
            userRequestedShizukuConnect = false
            toast("Izin Shizuku ditolak. Tidak masalah — gestur tetap jalan lewat Aksesibilitas.")
        }
        refreshStatuses()
    }

    private fun onShizukuStateChanged(state: ShizukuBridge.State, message: String) {
        if (isFinishing || isDestroyed) return
        refreshStatuses()
        if (!userRequestedShizukuConnect) return
        when (state) {
            ShizukuBridge.State.CONNECTED -> {
                userRequestedShizukuConnect = false
                toast("Shizuku TERHUBUNG ✓ — ${shizukuModeLabel()} (${ShizukuBridge.describeShellUid()})")
            }
            ShizukuBridge.State.FAILED -> {
                userRequestedShizukuConnect = false
                toast(message, long = true)
            }
            else -> Unit
        }
    }

    private fun shizukuModeLabel(): String = when (ShizukuBridge.mode) {
        ShizukuBridge.Mode.USER_SERVICE -> "UserService IPC"
        ShizukuBridge.Mode.DIRECT_SHELL -> "Direct Shell Android 15"
        ShizukuBridge.Mode.NONE -> "Shizuku"
    }

    private fun openShizukuApp() {
        try {
            val intent = packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
            } else {
                toast("Aplikasi Shizuku belum terpasang (opsional, tidak wajib).")
            }
        } catch (_: Throwable) {
            toast("Tidak bisa membuka aplikasi Shizuku.")
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Sinkronisasi & status
    // ---------------------------------------------------------------------------------------------

    private fun syncSwitchesFromStorage() {
        val rules = OrderRulesStorage.load(this)
        if (!pendingOverlayEnable) {
            setCheckedSilently(binding.switchFloatingOverlay, rules.floatingOverlayEnabled)
        }
        setCheckedSilently(binding.switchEnableService, rules.enabled)
        setCheckedSilently(binding.switchStopAfterAction, rules.stopAfterAction)
    }

    private fun refreshStatuses() {
        val rules = OrderRulesStorage.load(this)

        // Aksesibilitas (wajib)
        val accActive = LalamoveAccessibilityService.isServiceRunning
        binding.textAccessibilityStatus.text = if (accActive) {
            "Aksesibilitas: AKTIF"
        } else {
            "Aksesibilitas: NONAKTIF (wajib, ketuk tombol di bawah)"
        }
        binding.dotAccessibility.status = if (accActive) PulseDotView.Status.ACTIVE else PulseDotView.Status.WARNING

        // Floating overlay (wajib untuk pill & kalibrasi)
        val overlayPermission = Settings.canDrawOverlays(this)
        val overlayError = FloatingWidgetService.lastError
        binding.textOverlayStatus.text = when {
            !overlayPermission -> "Floating Overlay: PERLU IZIN OVERLAY"
            FloatingWidgetService.isOverlayRunning -> "Floating Overlay: AKTIF DI LAYAR"
            overlayError != null && !rules.floatingOverlayEnabled -> "Floating Overlay: GAGAL — $overlayError"
            else -> "Floating Overlay: SIAP (aktifkan saklar di bawah)"
        }
        binding.dotOverlay.status = when {
            FloatingWidgetService.isOverlayRunning -> PulseDotView.Status.ACTIVE
            overlayError != null && !rules.floatingOverlayEnabled -> PulseDotView.Status.ERROR
            !overlayPermission -> PulseDotView.Status.WARNING
            else -> PulseDotView.Status.INACTIVE
        }

        // Shizuku (opsional)
        val shizukuState = ShizukuBridge.currentState()
        binding.textShizukuStatus.text = when (shizukuState) {
            ShizukuBridge.State.UNAVAILABLE -> "Shizuku (opsional): TIDAK DIPAKAI"
            ShizukuBridge.State.NO_PERMISSION -> "Shizuku (opsional): PERLU IZIN"
            ShizukuBridge.State.IDLE -> "Shizuku (opsional): DIIZINKAN (siap dihubungkan)"
            ShizukuBridge.State.BINDING -> "Shizuku (opsional): MENGHUBUNGKAN…"
            ShizukuBridge.State.CONNECTED -> "Shizuku (opsional): TERHUBUNG (${shizukuModeLabel()})"
            ShizukuBridge.State.FAILED -> "Shizuku (opsional): GAGAL TERHUBUNG"
        }
        binding.textShizukuDetail.text = when (shizukuState) {
            ShizukuBridge.State.UNAVAILABLE ->
                "Tidak wajib. Gestur berjalan lewat Aksesibilitas; Shizuku hanya cadangan bila dispatchGesture ditolak sistem."
            ShizukuBridge.State.NO_PERMISSION ->
                "${ShizukuBridge.serverInfo()} • izin belum diberikan (opsional)."
            ShizukuBridge.State.CONNECTED ->
                "Cadangan gestur siap • ${ShizukuBridge.statusMessage} • ${ShizukuBridge.serverInfo()}"
            else -> ShizukuBridge.statusMessage
        }
        binding.textShizukuDetail.setTextColor(
            ContextCompat.getColor(
                this,
                when (shizukuState) {
                    ShizukuBridge.State.FAILED -> R.color.status_error
                    ShizukuBridge.State.BINDING -> R.color.status_warn
                    else -> R.color.text_secondary
                }
            )
        )
        binding.dotShizuku.status = when (shizukuState) {
            ShizukuBridge.State.CONNECTED -> PulseDotView.Status.ACTIVE
            ShizukuBridge.State.BINDING -> PulseDotView.Status.WARNING
            ShizukuBridge.State.FAILED -> PulseDotView.Status.ERROR
            else -> PulseDotView.Status.INACTIVE
        }
        binding.btnRequestShizuku.text = when (shizukuState) {
            ShizukuBridge.State.UNAVAILABLE -> "Buka Aplikasi Shizuku (Opsional)"
            ShizukuBridge.State.NO_PERMISSION -> "Minta Izin Shizuku (Opsional)"
            ShizukuBridge.State.IDLE -> "Hubungkan Shizuku (Opsional)"
            ShizukuBridge.State.BINDING -> "Menghubungkan…"
            ShizukuBridge.State.CONNECTED -> "Cek Ulang Koneksi Shizuku"
            ShizukuBridge.State.FAILED -> "Coba Hubungkan Ulang Shizuku"
        }

        // Badge otomasi
        when {
            rules.enabled && accActive -> {
                binding.automationBadgeText.text = "OTOMASI AKTIF • ${rules.actionMode.shortLabel}"
                binding.automationBadgeDot.status = PulseDotView.Status.ACTIVE
                binding.automationBadge.setBackgroundResource(R.drawable.bg_badge_active)
            }
            rules.enabled -> {
                binding.automationBadgeText.text = "OTOMASI MENUNGGU AKSESIBILITAS"
                binding.automationBadgeDot.status = PulseDotView.Status.WARNING
                binding.automationBadge.setBackgroundResource(R.drawable.bg_badge_warning)
            }
            else -> {
                binding.automationBadgeText.text = "OTOMASI NONAKTIF • ${rules.actionMode.shortLabel}"
                binding.automationBadgeDot.status = PulseDotView.Status.INACTIVE
                binding.automationBadge.setBackgroundResource(R.drawable.bg_badge_idle)
            }
        }

        // Lalamove Driver
        binding.textLalamoveInstallStatus.text = if (lalamoveInstalled) {
            "Lalamove Driver terpasang ✓ — ketuk untuk langsung membuka"
        } else {
            "Lalamove Driver (${LalamoveLauncher.PACKAGE}) belum terdeteksi"
        }
        binding.textLalamoveInstallStatus.setTextColor(
            ContextCompat.getColor(this, if (lalamoveInstalled) R.color.text_secondary else R.color.status_warn)
        )

        // Aksi terakhir
        binding.textLastActionSummary.text = OrderRulesStorage.getLastActionSummary(this)
        refreshMonitor()
    }

    /** Pemantau tanpa teks (diperbarui tiap detik saat layar ini terlihat). */
    private fun refreshMonitor() {
        binding.textTriggerMonitor.text = if (LalamoveAccessibilityService.isServiceRunning) {
            "Status: ${LalamoveAccessibilityService.automationStatus}\n" +
                "Pemicu: ${LalamoveAccessibilityService.lastTriggerLabel}\n" +
                "Event: ${LalamoveAccessibilityService.lastEventLabel}"
        } else {
            "Layanan Aksesibilitas belum aktif — pemantau tidak berjalan."
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Utilitas
    // ---------------------------------------------------------------------------------------------

    private inline fun withSuppressedCallbacks(block: () -> Unit) {
        val previous = suppressUiCallbacks
        suppressUiCallbacks = true
        try {
            block()
        } finally {
            suppressUiCallbacks = previous
        }
    }

    private fun setCheckedSilently(view: CompoundButton, checked: Boolean) {
        if (view.isChecked == checked) return
        withSuppressedCallbacks { view.isChecked = checked }
    }

    private fun toast(message: String, long: Boolean = false) {
        Toast.makeText(this, message, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
    }
}
