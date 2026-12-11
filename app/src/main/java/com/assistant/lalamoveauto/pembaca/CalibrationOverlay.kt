package com.assistant.lalamoveauto.pembaca

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Overlay kalibrasi layar penuh (TYPE_APPLICATION_OVERLAY), dikelola oleh [FloatingWidgetService].
 *
 * Isi overlay:
 * - garis horizontal terang + pegangan seret naik/turun untuk `swipeY`, dengan penanda MULAI/AKHIR yang bisa
 *   digeser kiri/kanan (`swipeStartX` / `swipeEndX`);
 * - lingkaran target yang bebas diseret untuk `tapX, tapY` (kartu order teratas);
 * - panel ringkas: koordinat real-time + tombol "Tes Geser", "Simpan Posisi", "Batal".
 *
 * Semua koordinat disimpan dalam piksel LAYAR (sama dengan koordinat dispatchGesture). Selama overlay tampil,
 * [isShowing] = true sehingga otomasi di LalamoveAccessibilityService dijeda. Saat "Tes Geser", overlay dilepas
 * sementara agar gestur mengenai aplikasi di bawahnya, lalu dipasang kembali.
 *
 * Semua langkah dibungkus try-catch: kegagalan tidak pernah membuat aplikasi crash.
 */
class CalibrationOverlay(
    private val context: Context,
    private val windowManager: WindowManager,
    private val listener: Listener
) {

    fun interface Listener {
        /** Dipanggil di main thread setelah overlay ditutup ([saved] = posisi disimpan). */
        fun onCalibrationClosed(saved: Boolean)
    }

    private enum class Target { NONE, TAP, START, END, LINE }

    companion object {
        private const val TAG = "CalibrationOverlay"
        private const val TEST_DETACH_DELAY_MS = 180L
        private const val TEST_REATTACH_DELAY_MS = 450L

        /** True selama overlay kalibrasi terbuka (termasuk saat dilepas sementara untuk Tes Geser). */
        @Volatile
        var isShowing: Boolean = false
            private set
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val themedContext = ContextThemeWrapper(context, R.style.Theme_AsistenOrderID_Overlay)
    private val density = context.resources.displayMetrics.density

    private var root: FrameLayout? = null
    private var canvasView: CalibrationCanvasView? = null
    private var panel: View? = null
    private var txtCoords: TextView? = null
    private var txtStatus: TextView? = null
    private var btnTest: TextView? = null
    private var windowParams: WindowManager.LayoutParams? = null

    private var attached = false
    private var dismissed = false
    private var testing = false
    private var screenWidth = GestureDefaults.REFERENCE_WIDTH
    private var screenHeight = GestureDefaults.REFERENCE_HEIGHT
    private var swipeDurationMs = GestureDefaults.SWIPE_DURATION_MS
    private var points: GesturePoints = GestureDefaults.REFERENCE_POINTS

    /** Posisi jendela overlay di layar (biasanya 0,0) untuk memetakan koordinat view ↔ layar. */
    private var windowOffsetX = 0
    private var windowOffsetY = 0

    // ---------------------------------------------------------------------------------------------
    // API
    // ---------------------------------------------------------------------------------------------

    /** Menampilkan overlay. @return null bila berhasil, atau pesan kesalahan (tidak pernah melempar). */
    fun show(): String? {
        if (dismissed) return "Overlay kalibrasi sudah ditutup."
        if (attached) return null
        return try {
            val screen = GestureExecutor.screenSize(context)
            screenWidth = screen.x
            screenHeight = screen.y
            val rules = OrderRulesStorage.load(context)
            points = GestureDefaults.clampPoints(rules.points, screenWidth, screenHeight)
            swipeDurationMs = rules.swipeDurationMs

            val container = FrameLayout(themedContext)
            val canvas = CalibrationCanvasView(themedContext)
            container.addView(
                canvas,
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
            )
            val panelView = LayoutInflater.from(themedContext)
                .inflate(R.layout.layout_calibration_panel, container, false)
            container.addView(panelView)

            val coords = panelView.findViewById<TextView>(R.id.txtCalibCoords)
            val status = panelView.findViewById<TextView>(R.id.txtCalibStatus)
            val screenChip = panelView.findViewById<TextView>(R.id.txtCalibScreen)
            val test = panelView.findViewById<TextView>(R.id.btnCalibTestSwipe)
            val save = panelView.findViewById<TextView>(R.id.btnCalibSave)
            val cancel = panelView.findViewById<TextView>(R.id.btnCalibCancel)

            screenChip.text = "${screenWidth}×${screenHeight}"
            test.setOnClickListener { runTestSwipe() }
            save.setOnClickListener { saveAndClose() }
            cancel.setOnClickListener { dismiss(saved = false) }

            root = container
            canvasView = canvas
            panel = panelView
            txtCoords = coords
            txtStatus = status
            btnTest = test

            val params = buildWindowParams()
            windowParams = params
            windowManager.addView(container, params)
            attached = true
            isShowing = true

            updateCoordsText()
            panelView.post { repositionPanel() }
            null
        } catch (t: Throwable) {
            Log.e(TAG, "Gagal menampilkan overlay kalibrasi", t)
            detachWindow()
            clearViews()
            isShowing = false
            "Gagal membuka kalibrasi (${t.javaClass.simpleName}): ${t.message?.take(140) ?: "-"}"
        }
    }

    /** Menutup overlay (aman dipanggil berkali-kali). */
    fun dismiss(saved: Boolean) {
        if (dismissed) return
        dismissed = true
        mainHandler.removeCallbacksAndMessages(null)
        detachWindow()
        clearViews()
        isShowing = false
        try {
            listener.onCalibrationClosed(saved)
        } catch (t: Throwable) {
            Log.w(TAG, "Listener kalibrasi gagal", t)
        }
    }

    val isDismissed: Boolean
        get() = dismissed

    // ---------------------------------------------------------------------------------------------
    // Jendela overlay
    // ---------------------------------------------------------------------------------------------

    private fun buildWindowParams(): WindowManager.LayoutParams {
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        params.gravity = Gravity.TOP or Gravity.START
        params.x = 0
        params.y = 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Tutupi seluruh layar (termasuk area status bar & navigasi) agar koordinat = koordinat layar.
            params.fitInsetsTypes = 0
            params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        return params
    }

    /** @return null bila berhasil dipasang, atau pesan kesalahan. */
    private fun attachWindow(): String? {
        if (attached) return null
        val container = root ?: return "Tampilan kalibrasi tidak tersedia."
        val params = windowParams ?: buildWindowParams().also { windowParams = it }
        return try {
            windowManager.addView(container, params)
            attached = true
            null
        } catch (t: Throwable) {
            Log.e(TAG, "Gagal memasang ulang overlay kalibrasi", t)
            "Gagal memasang ulang overlay kalibrasi (${t.javaClass.simpleName})"
        }
    }

    private fun detachWindow() {
        val container = root
        if (!attached || container == null) {
            attached = false
            return
        }
        try {
            windowManager.removeViewImmediate(container)
        } catch (_: Throwable) {
            try {
                windowManager.removeView(container)
            } catch (_: Throwable) {
            }
        }
        attached = false
    }

    private fun clearViews() {
        root = null
        canvasView = null
        panel = null
        txtCoords = null
        txtStatus = null
        btnTest = null
    }

    // ---------------------------------------------------------------------------------------------
    // Tombol panel
    // ---------------------------------------------------------------------------------------------

    private fun runTestSwipe() {
        if (testing || dismissed) return
        testing = true
        btnTest?.alpha = 0.45f
        setStatus("Menjalankan tes geser…", R.color.accent_cyan)
        val target = points
        val duration = swipeDurationMs

        // Lepas overlay dulu agar gestur mengenai aplikasi di bawahnya (Lalamove), bukan overlay ini.
        detachWindow()
        mainHandler.postDelayed({
            if (dismissed) {
                testing = false
            } else {
                LalamoveAccessibilityService.requestSwipe(
                    context,
                    target.swipeStartX,
                    target.swipeEndX,
                    target.swipeY,
                    duration,
                    "Tes geser kalibrasi"
                ) { outcome ->
                    mainHandler.postDelayed({ finishTestSwipe(outcome) }, TEST_REATTACH_DELAY_MS)
                }
            }
        }, TEST_DETACH_DELAY_MS)
    }

    private fun finishTestSwipe(outcome: LalamoveAccessibilityService.GestureOutcome) {
        testing = false
        if (dismissed) return
        val error = attachWindow()
        if (error != null) {
            toast(error)
            dismiss(saved = false)
            return
        }
        btnTest?.alpha = 1f
        if (outcome.success) {
            setStatus("✓ ${outcome.message}", R.color.status_active)
        } else {
            setStatus("✗ ${outcome.message}", R.color.status_error)
        }
        canvasView?.invalidate()
        panel?.post { repositionPanel() }
    }

    private fun saveAndClose() {
        if (testing) return
        val target = points
        try {
            OrderRulesStorage.saveCalibration(context, target)
            toast(
                "Posisi tersimpan • klik (${target.tapX}, ${target.tapY}) • geser " +
                    "${target.swipeStartX}→${target.swipeEndX} @ y ${target.swipeY}"
            )
        } catch (t: Throwable) {
            Log.e(TAG, "Gagal menyimpan kalibrasi", t)
            toast("Gagal menyimpan posisi (${t.javaClass.simpleName})")
        }
        dismiss(saved = true)
    }

    // ---------------------------------------------------------------------------------------------
    // Teks & tata letak panel
    // ---------------------------------------------------------------------------------------------

    private fun onPointsChanged(dragFinished: Boolean) {
        updateCoordsText()
        if (dragFinished) repositionPanel()
    }

    private fun updateCoordsText() {
        val p = points
        txtCoords?.text = "● Klik kartu   X ${p.tapX} · Y ${p.tapY}\n" +
            "━ Geser   X ${p.swipeStartX} → ${p.swipeEndX} · Y ${p.swipeY}  (${p.swipeSpan} px)"
    }

    private fun setStatus(text: String, colorRes: Int) {
        val view = txtStatus ?: return
        view.text = text
        try {
            view.setTextColor(ContextCompat.getColor(context, colorRes))
        } catch (_: Throwable) {
        }
    }

    /** Letakkan panel di posisi vertikal yang tidak menutupi target klik maupun garis geser. */
    private fun repositionPanel() {
        val panelView = panel ?: return
        val canvas = canvasView ?: return
        val viewHeight = canvas.height.toFloat()
        val panelHeight = panelView.height.toFloat()
        if (viewHeight <= 0f || panelHeight <= 0f) return

        val tapY = (points.tapY - windowOffsetY).toFloat()
        val lineY = (points.swipeY - windowOffsetY).toFloat()
        val tapTop = tapY - 80f * density
        val tapBottom = tapY + 56f * density
        val lineTop = lineY - 64f * density
        val lineBottom = lineY + 44f * density

        val minTop = 28f * density
        val maxTop = (viewHeight - panelHeight - 16f * density).coerceAtLeast(minTop)
        val candidates = floatArrayOf(
            viewHeight * 0.36f,
            viewHeight * 0.50f,
            viewHeight * 0.22f,
            viewHeight * 0.64f,
            minTop,
            maxTop
        )
        var chosen = viewHeight * 0.40f
        for (candidate in candidates) {
            val top = candidate.coerceIn(minTop, maxTop)
            val bottom = top + panelHeight
            val hitsTap = overlaps(top, bottom, tapTop, tapBottom)
            val hitsLine = overlaps(top, bottom, lineTop, lineBottom)
            if (!hitsTap && !hitsLine) {
                chosen = top
                break
            }
        }
        panelView.translationY = chosen.coerceIn(minTop, maxTop)
    }

    private fun overlaps(aTop: Float, aBottom: Float, bTop: Float, bBottom: Float): Boolean =
        aTop < bBottom && bTop < aBottom

    private fun toast(message: String) {
        try {
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        } catch (_: Throwable) {
        }
    }

    private fun sp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, context.resources.displayMetrics)

    // ---------------------------------------------------------------------------------------------
    // Kanvas target (digambar manual, tanpa atribut tema)
    // ---------------------------------------------------------------------------------------------

    private inner class CalibrationCanvasView(viewContext: Context) : View(viewContext) {

        private val scrimColor = Color.argb(92, 2, 6, 23)
        private val cyan = Color.rgb(0x00, 0xE5, 0xFF)
        private val orange = Color.rgb(0xF9, 0x73, 0x16)

        private val guidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.5f * density
            color = Color.argb(150, 0x00, 0xE5, 0xFF)
            pathEffect = DashPathEffect(floatArrayOf(10f * density, 8f * density), 0f)
        }
        private val lineGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 16f * density
            strokeCap = Paint.Cap.ROUND
            color = Color.argb(70, 0x00, 0xE5, 0xFF)
        }
        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 5f * density
            strokeCap = Paint.Cap.ROUND
            color = cyan
        }
        private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.WHITE
        }
        private val startPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = orange
        }
        private val endPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = cyan
        }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.5f * density
            color = Color.WHITE
        }
        private val handleFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(240, 0x13, 0x1A, 0x2A)
        }
        private val handleStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f * density
            color = cyan
        }
        private val chevronPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.5f * density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = Color.WHITE
        }
        private val tapGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(64, 0xF9, 0x73, 0x16)
        }
        private val tapRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f * density
            color = orange
        }
        private val tapCrossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.5f * density
            color = Color.WHITE
        }
        private val tapDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.WHITE
        }
        private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = sp(11.5f)
            typeface = Typeface.DEFAULT_BOLD
        }
        private val labelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(215, 0x0B, 0x0F, 0x19)
        }

        private val markerRadius = 13f * density
        private val tapRadius = 28f * density
        private val hitRadius = 40f * density
        private val handleWidth = 40f * density
        private val handleHeight = 58f * density
        private val handleCorner = 14f * density
        private val lineHitSlop = 26f * density

        private val handleRect = RectF()
        private val labelRect = RectF()
        private val arrowPath = Path()
        private val chevronPath = Path()
        private val location = IntArray(2)

        private var dragTarget = Target.NONE
        private var grabOffsetX = 0f
        private var grabOffsetY = 0f

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            post {
                refreshOffset()
                invalidate()
                repositionPanel()
            }
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            refreshOffset()
        }

        private fun refreshOffset() {
            try {
                getLocationOnScreen(location)
                windowOffsetX = location[0]
                windowOffsetY = location[1]
            } catch (_: Throwable) {
                windowOffsetX = 0
                windowOffsetY = 0
            }
        }

        private fun viewX(screenX: Int): Float = (screenX - windowOffsetX).toFloat()
        private fun viewY(screenY: Int): Float = (screenY - windowOffsetY).toFloat()

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawColor(scrimColor)
            val p = points
            val lineY = viewY(p.swipeY)
            val startX = viewX(p.swipeStartX)
            val endX = viewX(p.swipeEndX)

            // Garis bantu putus-putus selebar layar + segmen geser terang.
            canvas.drawLine(0f, lineY, width.toFloat(), lineY, guidePaint)
            canvas.drawLine(startX, lineY, endX, lineY, lineGlowPaint)
            canvas.drawLine(startX, lineY, endX, lineY, linePaint)

            // Panah arah geser (kiri → kanan) di dekat ujung.
            if (endX - startX > markerRadius * 6f) {
                val tipX = endX - markerRadius - 6f * density
                arrowPath.reset()
                arrowPath.moveTo(tipX, lineY)
                arrowPath.lineTo(tipX - 12f * density, lineY - 8f * density)
                arrowPath.lineTo(tipX - 12f * density, lineY + 8f * density)
                arrowPath.close()
                canvas.drawPath(arrowPath, arrowPaint)
            }

            // Penanda MULAI & AKHIR.
            canvas.drawCircle(startX, lineY, markerRadius, startPaint)
            canvas.drawCircle(startX, lineY, markerRadius, ringPaint)
            canvas.drawCircle(endX, lineY, markerRadius, endPaint)
            canvas.drawCircle(endX, lineY, markerRadius, ringPaint)
            drawLabel(canvas, "MULAI", startX, lineY - markerRadius - 16f * density)
            drawLabel(canvas, "AKHIR", endX, lineY - markerRadius - 16f * density)

            // Pegangan naik/turun di tengah garis.
            val midX = (startX + endX) / 2f
            handleRect.set(midX - handleWidth / 2f, lineY - handleHeight / 2f, midX + handleWidth / 2f, lineY + handleHeight / 2f)
            canvas.drawRoundRect(handleRect, handleCorner, handleCorner, handleFillPaint)
            canvas.drawRoundRect(handleRect, handleCorner, handleCorner, handleStrokePaint)
            val chevronHalf = 7f * density
            chevronPath.reset()
            chevronPath.moveTo(midX - chevronHalf, lineY - 8f * density)
            chevronPath.lineTo(midX, lineY - 8f * density - chevronHalf)
            chevronPath.lineTo(midX + chevronHalf, lineY - 8f * density)
            chevronPath.moveTo(midX - chevronHalf, lineY + 8f * density)
            chevronPath.lineTo(midX, lineY + 8f * density + chevronHalf)
            chevronPath.lineTo(midX + chevronHalf, lineY + 8f * density)
            canvas.drawPath(chevronPath, chevronPaint)
            drawLabel(canvas, "GESER ORDER  Y ${p.swipeY}", midX, lineY + handleHeight / 2f + 16f * density)

            // Target klik kartu teratas.
            val tapX = viewX(p.tapX)
            val tapY = viewY(p.tapY)
            canvas.drawCircle(tapX, tapY, tapRadius, tapGlowPaint)
            canvas.drawCircle(tapX, tapY, tapRadius, tapRingPaint)
            val gap = 6f * density
            val reach = tapRadius + 10f * density
            canvas.drawLine(tapX - reach, tapY, tapX - gap, tapY, tapCrossPaint)
            canvas.drawLine(tapX + gap, tapY, tapX + reach, tapY, tapCrossPaint)
            canvas.drawLine(tapX, tapY - reach, tapX, tapY - gap, tapCrossPaint)
            canvas.drawLine(tapX, tapY + gap, tapX, tapY + reach, tapCrossPaint)
            canvas.drawCircle(tapX, tapY, 4f * density, tapDotPaint)
            drawLabel(canvas, "KLIK KARTU", tapX, tapY - tapRadius - 20f * density)
        }

        private fun drawLabel(canvas: Canvas, text: String, centerX: Float, centerY: Float) {
            val textWidth = labelPaint.measureText(text)
            val padH = 7f * density
            val padV = 4f * density
            val halfHeight = (labelPaint.descent() - labelPaint.ascent()) / 2f + padV
            var left = centerX - textWidth / 2f - padH
            var right = centerX + textWidth / 2f + padH
            if (left < 4f * density) {
                right += 4f * density - left
                left = 4f * density
            }
            val maxRight = width - 4f * density
            if (right > maxRight) {
                left -= right - maxRight
                right = maxRight
            }
            val top = (centerY - halfHeight).coerceAtLeast(4f * density)
            labelRect.set(left, top, right, top + halfHeight * 2f)
            canvas.drawRoundRect(labelRect, 8f * density, 8f * density, labelBgPaint)
            val baseline = labelRect.centerY() - (labelPaint.ascent() + labelPaint.descent()) / 2f
            canvas.drawText(text, labelRect.centerX() - textWidth / 2f, baseline, labelPaint)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (testing) return true
            val x = event.x
            val y = event.y
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragTarget = hitTest(x, y)
                    if (dragTarget != Target.NONE) {
                        grabOffsetX = x - anchorX(dragTarget)
                        grabOffsetY = y - anchorY(dragTarget)
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    }
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (dragTarget != Target.NONE) {
                        moveTarget(dragTarget, x - grabOffsetX, y - grabOffsetY)
                        invalidate()
                        onPointsChanged(dragFinished = false)
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val wasDragging = dragTarget != Target.NONE
                    dragTarget = Target.NONE
                    if (wasDragging) onPointsChanged(dragFinished = true)
                    if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
                    return true
                }
            }
            return true
        }

        override fun performClick(): Boolean {
            super.performClick()
            return true
        }

        private fun hitTest(x: Float, y: Float): Target {
            val p = points
            val lineY = viewY(p.swipeY)
            val startX = viewX(p.swipeStartX)
            val endX = viewX(p.swipeEndX)
            if (hypot(x - viewX(p.tapX), y - viewY(p.tapY)) <= hitRadius) return Target.TAP
            if (hypot(x - startX, y - lineY) <= hitRadius) return Target.START
            if (hypot(x - endX, y - lineY) <= hitRadius) return Target.END
            val slop = 12f * density
            if (x >= handleRect.left - slop && x <= handleRect.right + slop &&
                y >= handleRect.top - slop && y <= handleRect.bottom + slop
            ) {
                return Target.LINE
            }
            if (abs(y - lineY) <= lineHitSlop && x >= startX - hitRadius && x <= endX + hitRadius) return Target.LINE
            return Target.NONE
        }

        private fun anchorX(target: Target): Float = when (target) {
            Target.TAP -> viewX(points.tapX)
            Target.START -> viewX(points.swipeStartX)
            Target.END -> viewX(points.swipeEndX)
            Target.LINE, Target.NONE -> 0f
        }

        private fun anchorY(target: Target): Float = when (target) {
            Target.TAP -> viewY(points.tapY)
            Target.START, Target.END, Target.LINE -> viewY(points.swipeY)
            Target.NONE -> 0f
        }

        private fun moveTarget(target: Target, newViewX: Float, newViewY: Float) {
            val maxX = (screenWidth - 1).coerceAtLeast(1)
            val maxY = (screenHeight - 1).coerceAtLeast(1)
            val screenX = (newViewX + windowOffsetX).roundToInt()
            val screenY = (newViewY + windowOffsetY).roundToInt()
            val p = points
            val minSpan = GestureDefaults.MIN_SWIPE_SPAN_PX
            points = when (target) {
                Target.TAP -> p.copy(tapX = screenX.coerceIn(0, maxX), tapY = screenY.coerceIn(0, maxY))
                Target.START -> p.copy(swipeStartX = screenX.coerceIn(0, (p.swipeEndX - minSpan).coerceAtLeast(0)))
                Target.END -> p.copy(swipeEndX = screenX.coerceIn((p.swipeStartX + minSpan).coerceAtMost(maxX), maxX))
                Target.LINE -> p.copy(swipeY = screenY.coerceIn(0, maxY))
                Target.NONE -> p
            }
        }
    }
}
