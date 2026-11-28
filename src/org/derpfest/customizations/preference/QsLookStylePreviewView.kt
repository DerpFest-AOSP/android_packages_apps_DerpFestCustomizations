/*
 * SPDX-FileCopyrightText: DerpFest AOSP
 * SPDX-License-Identifier: Apache-2.0
 */

package org.derpfest.customizations.preference

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.View
import android.view.animation.PathInterpolator
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.drawable.DrawableCompat
import com.android.settings.R
import com.android.settingslib.widget.theme.R as SettingsLibR
import kotlin.math.cos
import kotlin.math.sin

/**
 * Stand-in of a Quick Settings tile pair or brightness slider for one
 * [android.provider.Settings.System] look (stock, neon, bento, blueprint, duo, soft, shapes).
 * Tiles keep an icon and labels. The slider keeps the sun, a track, and a thumb.
 */
class QsLookStylePreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    enum class Kind { TILES, SLIDER }

    private var kind = Kind.TILES
    private var style = STOCK
    private var outgoing = STOCK
    private var blend = 1f
    private var animator: ValueAnimator? = null

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val layerPaint = Paint()
    private val scratch = RectF()
    private val blob = Path()
    private val brightnessIcon = drawable(R.drawable.ic_qs_style_preview_brightness)

    private var primary = 0
    private var onPrimary = 0
    private var onSurface = 0
    private var surface = 0

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        resolveColors()
    }

    fun setKind(kind: Kind) {
        if (this.kind == kind) return
        this.kind = kind
        invalidate()
    }

    fun setStyle(style: Int, animate: Boolean) {
        val next = style.coerceIn(STOCK, SHAPES)
        if (!animate || (next == this.style && blend >= 1f)) {
            animator?.cancel()
            this.style = next
            blend = 1f
            invalidate()
            return
        }
        if (animator?.isRunning == true && this.style == next) return
        outgoing = this.style
        this.style = next
        animator?.cancel()
        if (!isLaidOut) {
            post { setStyle(next, animate = true) }
            return
        }
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 280L
            interpolator = EMPHASIZED
            addUpdateListener {
                blend = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width == 0 || height == 0) return
        resolveColors()
        if (blend < 1f && outgoing != style) {
            drawFaded(canvas, 1f - blend) { drawStyle(canvas, outgoing) }
            drawFaded(canvas, blend) { drawStyle(canvas, style) }
        } else {
            drawStyle(canvas, style)
        }
    }

    private fun drawStyle(canvas: Canvas, style: Int) {
        if (kind == Kind.SLIDER) drawSlider(canvas, style) else drawTiles(canvas, style)
    }

    private fun drawTiles(canvas: Canvas, style: Int) {
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        val inset = dp(2f)
        val gap = dp(8f)
        val tileH = (height - dp(10f)).coerceAtMost(dp(58f))
        val tileW = (width - inset * 2f - gap) / 2f
        val top = (height - tileH) / 2f
        val left = inset
        val span = width.toFloat()
        val first = place(left, tileW, span, rtl)
        val second = place(left + tileW + gap, tileW, span, rtl)
        if (style == SHAPES) {
            drawShapeTile(canvas, first, top, tileW, tileH, active = true)
            drawShapeTile(canvas, second, top, tileW, tileH, active = false)
            return
        }
        drawCardTile(canvas, first, top, tileW, tileH, style, active = true, glyph = Glyph.WIFI)
        drawCardTile(canvas, second, top, tileW, tileH, style, active = false, glyph = Glyph.SIGNAL)
    }

    private fun drawCardTile(
        canvas: Canvas,
        left: Float,
        top: Float,
        width: Float,
        height: Float,
        style: Int,
        active: Boolean,
        glyph: Glyph,
    ) {
        val radius = dp(
            when (style) {
                NEON, DUO -> 18f
                BENTO -> 24f
                BLUEPRINT -> 8f
                SOFT -> 20f
                else -> 16f
            },
        ).coerceAtMost(minOf(width, height) * 0.34f)
        val ink = if (active) primary else onSurface
        when (style) {
            NEON -> {
                if (active) drawGlow(canvas, left, top, width, height, radius, primary)
                round(canvas, left, top, width, height, radius, alpha(if (active) primary else onSurface, if (active) 0x1A else 0x0A))
                stroke(canvas, left, top, width, height, radius, dp(1.5f), alpha(ink, if (active) 0xFF else 0x1F))
            }
            BENTO -> {
                round(
                    canvas, left, top, width, height, radius,
                    if (active) primary else surface,
                )
                if (!active) {
                    stroke(canvas, left, top, width, height, radius, dp(1f), alpha(onSurface, 0x24))
                }
            }
            BLUEPRINT -> {
                if (active) {
                    round(canvas, left, top, width, height, radius, alpha(primary, 0x14))
                }
                stroke(canvas, left, top, width, height, radius, dp(1.2f), alpha(ink, if (active) 0xFF else 0x2E))
            }
            DUO -> {
                drawDuo(canvas, left, top, width, height, radius, active, glyph)
                return
            }
            SOFT -> {
                if (!active) {
                    round(
                        canvas, left + dp(3f), top + dp(3f), width, height, radius,
                        alpha(onSurface, 0x28),
                    )
                }
                round(canvas, left, top, width, height, radius, surface)
                if (active) {
                    stroke(canvas, left, top, width, height, radius, dp(3f), alpha(onSurface, 0x22))
                }
            }
            else -> {
                round(
                    canvas, left, top, width, height, radius,
                    if (active) alpha(primary, 0x8C) else alpha(onSurface, 0x1F),
                )
            }
        }
        val iconColor = when {
            style == BENTO && active -> onPrimary
            style == STOCK && active -> onSurface
            active -> primary
            else -> alpha(onSurface, 0xB3)
        }
        val label = when {
            style == BENTO && active -> alpha(onPrimary, 0xEE)
            else -> alpha(onSurface, if (active) 0xCC else 0x80)
        }
        val secondary = when {
            style == BENTO && active -> alpha(onPrimary, 0x99)
            active && (style == NEON || style == BLUEPRINT) -> alpha(primary, 0xCC)
            else -> alpha(onSurface, if (active) 0x66 else 0x40)
        }
        drawTileContents(canvas, left, top, width, height, iconColor, label, secondary, glyph)
    }

    private fun drawDuo(
        canvas: Canvas,
        left: Float,
        top: Float,
        width: Float,
        height: Float,
        radius: Float,
        active: Boolean,
        glyph: Glyph,
    ) {
        val gap = dp(3f)
        val segmentW = minOf(height * 0.72f, width * 0.38f)
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        val segmentLeft = if (rtl) left + width - segmentW else left
        val plateLeft = if (rtl) left else left + segmentW + gap
        val plateW = width - segmentW - gap
        val segmentColor = if (active) primary else alpha(onSurface, 0x1A)
        round(canvas, segmentLeft, top, segmentW, height, radius, segmentColor)
        round(canvas, plateLeft, top, plateW, height, radius, alpha(onSurface, 0x12))
        val icon = minOf(dp(14f), segmentW * 0.55f)
        drawGlyph(
            canvas,
            segmentLeft + (segmentW - icon) / 2f,
            top + (height - icon) / 2f,
            icon,
            if (active) onPrimary else alpha(onSurface, 0xB3),
            glyph,
        )
        val pad = dp(6f)
        val labelW = (plateW - pad * 2f).coerceAtLeast(0f)
        val labelLeft = if (rtl) plateLeft + plateW - pad - labelW else plateLeft + pad
        drawLabels(
            canvas,
            labelLeft,
            top,
            labelW,
            height,
            alpha(onSurface, 0xB3),
            if (active) alpha(primary, 0xCC) else alpha(onSurface, 0x55),
        )
    }

    private fun drawShapeTile(
        canvas: Canvas,
        left: Float,
        top: Float,
        width: Float,
        height: Float,
        active: Boolean,
    ) {
        val labelH = dp(4f)
        val labelGap = dp(5f)
        val diameter = minOf(width * 0.72f, height - labelH - labelGap)
        val block = diameter + labelGap + labelH
        val blobTop = top + (height - block) / 2f
        val cx = left + width / 2f
        val cy = blobTop + diameter / 2f
        blob.reset()
        val base = diameter / 2f / if (active) 1.12f else 1f
        val steps = 72
        for (i in 0 until steps) {
            val angle = i * 2.0 * Math.PI / steps
            val r = base * (1f + if (active) 0.12f * cos(6.0 * angle).toFloat() else 0f)
            val x = cx + r * sin(angle).toFloat()
            val y = cy - r * cos(angle).toFloat()
            if (i == 0) blob.moveTo(x, y) else blob.lineTo(x, y)
        }
        blob.close()
        fillPaint.color = if (active) primary else surface
        canvas.drawPath(blob, fillPaint)
        val icon = minOf(dp(14f), diameter * 0.42f)
        drawGlyph(
            canvas,
            cx - icon / 2f,
            cy - icon / 2f,
            icon,
            if (active) onPrimary else alpha(onSurface, 0xB3),
            if (active) Glyph.WIFI else Glyph.SIGNAL,
        )
        val labelW = width * 0.62f
        round(
            canvas,
            left + (width - labelW) / 2f,
            blobTop + diameter + labelGap,
            labelW,
            labelH,
            labelH,
            alpha(onSurface, 0x80),
        )
    }

    private fun drawSlider(canvas: Canvas, style: Int) {
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        val inset = dp(6f)
        val width = this.width - inset * 2f
        val left = inset
        val fraction = 0.62f
        val icon = dp(14f)
        val gap = dp(8f)
        when (style) {
            NEON -> {
                val h = dp(6f)
                val top = (height - h) / 2f
                val (trackLeft, trackW) = trackBesideIcon(left, width, icon, gap, rtl)
                drawGlow(canvas, trackLeft, top, trackW, h, h / 2f, primary)
                drawTrack(canvas, trackLeft, top, trackW, h, h / 2f, fraction, alpha(onSurface, 0x1A), primary, rtl)
                stroke(canvas, trackLeft, top, trackW, h, h / 2f, dp(1.5f), primary)
                drawThumb(canvas, trackLeft, top, trackW, h, fraction, dp(14f), onPrimary, rtl)
                drawIcon(canvas, sideIconLeft(left, width, icon, rtl), (height - icon) / 2f, icon, primary)
            }
            BENTO -> {
                val h = dp(22f).coerceAtMost(height * 0.42f)
                val top = (height - h) / 2f
                drawTrack(canvas, left, top, width, h, h / 2f, fraction, surface, primary, rtl)
                drawPillThumb(canvas, left, top, width, h, fraction, dp(4f), h + dp(8f), onPrimary, rtl)
                drawIcon(canvas, endIconLeft(left, width, icon, rtl), top + (h - icon) / 2f, icon, onSurface)
            }
            BLUEPRINT -> {
                val h = dp(14f)
                val top = (height - h) / 2f
                val (trackLeft, trackW) = trackBesideIcon(left, width, icon, gap, rtl)
                stroke(canvas, trackLeft, top, trackW, h, dp(3f), dp(1.2f), alpha(onSurface, 0x55))
                val line = dp(3f)
                val lineTop = top + (h - line) / 2f
                val lineInset = dp(4f)
                drawTrack(
                    canvas,
                    trackLeft + lineInset,
                    lineTop,
                    trackW - lineInset * 2f,
                    line,
                    line / 2f,
                    fraction,
                    alpha(onSurface, 0x22),
                    primary,
                    rtl,
                )
                drawThumb(
                    canvas,
                    trackLeft + lineInset,
                    lineTop,
                    trackW - lineInset * 2f,
                    line,
                    fraction,
                    dp(8f),
                    primary,
                    rtl,
                )
                drawIcon(canvas, sideIconLeft(left, width, icon, rtl), (height - icon) / 2f, icon, alpha(onSurface, 0xB3))
            }
            DUO -> {
                val segment = dp(28f)
                val trackH = dp(12f)
                val rowH = maxOf(segment, trackH)
                val top = (height - rowH) / 2f
                val segmentLeft = if (rtl) left + width - segment else left
                val trackLeft = if (rtl) left else left + segment + gap
                val trackW = width - segment - gap
                round(canvas, segmentLeft, top + (rowH - segment) / 2f, segment, segment, dp(10f), primary)
                drawIcon(
                    canvas,
                    segmentLeft + (segment - icon) / 2f,
                    top + (rowH - icon) / 2f,
                    icon,
                    onPrimary,
                )
                val trackTop = top + (rowH - trackH) / 2f
                drawTrack(
                    canvas,
                    trackLeft,
                    trackTop,
                    trackW,
                    trackH,
                    trackH / 2f,
                    fraction,
                    alpha(onSurface, 0x14),
                    alpha(primary, 0x55),
                    rtl,
                )
                drawThumb(canvas, trackLeft, trackTop, trackW, trackH, fraction, trackH + dp(6f), primary, rtl)
            }
            SOFT -> {
                val h = dp(12f)
                val top = (height - h) / 2f
                val (trackLeft, trackW) = trackBesideIcon(left, width, icon, gap, rtl)
                round(canvas, trackLeft + dp(1.5f), top + dp(2.5f), trackW, h, h / 2f, alpha(onSurface, 0x28))
                drawTrack(canvas, trackLeft, top, trackW, h, h / 2f, fraction, surface, primary, rtl)
                drawThumb(canvas, trackLeft, top, trackW, h, fraction, dp(18f), primary, rtl)
                drawIcon(canvas, sideIconLeft(left, width, icon, rtl), (height - icon) / 2f, icon, primary)
            }
            SHAPES -> {
                val h = dp(16f)
                val top = (height - h) / 2f
                val thumb = dp(26f)
                drawTrack(canvas, left, top, width, h, h / 2f, fraction, surface, primary, rtl)
                val travel = (width - thumb).coerceAtLeast(0f)
                val thumbLeft = if (rtl) left + travel * (1f - fraction) else left + travel * fraction
                val thumbTop = top + (h - thumb) / 2f
                round(canvas, thumbLeft, thumbTop, thumb, thumb, thumb / 2f, primary)
                val mark = dp(12f)
                drawIcon(canvas, thumbLeft + (thumb - mark) / 2f, thumbTop + (thumb - mark) / 2f, mark, onPrimary)
            }
            else -> {
                val h = dp(18f)
                val top = (height - h) / 2f
                drawTrack(canvas, left, top, width, h, h / 2f, fraction, alpha(onSurface, 0x18), alpha(primary, 0x8C), rtl)
                drawIcon(canvas, leadingIconLeft(left, width, icon, rtl), top + (h - icon) / 2f, icon, onPrimary)
            }
        }
    }

    private fun drawTileContents(
        canvas: Canvas,
        left: Float,
        top: Float,
        width: Float,
        height: Float,
        iconColor: Int,
        label: Int,
        secondary: Int,
        glyph: Glyph,
    ) {
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        val pad = minOf(dp(8f), width * 0.12f)
        val icon = minOf(dp(16f), height * 0.4f)
        val iconLeft = if (rtl) left + width - pad - icon else left + pad
        val gap = dp(6f)
        val labelRoom = width - pad * 2f - icon - gap
        if (labelRoom < dp(12f)) {
            drawGlyph(canvas, left + (width - icon) / 2f, top + (height - icon) / 2f, icon, iconColor, glyph)
            return
        }
        drawGlyph(canvas, iconLeft, top + (height - icon) / 2f, icon, iconColor, glyph)
        val labelLeft = if (rtl) left + pad else iconLeft + icon + gap
        drawLabels(canvas, labelLeft, top, labelRoom, height, label, secondary)
    }

    /** Short bars, so a tile label cannot be read as the brightness track. */
    private fun drawLabels(
        canvas: Canvas,
        left: Float,
        top: Float,
        width: Float,
        height: Float,
        primaryColor: Int,
        secondaryColor: Int,
    ) {
        if (width <= 0f || height <= 0f) return
        val bar = minOf(dp(3.5f), height * 0.12f)
        val gap = dp(3f)
        val block = bar + gap + bar * 0.75f
        var y = top + (height - block) / 2f
        round(canvas, left, y, width, bar, bar / 2f, primaryColor)
        y += bar + gap
        round(canvas, left, y, width * 0.62f, bar * 0.75f, bar / 2f, secondaryColor)
    }

    private fun drawTrack(
        canvas: Canvas,
        left: Float,
        top: Float,
        width: Float,
        height: Float,
        radius: Float,
        fraction: Float,
        track: Int,
        fill: Int,
        rtl: Boolean,
    ) {
        round(canvas, left, top, width, height, radius, track)
        val fillW = width * fraction
        canvas.save()
        if (rtl) {
            canvas.clipRect(left + width - fillW, top, left + width, top + height)
        } else {
            canvas.clipRect(left, top, left + fillW, top + height)
        }
        round(canvas, left, top, width, height, radius, fill)
        canvas.restore()
    }

    private fun drawGlow(canvas: Canvas, left: Float, top: Float, width: Float, height: Float, radius: Float, color: Int) {
        round(canvas, left - dp(5f), top - dp(5f), width + dp(10f), height + dp(10f), radius + dp(5f), alpha(color, 0x33))
        round(canvas, left - dp(2f), top - dp(2f), width + dp(4f), height + dp(4f), radius + dp(2f), alpha(color, 0x55))
    }

    private fun round(canvas: Canvas, left: Float, top: Float, width: Float, height: Float, radius: Float, color: Int) {
        if (width <= 0f || height <= 0f || Color.alpha(color) == 0) return
        fillPaint.color = color
        scratch.set(left, top, left + width, top + height)
        canvas.drawRoundRect(scratch, radius, radius, fillPaint)
    }

    private fun stroke(
        canvas: Canvas,
        left: Float,
        top: Float,
        width: Float,
        height: Float,
        radius: Float,
        strokeWidth: Float,
        color: Int,
    ) {
        if (width <= 0f || height <= 0f) return
        strokePaint.strokeWidth = strokeWidth
        strokePaint.color = color
        val inset = strokeWidth / 2f
        scratch.set(left + inset, top + inset, left + width - inset, top + height - inset)
        canvas.drawRoundRect(scratch, radius, radius, strokePaint)
    }

    private fun drawThumb(
        canvas: Canvas,
        left: Float,
        top: Float,
        width: Float,
        height: Float,
        fraction: Float,
        diameter: Float,
        color: Int,
        rtl: Boolean,
    ) {
        val cx = thumbCenter(left, width, fraction, rtl)
        val cy = top + height / 2f
        val r = diameter / 2f
        round(canvas, cx - r, cy - r, diameter, diameter, r, color)
        stroke(canvas, cx - r, cy - r, diameter, diameter, r, dp(1.25f), alpha(onSurface, 0x66))
    }

    private fun drawPillThumb(
        canvas: Canvas,
        left: Float,
        top: Float,
        width: Float,
        height: Float,
        fraction: Float,
        thumbWidth: Float,
        thumbHeight: Float,
        color: Int,
        rtl: Boolean,
    ) {
        val cx = thumbCenter(left, width, fraction, rtl)
        val cy = top + height / 2f
        round(
            canvas,
            cx - thumbWidth / 2f,
            cy - thumbHeight / 2f,
            thumbWidth,
            thumbHeight,
            thumbWidth / 2f,
            color,
        )
    }

    private fun thumbCenter(left: Float, width: Float, fraction: Float, rtl: Boolean): Float {
        val x = if (rtl) left + width * (1f - fraction) else left + width * fraction
        return x.coerceIn(left, left + width)
    }

    private fun drawGlyph(
        canvas: Canvas,
        left: Float,
        top: Float,
        size: Float,
        color: Int,
        glyph: Glyph,
    ) {
        if (size <= 0f || Color.alpha(color) == 0) return
        when (glyph) {
            Glyph.WIFI -> drawWifi(canvas, left, top, size, color)
            Glyph.SIGNAL -> drawSignal(canvas, left, top, size, color)
        }
    }

    private fun drawWifi(canvas: Canvas, left: Float, top: Float, size: Float, color: Int) {
        val cx = left + size * 0.5f
        val base = top + size * 0.78f
        fillPaint.color = color
        canvas.drawCircle(cx, base, size * 0.07f, fillPaint)
        strokePaint.color = color
        strokePaint.strokeWidth = size * 0.09f
        strokePaint.strokeCap = Paint.Cap.ROUND
        for (span in floatArrayOf(0.20f, 0.34f, 0.48f)) {
            val r = size * span
            scratch.set(cx - r, base - r, cx + r, base + r)
            canvas.drawArc(scratch, 205f, 130f, false, strokePaint)
        }
        strokePaint.strokeCap = Paint.Cap.BUTT
    }

    private fun drawSignal(canvas: Canvas, left: Float, top: Float, size: Float, color: Int) {
        val gap = size * 0.1f
        val barW = (size - gap * 3f) / 4f
        val heights = floatArrayOf(0.38f, 0.58f, 0.78f, 1f)
        for (i in heights.indices) {
            val barH = size * heights[i]
            round(canvas, left + i * (barW + gap), top + size - barH, barW, barH, barW / 2f, color)
        }
    }

    private fun drawIcon(canvas: Canvas, left: Float, top: Float, size: Float, color: Int) {
        DrawableCompat.setTint(brightnessIcon, color)
        brightnessIcon.alpha = Color.alpha(color)
        brightnessIcon.setBounds(left.toInt(), top.toInt(), (left + size).toInt(), (top + size).toInt())
        brightnessIcon.draw(canvas)
    }

    private fun drawFaded(canvas: Canvas, alpha: Float, block: () -> Unit) {
        if (alpha <= 0.01f) return
        if (alpha >= 0.99f) {
            block()
            return
        }
        layerPaint.alpha = (alpha * 255f).toInt().coerceIn(0, 255)
        val count = canvas.saveLayer(0f, 0f, width.toFloat(), height.toFloat(), layerPaint)
        block()
        canvas.restoreToCount(count)
    }

    private fun trackBesideIcon(
        left: Float,
        width: Float,
        icon: Float,
        gap: Float,
        rtl: Boolean,
    ): Pair<Float, Float> {
        val trackW = width - icon - gap
        val trackLeft = if (rtl) left else left + icon + gap
        return trackLeft to trackW
    }

    private fun sideIconLeft(left: Float, width: Float, icon: Float, rtl: Boolean): Float =
        if (rtl) left + width - icon else left

    private fun endIconLeft(left: Float, width: Float, icon: Float, rtl: Boolean): Float =
        if (rtl) left + dp(8f) else left + width - dp(8f) - icon

    private fun leadingIconLeft(left: Float, width: Float, icon: Float, rtl: Boolean): Float =
        if (rtl) left + width - dp(6f) - icon else left + dp(6f)

    /** [span] is the block that [left] is measured in, so RTL mirrors inside it. */
    private fun place(left: Float, size: Float, span: Float, rtl: Boolean): Float =
        if (rtl) span - left - size else left

    private fun resolveColors() {
        primary = context.getColor(SettingsLibR.color.settingslib_materialColorPrimary)
        onPrimary = context.getColor(SettingsLibR.color.settingslib_materialColorOnPrimary)
        onSurface = context.getColor(SettingsLibR.color.settingslib_materialColorOnSurface)
        surface = context.getColor(SettingsLibR.color.settingslib_materialColorSurfaceBright)
    }

    private fun alpha(color: Int, alpha: Int): Int = ColorUtils.setAlphaComponent(color, alpha)

    private fun drawable(resId: Int): Drawable =
        DrawableCompat.wrap(ContextCompat.getDrawable(context, resId)!!.mutate())

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    private enum class Glyph { WIFI, SIGNAL }

    companion object {
        const val STOCK = 0
        const val NEON = 1
        const val BENTO = 2
        const val BLUEPRINT = 3
        const val DUO = 4
        const val SOFT = 5
        const val SHAPES = 6

        private val EMPHASIZED = PathInterpolator(0.2f, 0f, 0f, 1f)
    }
}
