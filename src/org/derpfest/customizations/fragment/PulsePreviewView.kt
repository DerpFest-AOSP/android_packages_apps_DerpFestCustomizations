/*
 * SPDX-FileCopyrightText: DerpFest AOSP
 * SPDX-License-Identifier: Apache-2.0
 */

package org.derpfest.customizations.fragment

import android.content.Context
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.UserHandle
import android.provider.Settings
import android.util.AttributeSet
import android.view.View
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/**
 * Animated stand-in for SystemUI's pulse renderers, fed by a fake beat.
 * Solid, fading and minimal follow those renderers. The other styles are the
 * same shapes SystemUI draws, without the full particle and glyph simulation.
 * Album art is not available here, so that color uses the system accent.
 */
class PulsePreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val accent = context.getColor(android.R.color.system_accent1_100)
    private val handler = Handler(Looper.getMainLooper())
    private val random = Random(7)
    private val hsv = floatArrayOf(0f, 1f, 1f)

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.BUTT
    }
    private val fadePaint = Paint().apply {
        color = Color.argb(200, 255, 255, 255)
        xfermode = PorterDuffXfermode(PorterDuff.Mode.MULTIPLY)
    }
    private val dashEffect = DashPathEffect(floatArrayOf(4f * density, density), 0f)
    private val rect = RectF()
    private val strokeArea = RectF()
    private val path = Path()
    private val fillPath = Path()
    private val radii = floatArrayOf(ROUNDED_RADIUS, ROUNDED_RADIUS, ROUNDED_RADIUS, ROUNDED_RADIUS, 0f, 0f, 0f, 0f)
    private val digits = Array(10) { it.toString() }

    private val observer = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            readSettings()
        }
    }

    private var renderer = RENDERER_SOLID
    private var colorMode = COLOR_LAVALAMP
    private var customColor = Color.WHITE
    private var rounded = false
    private var heightScale = 1f

    private var targets = FloatArray(0)
    private var levels = FloatArray(0)
    private var phases = FloatArray(0)
    private var fadePoints = FloatArray(0)
    private var bitmap: Bitmap? = null
    private var bitmapCanvas: Canvas? = null
    private var glyphs = IntArray(0)

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setBars(DEFAULT_BARS)
        readSettings()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        val resolver = context.contentResolver
        for (key in OBSERVED_KEYS) {
            resolver.registerContentObserver(
                Settings.Secure.getUriFor(key),
                false,
                observer,
                UserHandle.USER_ALL,
            )
        }
        readSettings()
        if (isShown) invalidate()
    }

    override fun onDetachedFromWindow() {
        context.contentResolver.unregisterContentObserver(observer)
        recycleBitmap()
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE && isAttachedToWindow) invalidate()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible) invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val width = width
        val height = height
        if (width <= 0 || height <= 0) return
        step(height)
        val color = pulseColor()
        when (renderer) {
            RENDERER_FADING -> drawFading(canvas, width, height, color)
            RENDERER_NEON -> drawNeon(canvas, width, height, color)
            RENDERER_RETRO -> drawRetro(canvas, width, height)
            RENDERER_MINIMAL -> drawMinimal(canvas, width, height, color)
            RENDERER_SPARKLE -> drawSparkle(canvas, width, height, color)
            RENDERER_MATRIX -> drawMatrix(canvas, width, height, color)
            RENDERER_PARTICLE -> drawParticle(canvas, width, height, color)
            RENDERER_WAVEFORM -> drawWaveform(canvas, width, height, color)
            RENDERER_CENTER -> drawCenter(canvas, width, height, color)
            RENDERER_STACKED -> drawStacked(canvas, width, height, color)
            RENDERER_RING -> drawRing(canvas, width, height, color)
            else -> drawSolid(canvas, width, height, color)
        }
        if (isShown) postInvalidateDelayed(FRAME_MS)
    }

    private fun readSettings() {
        val resolver = context.contentResolver
        val next = Settings.Secure.getStringForUser(
            resolver,
            Settings.Secure.PULSE_RENDERER,
            UserHandle.USER_CURRENT,
        )
        val resolved = if (next != null && SUPPORTED.contains(next)) next else RENDERER_SOLID
        if (resolved != renderer) {
            renderer = resolved
            recycleBitmap()
        }
        colorMode = Settings.Secure.getStringForUser(
            resolver,
            Settings.Secure.PULSE_COLOR,
            UserHandle.USER_CURRENT,
        ) ?: COLOR_LAVALAMP
        customColor = Settings.Secure.getIntForUser(
            resolver,
            Settings.Secure.PULSE_CUSTOM_COLOR,
            Color.WHITE,
            UserHandle.USER_CURRENT,
        )
        rounded = Settings.Secure.getIntForUser(
            resolver,
            Settings.Secure.PULSE_ROUNDED_BARS,
            0,
            UserHandle.USER_CURRENT,
        ) == 1
        val scale = Settings.Secure.getIntForUser(
            resolver,
            Settings.Secure.PULSE_HEIGHT_MULTIPLIER,
            100,
            UserHandle.USER_CURRENT,
        )
        heightScale = scale.coerceIn(25, 200) / 100f
        val bars = Settings.Secure.getIntForUser(
            resolver,
            Settings.Secure.PULSE_BAR_COUNT,
            DEFAULT_BARS,
            UserHandle.USER_CURRENT,
        )
        setBars(bars.coerceIn(8, 64))
        invalidate()
    }

    private fun setBars(bars: Int) {
        if (bars == levels.size) return
        targets = FloatArray(bars)
        levels = FloatArray(bars)
        phases = FloatArray(bars) { random.nextFloat() * 6.283f }
        fadePoints = FloatArray(bars * 4)
        glyphs = IntArray(bars) { random.nextInt(10) }
        recycleBitmap()
    }

    private fun step(height: Int) {
        val now = SystemClock.uptimeMillis()
        var beat = 1f - (now % BEAT_MS) / BEAT_MS.toFloat()
        beat *= beat
        val t = now / 1000f
        val n = targets.size
        for (i in 0 until n) {
            val x = i / max(1, n - 1).toFloat()
            val body = 0.85f - 0.45f * x
            val shimmer = 0.5f + 0.5f * sin(t * (3f + 9f * x) + phases[i])
            val kick = beat * (1f - x) * 0.55f
            val level = min(1f, body * (0.25f + 0.55f * shimmer) + kick + random.nextFloat() * 0.08f)
            targets[i] = min(height.toFloat(), level * heightScale * height)
        }
    }

    private fun pulseColor(): Int {
        val alpha = (0.88f * 255).toInt()
        return when (colorMode) {
            COLOR_LAVALAMP -> {
                hsv[0] = ((System.currentTimeMillis() / 50) % 360).toFloat()
                Color.HSVToColor(alpha, hsv)
            }
            COLOR_CUSTOM -> (alpha shl 24) or (customColor and 0x00FFFFFF)
            COLOR_ACCENT, COLOR_ALBUM -> (alpha shl 24) or (accent and 0x00FFFFFF)
            else -> (alpha shl 24) or Color.WHITE
        }
    }

    private fun smooth(i: Int, smoothing: Float, maxHeight: Float): Float {
        val next = (levels[i] + smoothing * (targets[i] - levels[i])).coerceIn(2f, maxHeight)
        levels[i] = next
        return next
    }

    private fun drawSolid(canvas: Canvas, width: Int, height: Int, color: Int) {
        val n = levels.size
        if (n == 0) return
        val gap = 2f * density
        val barWidth = max(0f, width - (n - 1) * gap) / n
        fillPaint.color = color
        for (i in 0 until n) {
            val left = i * (barWidth + gap)
            val top = height - smooth(i, 0.2f, height.toFloat())
            rect.set(left, top, left + barWidth, height.toFloat())
            if (rounded) {
                path.reset()
                path.addRoundRect(rect, radii, Path.Direction.CW)
                canvas.drawPath(path, fillPaint)
            } else {
                canvas.drawRect(rect, fillPaint)
            }
        }
    }

    private fun drawFading(canvas: Canvas, width: Int, height: Int, color: Int) {
        val current = bitmap
        if (current == null || current.width != width || current.height != height) {
            recycleBitmap()
            bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            bitmapCanvas = Canvas(bitmap!!)
        }
        val buffer = bitmapCanvas ?: return
        val n = targets.size
        if (n == 0) return
        val gap = 2f * density
        val barWidth = max(1f, (width - (n - 1) * gap) / n)
        linePaint.style = Paint.Style.STROKE
        linePaint.pathEffect = dashEffect
        linePaint.strokeWidth = barWidth
        linePaint.strokeCap = Paint.Cap.BUTT
        linePaint.color = color
        var x = barWidth * 0.5f
        var pi = 0
        for (i in 0 until n) {
            fadePoints[pi++] = x
            fadePoints[pi++] = height.toFloat()
            fadePoints[pi++] = x
            fadePoints[pi++] = height - targets[i]
            x += barWidth + gap
        }
        buffer.drawLines(fadePoints, 0, n * 4, linePaint)
        buffer.drawPaint(fadePaint)
        bitmap?.let { canvas.drawBitmap(it, 0f, 0f, null) }
    }

    private fun drawNeon(canvas: Canvas, width: Int, height: Int, color: Int) {
        val n = levels.size
        if (n == 0) return
        val gap = 2f * density
        val barWidth = max(1f, (width - (n - 1) * gap) / n)
        val glowWidth = max(4f, barWidth * 0.8f)
        val coreWidth = max(2f, barWidth * 0.3f)
        linePaint.strokeCap = Paint.Cap.ROUND
        linePaint.pathEffect = null
        for (i in 0 until n) {
            val x = i * (barWidth + gap) + barWidth * 0.5f
            val cap = min(glowWidth / 2f, height / 2f)
            val y = (height - smooth(i, 0.25f, height.toFloat())).coerceIn(cap, height - cap)
            linePaint.strokeWidth = glowWidth
            linePaint.color = Color.argb(140, Color.red(color), Color.green(color), Color.blue(color))
            canvas.drawLine(x, height - cap, x, y, linePaint)
            linePaint.strokeWidth = coreWidth
            linePaint.color = Color.WHITE
            canvas.drawLine(x, height - cap, x, y, linePaint)
        }
        linePaint.strokeCap = Paint.Cap.BUTT
    }

    private fun drawRetro(canvas: Canvas, width: Int, height: Int) {
        val n = levels.size
        if (n == 0) return
        val gap = 2f * density
        val barWidth = max(1f, (width - (n - 1) * gap) / n)
        val segments = 12
        val segmentGap = 2f
        val segmentH = max(3f, (height - (segments - 1) * segmentGap) / segments)
        val unlit = segments / 2
        val greenCount = (segments * 0.6f).toInt()
        val yellowCount = (segments * 0.25f).toInt()
        for (i in 0 until n) {
            val left = i * (barWidth + gap)
            val lit = (smooth(i, 0.15f, height.toFloat()) / height * segments).toInt()
            for (s in 0 until segments) {
                if (s > lit && s >= unlit) continue
                val bottom = height - s * (segmentH + segmentGap)
                fillPaint.color = if (s <= lit) {
                    retroSegmentColor(s, greenCount, yellowCount)
                } else {
                    Color.argb(40, 100, 100, 100)
                }
                canvas.drawRect(left, bottom - segmentH, left + barWidth, bottom, fillPaint)
            }
        }
    }

    private fun drawMinimal(canvas: Canvas, width: Int, height: Int, color: Int) {
        val n = levels.size
        if (n < 2) return
        linePaint.pathEffect = null
        linePaint.strokeCap = Paint.Cap.ROUND
        linePaint.strokeWidth = 2.5f
        linePaint.color = Color.argb(180, Color.red(color), Color.green(color), Color.blue(color))
        val area = strokeBounds(linePaint.strokeWidth)
        val spacing = area.width() / (n - 1f)
        path.reset()
        var prevX = area.left
        var prevY = waveY(0, area, 0.3f)
        path.moveTo(prevX, prevY)
        for (i in 1 until n) {
            val x = area.left + i * spacing
            val y = waveY(i, area, 0.3f)
            path.quadTo(prevX, prevY, (prevX + x) / 2f, (prevY + y) / 2f)
            prevX = x
            prevY = y
        }
        path.lineTo(prevX, prevY)
        canvas.drawPath(path, linePaint)
        linePaint.strokeCap = Paint.Cap.BUTT
    }

    private fun drawSparkle(canvas: Canvas, width: Int, height: Int, color: Int) {
        val n = levels.size
        if (n == 0) return
        val spacing = if (n > 1) width / (n - 1f) else width.toFloat()
        val now = SystemClock.uptimeMillis() / 1000f
        fillPaint.color = color
        for (i in 0 until n) {
            val x = i * spacing
            val top = height - smooth(i, 0.25f, height.toFloat())
            for (s in 0 until 3) {
                val travel = ((now * (0.6f + 0.4f * s) + phases[i]) % 1f)
                val y = top - travel * height * 0.45f
                val alpha = ((1f - travel) * Color.alpha(color)).toInt()
                fillPaint.alpha = alpha
                canvas.drawCircle(x, y, density * (1.5f + s), fillPaint)
            }
        }
        fillPaint.alpha = 255
    }

    private fun drawMatrix(canvas: Canvas, width: Int, height: Int, color: Int) {
        val n = levels.size
        if (n == 0) return
        val gap = 2f * density
        val barWidth = max(1f, (width - (n - 1) * gap) / n)
        val textSize = min(barWidth, 11f * density)
        linePaint.pathEffect = null
        linePaint.textSize = textSize
        linePaint.textAlign = Paint.Align.CENTER
        linePaint.style = Paint.Style.FILL
        if (textSize < 1f) {
            linePaint.style = Paint.Style.STROKE
            return
        }
        val step = textSize * 1.15f
        val tick = (SystemClock.uptimeMillis() / 120L).toInt()
        for (i in 0 until n) {
            val h = smooth(i, 0.22f, height.toFloat())
            val count = (h / step).toInt().coerceAtLeast(0)
            val x = i * (barWidth + gap) + barWidth * 0.5f
            for (j in 0 until count) {
                val fade = j / count.toFloat()
                val alpha = ((1f - fade) * 255f).toInt().coerceIn(40, 255)
                linePaint.color = Color.argb(
                    alpha,
                    Color.red(color),
                    Color.green(color),
                    Color.blue(color),
                )
                val digit = digits[(glyphs[i] + j + tick) % 10]
                canvas.drawText(digit, x, height - j * step - textSize * 0.15f, linePaint)
            }
        }
        linePaint.style = Paint.Style.STROKE
    }

    private fun drawParticle(canvas: Canvas, width: Int, height: Int, color: Int) {
        val now = SystemClock.uptimeMillis() / 1000f
        var energy = 0f
        for (value in targets) energy += value
        energy = if (targets.isEmpty() || height == 0) {
            0.3f
        } else {
            (energy / targets.size / height).coerceIn(0.2f, 1f)
        }
        fillPaint.color = color
        for (i in 0 until PARTICLE_COUNT) {
            val phase = i * 0.55f
            val x = (0.5f + 0.5f * sin(now * (0.4f + energy) + phase)) * width
            val y = (0.15f + 0.7f * (0.5f + 0.5f * cos(now * (0.9f + energy) + phase))) * height
            val alpha = (80 + 160 * energy * (0.5f + 0.5f * sin(now * 3f + phase))).toInt()
            fillPaint.alpha = alpha.coerceIn(40, 255)
            canvas.drawCircle(x, y, density * (1.6f + energy), fillPaint)
        }
        fillPaint.alpha = 255
    }

    private fun drawWaveform(canvas: Canvas, width: Int, height: Int, color: Int) {
        val n = levels.size
        if (n < 2) return
        val stroke = max(density * 3f, height * 0.003f)
        // Inset only the crest. A side inset leaves the black card showing
        // beside the fill; the card clips whatever cap hangs past the edge.
        val area = strokeBounds(stroke, insetHorizontal = false)
        val spacing = area.width() / (n - 1f)
        path.reset()
        fillPath.reset()
        val y0 = waveY(0, area, 0.25f)
        path.moveTo(area.left, y0)
        fillPath.moveTo(area.left, height.toFloat())
        fillPath.lineTo(area.left, y0)
        var prevX = area.left
        var prevY = y0
        for (i in 1 until n) {
            val x = area.left + i * spacing
            val y = waveY(i, area, 0.25f)
            val cx = (prevX + x) / 2f
            val cy = (prevY + y) / 2f
            path.quadTo(prevX, prevY, cx, cy)
            fillPath.quadTo(prevX, prevY, cx, cy)
            prevX = x
            prevY = y
        }
        path.lineTo(prevX, prevY)
        fillPath.lineTo(prevX, prevY)
        fillPath.lineTo(area.right, height.toFloat())
        fillPath.close()
        val srcAlpha = Color.alpha(color)
        val fillAlpha = (srcAlpha / 2.5f).toInt().coerceIn(0x24, 0x6E)
        fillPaint.color = (fillAlpha shl 24) or (color and 0x00FFFFFF)
        canvas.drawPath(fillPath, fillPaint)
        linePaint.pathEffect = null
        linePaint.strokeCap = if (rounded) Paint.Cap.ROUND else Paint.Cap.BUTT
        linePaint.strokeJoin = Paint.Join.ROUND
        linePaint.strokeWidth = stroke
        linePaint.color = color
        canvas.drawPath(path, linePaint)
        linePaint.strokeCap = Paint.Cap.BUTT
    }

    /**
     * Keeps a centered stroke inside the preview. The waveform fill spans the
     * full width; only a bare line is inset on the sides.
     */
    private fun strokeBounds(stroke: Float, insetHorizontal: Boolean = true): RectF {
        val pad = stroke / 2f
        val left = if (insetHorizontal) pad else 0f
        val right = if (insetHorizontal) (width - pad).coerceAtLeast(left) else width.toFloat()
        val bottom = (height - pad).coerceAtLeast(pad)
        strokeArea.set(left, pad, right, bottom)
        return strokeArea
    }

    private fun waveY(index: Int, area: RectF, smoothing: Float): Float {
        return (height - smooth(index, smoothing, height.toFloat())).coerceIn(area.top, area.bottom)
    }

    private fun retroSegmentColor(segment: Int, greenCount: Int, yellowCount: Int): Int {
        return when {
            segment < greenCount -> Color.rgb(50, 220, 80)
            segment < greenCount + yellowCount -> Color.rgb(255, 200, 50)
            else -> Color.rgb(255, 50, 50)
        }
    }

    private fun drawCenter(canvas: Canvas, width: Int, height: Int, color: Int) {
        val n = levels.size
        if (n == 0) return
        val gap = 2f * density
        val barWidth = max(0f, width - (n - 1) * gap) / n
        val center = height / 2f
        fillPaint.color = color
        for (i in 0 until n) {
            val half = smooth(i, 0.2f, height.toFloat()) / 2f
            val left = i * (barWidth + gap)
            rect.set(left, center - half, left + barWidth, center + half)
            if (rounded) {
                val radius = min(barWidth / 2f, half)
                canvas.drawRoundRect(rect, radius, radius, fillPaint)
            } else {
                canvas.drawRect(rect, fillPaint)
            }
        }
    }

    private fun drawStacked(canvas: Canvas, width: Int, height: Int, color: Int) {
        val n = levels.size
        if (n == 0 || height <= 0) return
        val columnWidth = width.toFloat() / n
        val pitch = max(columnWidth, 1f)
        val rows = (height / pitch).toInt().coerceAtLeast(1)
        val radius = (pitch * 0.34f).coerceAtLeast(1.5f)
        val columnHsv = floatArrayOf(0f, 1f, 1f)
        Color.colorToHSV(color, columnHsv)
        val baseHue = columnHsv[0]
        for (i in 0 until n) {
            val lit = (smooth(i, 0.2f, height.toFloat()) / pitch).coerceAtMost(rows.toFloat())
            val cx = (i + 0.5f) * columnWidth
            columnHsv[0] = (baseHue + i * 120f / n) % 360f
            for (row in 0 until rows) {
                val strength = (lit - row).coerceIn(0f, 1f)
                val alpha = if (strength > 0f) (70 + 185 * strength).toInt() else 36
                columnHsv[2] = if (strength > 0f) 0.55f + 0.45f * strength else 0.35f
                fillPaint.color = Color.HSVToColor(alpha, columnHsv)
                val cy = height - (row + 0.5f) * pitch
                val scale = if (strength > 0f) 0.65f + 0.55f * strength else 0.45f
                canvas.drawCircle(cx, cy, radius * scale, fillPaint)
            }
        }
    }

    private fun drawRing(canvas: Canvas, width: Int, height: Int, color: Int) {
        val n = levels.size
        if (n == 0) return
        val radius = min(width * 0.42f, height * 0.28f).coerceAtLeast(density * 8f)
        val cx = width / 2f
        val cy = (height - radius - density * 4f).coerceAtLeast(radius)
        val maxLen = radius * 0.65f
        linePaint.style = Paint.Style.STROKE
        linePaint.pathEffect = null
        linePaint.strokeCap = Paint.Cap.ROUND
        linePaint.strokeWidth = max(2f, density * 2.5f)
        linePaint.color = color
        for (i in 0 until n) {
            val len = (smooth(i, 0.2f, height.toFloat()) / height * maxLen).coerceIn(2f, maxLen)
            val angle = -Math.PI / 2.0 + i * (Math.PI * 2.0) / n
            val cosA = cos(angle).toFloat()
            val sinA = sin(angle).toFloat()
            val inner = radius * 0.55f
            canvas.drawLine(
                cx + cosA * inner,
                cy + sinA * inner,
                cx + cosA * (inner + len),
                cy + sinA * (inner + len),
                linePaint,
            )
        }
        linePaint.strokeCap = Paint.Cap.BUTT
    }

    private fun recycleBitmap() {
        bitmap?.recycle()
        bitmap = null
        bitmapCanvas = null
    }

    companion object {
        private const val RENDERER_SOLID = "solid"
        private const val RENDERER_FADING = "fading"
        private const val RENDERER_NEON = "neon"
        private const val RENDERER_RETRO = "retro"
        private const val RENDERER_MINIMAL = "minimal"
        private const val RENDERER_SPARKLE = "sparkle"
        private const val RENDERER_MATRIX = "matrix"
        private const val RENDERER_PARTICLE = "particle"
        private const val RENDERER_WAVEFORM = "waveform"
        private const val RENDERER_CENTER = "center"
        private const val RENDERER_STACKED = "stacked"
        private const val RENDERER_RING = "ring"
        private const val COLOR_LAVALAMP = "lavalamp"
        private const val COLOR_ALBUM = "album"
        private const val COLOR_ACCENT = "accent"
        private const val COLOR_CUSTOM = "custom"

        private const val FRAME_MS = 25L
        private const val BEAT_MS = 480L
        private const val ROUNDED_RADIUS = 32f
        private const val DEFAULT_BARS = 32
        private const val PARTICLE_COUNT = 24

        private val SUPPORTED = setOf(
            RENDERER_SOLID,
            RENDERER_FADING,
            RENDERER_NEON,
            RENDERER_RETRO,
            RENDERER_MINIMAL,
            RENDERER_SPARKLE,
            RENDERER_MATRIX,
            RENDERER_PARTICLE,
            RENDERER_WAVEFORM,
            RENDERER_CENTER,
            RENDERER_STACKED,
            RENDERER_RING,
        )

        private val OBSERVED_KEYS = arrayOf(
            Settings.Secure.PULSE_RENDERER,
            Settings.Secure.PULSE_COLOR,
            Settings.Secure.PULSE_CUSTOM_COLOR,
            Settings.Secure.PULSE_BAR_COUNT,
            Settings.Secure.PULSE_HEIGHT_MULTIPLIER,
            Settings.Secure.PULSE_ROUNDED_BARS,
        )
    }
}
