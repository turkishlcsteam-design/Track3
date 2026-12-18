package com.example.androidauto

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.view.Surface
import androidx.car.app.CarContext
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import com.example.data.safety.AlertLevel
import java.util.Locale
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Renderuje mapę wektorową na powierzchni ekranu Android Auto:
 * ślad GPS dnia, punkty trasy na dziś, fotoradary/zagrożenia, auto zaparkowane,
 * kierunek jazdy, linię prowadzenia do celu oraz licznik prędkości i dystansu.
 */
class AutoMapSurfaceRenderer(
    private val carContext: CarContext,
    private val bridge: AutoCarDataBridge
) : SurfaceCallback {

    private var surface: Surface? = null
    private var width: Int = 0
    private var height: Int = 0
    private var densityDpi: Int = 160
    private var visibleArea: Rect? = null
    private var stableArea: Rect? = null

    private var zoomLevel: Float = 15.0f
    private var panLatOffset: Double = 0.0
    private var panLonOffset: Double = 0.0
    private var isPanning: Boolean = false

    private val listener: () -> Unit = { redraw() }

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 1.5f }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val guidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        pathEffect = DashPathEffect(floatArrayOf(24f, 14f), 0f)
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val hudTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    override fun onSurfaceAvailable(surfaceContainer: SurfaceContainer) {
        surface = surfaceContainer.surface
        width = surfaceContainer.width
        height = surfaceContainer.height
        densityDpi = surfaceContainer.dpi.coerceAtLeast(120)
        bridge.addChangeListener(listener)
        redraw()
    }

    override fun onVisibleAreaChanged(visibleArea: Rect) {
        this.visibleArea = visibleArea
        redraw()
    }

    override fun onStableAreaChanged(stableArea: Rect) {
        this.stableArea = stableArea
        redraw()
    }

    override fun onSurfaceDestroyed(surfaceContainer: SurfaceContainer) {
        bridge.removeChangeListener(listener)
        surface = null
    }

    override fun onScroll(distanceX: Float, distanceY: Float) {
        val snap = bridge.snapshot.value
        val centerLat = (snap.live.currentLatitude ?: 52.2297) + panLatOffset
        val metersPerPx = metersPerPixel(centerLat, zoomLevel)
        val dxMeters = distanceX * metersPerPx
        val dyMeters = distanceY * metersPerPx
        val cosLat = cos(Math.toRadians(centerLat)).coerceAtLeast(0.2)
        panLonOffset += dxMeters / (111_320.0 * cosLat)
        panLatOffset -= dyMeters / 111_320.0
        isPanning = true
        redraw()
    }

    override fun onScale(focusX: Float, focusY: Float, scaleFactor: Float) {
        if (scaleFactor > 0f) {
            val delta = kotlin.math.ln(scaleFactor.toDouble()) / kotlin.math.ln(2.0)
            zoomLevel = (zoomLevel + delta.toFloat()).coerceIn(11f, 18.5f)
            redraw()
        }
    }

    override fun onFling(velocityX: Float, velocityY: Float) {
        // Krótki bezwładny przesuw po geście
        onScroll(-velocityX * 0.04f, -velocityY * 0.04f)
    }

    fun zoomIn() {
        zoomLevel = (zoomLevel + 0.8f).coerceAtMost(18.5f)
        redraw()
    }

    fun zoomOut() {
        zoomLevel = (zoomLevel - 0.8f).coerceAtLeast(11f)
        redraw()
    }

    fun recenter() {
        panLatOffset = 0.0
        panLonOffset = 0.0
        isPanning = false
        redraw()
    }

    fun setPanMode(enabled: Boolean) {
        isPanning = enabled
        if (!enabled) {
            panLatOffset = 0.0
            panLonOffset = 0.0
        }
        redraw()
    }

    fun redraw() {
        val targetSurface = surface ?: return
        if (!targetSurface.isValid || width <= 0 || height <= 0) return

        val canvas: Canvas = try {
            targetSurface.lockHardwareCanvas()
        } catch (_: Exception) {
            try {
                targetSurface.lockCanvas(null)
            } catch (_: Exception) {
                return
            }
        }

        try {
            drawMap(canvas)
        } finally {
            try {
                targetSurface.unlockCanvasAndPost(canvas)
            } catch (_: Exception) {
            }
        }
    }

    private fun drawMap(canvas: Canvas) {
        val snap = bridge.snapshot.value
        val dark = carContext.isDarkMode
        val scale = (densityDpi / 160f).coerceIn(0.85f, 2.5f)

        val bgColor = if (dark) Color.rgb(18, 20, 24) else Color.rgb(242, 241, 236)
        val gridColor = if (dark) Color.rgb(34, 38, 46) else Color.rgb(220, 217, 209)
        val roadAccent = if (dark) Color.rgb(48, 54, 66) else Color.rgb(205, 201, 192)
        val hudBg = if (dark) Color.argb(220, 24, 24, 26) else Color.argb(230, 255, 255, 255)
        val hudText = if (dark) Color.rgb(244, 243, 239) else Color.rgb(24, 24, 26)
        val mutedText = if (dark) Color.rgb(168, 164, 155) else Color.rgb(110, 108, 102)

        bgPaint.color = bgColor
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)

        val safeRect = visibleArea ?: Rect(0, 0, width, height)
        val centerPxX = (safeRect.left + safeRect.right) / 2f
        val centerPxY = (safeRect.top + safeRect.bottom) / 2f

        val driverLat = snap.live.currentLatitude
            ?: snap.recentPoints.lastOrNull()?.latitude
            ?: snap.navTarget?.latitude
            ?: snap.allStops.firstOrNull { it.groupId == snap.plan.activeGroupId && it.hasPosition }?.latitude
            ?: 52.2297
        val driverLon = snap.live.currentLongitude
            ?: snap.recentPoints.lastOrNull()?.longitude
            ?: snap.navTarget?.longitude
            ?: snap.allStops.firstOrNull { it.groupId == snap.plan.activeGroupId && it.hasPosition }?.longitude
            ?: 21.0122

        val mapCenterLat = driverLat + panLatOffset
        val mapCenterLon = driverLon + panLonOffset
        val mpp = metersPerPixel(mapCenterLat, zoomLevel) / scale
        val cosLat = cos(Math.toRadians(mapCenterLat)).coerceAtLeast(0.2)

        fun toScreen(lat: Double, lon: Double): Pair<Float, Float> {
            val dxMeters = (lon - mapCenterLon) * 111_320.0 * cosLat
            val dyMeters = (lat - mapCenterLat) * 111_320.0
            return (centerPxX + (dxMeters / mpp).toFloat()) to (centerPxY - (dyMeters / mpp).toFloat())
        }

        // Siatka ulic / współrzędnych dla lepszej orientacji ruchu
        gridPaint.color = gridColor
        val stepPx = 72f * scale
        val offsetX = ((mapCenterLon * 111_320.0 * cosLat / mpp) % stepPx).toFloat()
        val offsetY = ((mapCenterLat * 111_320.0 / mpp) % stepPx).toFloat()
        var gx = -offsetX
        while (gx < width) {
            canvas.drawLine(gx, 0f, gx, height.toFloat(), gridPaint)
            gx += stepPx
        }
        var gy = offsetY
        while (gy < height) {
            canvas.drawLine(0f, gy, width.toFloat(), gy, gridPaint)
            gy += stepPx
        }
        gridPaint.color = roadAccent
        canvas.drawLine(centerPxX - stepPx * 4, centerPxY - stepPx * 2, centerPxX + stepPx * 4, centerPxY + stepPx * 2, gridPaint)
        canvas.drawLine(centerPxX - stepPx * 3, centerPxY + stepPx * 3, centerPxX + stepPx * 3, centerPxY - stepPx * 3, gridPaint)

        // Ślad przejechanej trasy
        val points = snap.recentPoints
        if (points.size >= 2) {
            val trackPath = Path()
            points.forEachIndexed { idx, pt ->
                val (sx, sy) = toScreen(pt.latitude, pt.longitude)
                if (idx == 0) trackPath.moveTo(sx, sy) else trackPath.lineTo(sx, sy)
            }
            trackPaint.color = Color.rgb(33, 150, 243)
            trackPaint.strokeWidth = 5f * scale
            canvas.drawPath(trackPath, trackPaint)
        }

        // Linia prowadzenia do aktywnego celu
        val target = snap.navTarget
        if (target != null) {
            val (dx, dy) = toScreen(driverLat, driverLon)
            val (tx, ty) = toScreen(target.latitude, target.longitude)
            guidePaint.color = Color.rgb(242, 92, 30)
            guidePaint.strokeWidth = 4.5f * scale
            canvas.drawLine(dx, dy, tx, ty, guidePaint)

            fillPaint.color = Color.rgb(242, 92, 30)
            canvas.drawCircle(tx, ty, 12f * scale, fillPaint)
            strokePaint.color = Color.WHITE
            strokePaint.strokeWidth = 2.5f * scale
            canvas.drawCircle(tx, ty, 12f * scale, strokePaint)
        }

        // Przystanki aktywnej trasy na dziś
        val activeGroupId = snap.plan.activeGroupId
        if (activeGroupId != null) {
            val visitedIds = snap.todayVisits.map { it.stopId }.toSet()
            val stops = snap.allStops.filter { it.groupId == activeGroupId && it.hasPosition }
            stops.forEachIndexed { index, stop ->
                val (sx, sy) = toScreen(stop.latitude!!, stop.longitude!!)
                if (sx in -60f..(width + 60f) && sy in -60f..(height + 60f)) {
                    val isVisited = stop.id in visitedIds
                    val isTarget = target?.stopId == stop.id
                    fillPaint.color = when {
                        isVisited -> Color.rgb(46, 160, 67)
                        isTarget -> Color.rgb(242, 92, 30)
                        else -> Color.rgb(59, 130, 246)
                    }
                    val radius = (if (isTarget) 15f else 12f) * scale
                    canvas.drawCircle(sx, sy, radius, fillPaint)
                    strokePaint.color = Color.WHITE
                    strokePaint.strokeWidth = 2f * scale
                    canvas.drawCircle(sx, sy, radius, strokePaint)
                    textPaint.color = Color.WHITE
                    textPaint.textSize = 11f * scale
                    val label = if (isVisited) "✓" else "${index + 1}"
                    canvas.drawText(label, sx, sy + (4f * scale), textPaint)
                }
            }
        }

        // Zaparkowane auto
        snap.parkedCar?.let { parked ->
            val (px, py) = toScreen(parked.latitude, parked.longitude)
            if (px in -50f..(width + 50f) && py in -50f..(height + 50f)) {
                fillPaint.color = Color.rgb(99, 102, 241)
                canvas.drawCircle(px, py, 12f * scale, fillPaint)
                strokePaint.color = Color.WHITE
                strokePaint.strokeWidth = 2f * scale
                canvas.drawCircle(px, py, 12f * scale, strokePaint)
                textPaint.color = Color.WHITE
                textPaint.textSize = 11f * scale
                canvas.drawText("P", px, py + 4f * scale, textPaint)
            }
        }

        // Fotoradary i zagrożenia w pobliżu
        snap.allHazards.forEach { hazard ->
            val (hx, hy) = toScreen(hazard.latitude, hazard.longitude)
            if (hx in -40f..(width + 40f) && hy in -40f..(height + 40f)) {
                fillPaint.color = Color.rgb(211, 47, 47)
                canvas.drawCircle(hx, hy, 11f * scale, fillPaint)
                strokePaint.color = Color.WHITE
                strokePaint.strokeWidth = 2f * scale
                canvas.drawCircle(hx, hy, 11f * scale, strokePaint)
                textPaint.color = Color.WHITE
                textPaint.textSize = 9.5f * scale
                canvas.drawText((hazard.speedLimit ?: 50).toString(), hx, hy + 3.5f * scale, textPaint)
            }
        }

        // Pozycja kierowcy (strzałka kierunku)
        val (ux, uy) = toScreen(driverLat, driverLon)
        drawDriverArrow(canvas, ux, uy, snap.live.currentBearing, scale)

        // Kafelek prędkości i statusu dnia w bezpiecznym obszarze widocznym
        drawHud(canvas, safeRect, snap, scale, hudBg, hudText, mutedText)
    }

    private fun drawDriverArrow(canvas: Canvas, cx: Float, cy: Float, bearing: Float, scale: Float) {
        fillPaint.color = Color.argb(55, 242, 92, 30)
        canvas.drawCircle(cx, cy, 22f * scale, fillPaint)

        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(bearing)
        val r = 13f * scale
        val arrow = Path().apply {
            moveTo(0f, -r)
            lineTo(r * 0.72f, r * 0.85f)
            lineTo(0f, r * 0.42f)
            lineTo(-r * 0.72f, r * 0.85f)
            close()
        }
        fillPaint.color = Color.rgb(242, 92, 30)
        canvas.drawPath(arrow, fillPaint)
        strokePaint.color = Color.WHITE
        strokePaint.strokeWidth = 2f * scale
        canvas.drawPath(arrow, strokePaint)
        canvas.restore()
    }

    private fun drawHud(
        canvas: Canvas,
        safeRect: Rect,
        snap: AutoCarSnapshot,
        scale: Float,
        hudBg: Int,
        hudText: Int,
        mutedText: Int
    ) {
        val pad = 12f * scale
        val boxW = 92f * scale
        val boxH = 54f * scale
        // Kafelek prędkości w lewym dolnym rogu bezpiecznego obszaru (nie koliduje z kartą nawigacji u góry)
        val speedRect = RectF(
            safeRect.left + pad,
            safeRect.bottom - pad - boxH,
            safeRect.left + pad + boxW,
            safeRect.bottom - pad
        )
        fillPaint.color = hudBg
        canvas.drawRoundRect(speedRect, 14f * scale, 14f * scale, fillPaint)

        hudTextPaint.color = hudText
        hudTextPaint.textAlign = Paint.Align.CENTER
        hudTextPaint.textSize = 22f * scale
        val speedStr = snap.live.currentSpeedKmh.roundToInt().toString()
        canvas.drawText(speedStr, speedRect.centerX(), speedRect.top + 28f * scale, hudTextPaint)

        hudTextPaint.color = mutedText
        hudTextPaint.textSize = 11f * scale
        canvas.drawText("km/h", speedRect.centerX(), speedRect.bottom - 10f * scale, hudTextPaint)

        // Kafelek statusu śledzenia i dystansu w prawym dolnym rogu bezpiecznego obszaru
        val statusW = 148f * scale
        val statusRect = RectF(
            safeRect.right - pad - statusW,
            safeRect.bottom - pad - boxH,
            safeRect.right - pad,
            safeRect.bottom - pad
        )
        fillPaint.color = hudBg
        canvas.drawRoundRect(statusRect, 14f * scale, 14f * scale, fillPaint)

        val statusColor = when {
            snap.live.isTrackingActive && !snap.live.isPaused -> Color.rgb(46, 160, 67)
            snap.live.isTrackingActive && snap.live.isPaused -> Color.rgb(233, 180, 85)
            else -> mutedText
        }
        val statusText = when {
            snap.live.isTrackingActive && !snap.live.isPaused -> "ŚLEDZENIE"
            snap.live.isTrackingActive && snap.live.isPaused -> "PAUZA"
            else -> "ZATRZYMANE"
        }
        hudTextPaint.color = statusColor
        hudTextPaint.textSize = 10.5f * scale
        canvas.drawText(statusText, statusRect.centerX(), statusRect.top + 19f * scale, hudTextPaint)

        val distKm = snap.live.totalDistanceMeters / 1000.0
        hudTextPaint.color = hudText
        hudTextPaint.textSize = 17f * scale
        canvas.drawText(
            String.format(Locale.getDefault(), "%.1f km", distKm),
            statusRect.centerX(),
            statusRect.bottom - 11f * scale,
            hudTextPaint
        )

        // Alert radarowy na dole na środku, jeśli jesteśmy < 1000 m od fotoradaru
        val alert = snap.activeCameraAlert
        if (alert != null) {
            val bannerW = (safeRect.width() - boxW - statusW - pad * 4).coerceAtLeast(180f * scale)
            if (bannerW >= 160f * scale) {
                val bx = safeRect.left + pad + boxW + pad
                val alertRect = RectF(bx, safeRect.bottom - pad - boxH, bx + bannerW, safeRect.bottom - pad)
                fillPaint.color = when (alert.alertLevel) {
                    AlertLevel.CRITICAL -> Color.rgb(198, 40, 40)
                    AlertLevel.WARNING -> Color.rgb(230, 81, 0)
                    AlertLevel.INFO -> Color.rgb(45, 52, 64)
                }
                canvas.drawRoundRect(alertRect, 14f * scale, 14f * scale, fillPaint)
                hudTextPaint.color = Color.WHITE
                hudTextPaint.textSize = 13f * scale
                canvas.drawText(
                    "RADAR ${alert.speedLimit} km/h · ${alert.distanceMeters.roundToInt()} m",
                    alertRect.centerX(),
                    alertRect.centerY() + 5f * scale,
                    hudTextPaint
                )
            }
        }
    }

    private fun metersPerPixel(lat: Double, zoom: Float): Double {
        return 156543.03392 * cos(Math.toRadians(lat)) / 2.0.pow(zoom.toDouble())
    }
}
