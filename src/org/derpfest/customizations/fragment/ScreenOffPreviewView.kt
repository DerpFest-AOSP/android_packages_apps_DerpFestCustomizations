/*
 * SPDX-FileCopyrightText: DerpFest AOSP
 * SPDX-License-Identifier: Apache-2.0
 */

package org.derpfest.customizations.fragment

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.WallpaperManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator

import com.android.settings.deviceinfo.aboutphone.AboutHeaderWallpaper

import java.util.concurrent.Executors

import com.android.settings.R

import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Loops a stand-in of the screen-off animation selected in
 * [Settings.System.SCREEN_OFF_ANIMATION]. Modes and timing follow the display
 * service: ColorFade, CRT, scale, iris, desaturate, shutter, blackhole, burn,
 * particle, shatter, neon, halftone, flash, thermal, peel, and ripple.
 * The picture being animated is the lock screen wallpaper, center-cropped into
 * the phone. Static images are read directly. Emoji wallpapers come from their
 * config provider. Other live wallpapers are captured from the wallpaper layer
 * when the lock screen shares that wallpaper. A painted scene is used only when
 * none of those is available.
 */
class ScreenOffPreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private val handler = Handler(Looper.getMainLooper())
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val solidPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val addMode = PorterDuffXfermode(PorterDuff.Mode.ADD)
    private val redFilter = channelFilter(keepRed = true)
    private val greenFilter = channelFilter(keepGreen = true)
    private val blueFilter = channelFilter(keepBlue = true)
    private val dstIn = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
    private var accentColor = DEFAULT_ACCENT
    private var thermal: Bitmap? = null
    private var thermalGeneration = 0
    private var thermalBakingGeneration = -1
    private var shards: List<Shard> = emptyList()
    private var shardWidth = -1
    private var shardHeight = -1
    private var sampleKey: Bitmap? = null
    private var samplePixels: IntArray? = null

    private val wallpaperManager = WallpaperManager.getInstance(context)
    private val colorsListener = WallpaperManager.OnColorsChangedListener { _, _ ->
        loadedWallpaperId = Int.MIN_VALUE
        requestScene()
    }
    private val wallpaperChanged = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            loadedWallpaperId = Int.MIN_VALUE
            requestScene()
        }
    }
    private var wallpaperLayer: AboutHeaderWallpaper.Layer? = null

    private var scene: Bitmap? = null
    private var style = STYLE_FADE
    private var level = 1f
    private var playing = false
    private var sceneGeneration = 0
    private var loadedWallpaperId = Int.MIN_VALUE
    private var loadedWidth = 0
    private var loadedHeight = 0

    private val settingObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            val next = readStyle()
            if (next == style) {
                return
            }
            style = next
            if (isShown) {
                play()
            } else {
                level = 1f
                invalidate()
            }
        }
    }

    private val restart = Runnable {
        if (playing && isAttachedToWindow) {
            play()
        }
    }

    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = PLAY_MS
        interpolator = LinearInterpolator()
        addUpdateListener {
            val t = animatedFraction
            level = if (t <= HOLD_ON_FRACTION) {
                1f
            } else {
                1f - (t - HOLD_ON_FRACTION) / (1f - HOLD_ON_FRACTION)
            }
            invalidate()
        }
        addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (playing) {
                    handler.postDelayed(restart, HOLD_OFF_MS)
                }
            }
        })
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setWillNotDraw(false)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        context.contentResolver.registerContentObserver(
            Settings.System.getUriFor(Settings.System.SCREEN_OFF_ANIMATION),
            false,
            settingObserver,
        )
        style = readStyle()
        accentColor = resolveAccent()
        wallpaperManager.addOnColorsChangedListener(colorsListener, handler)
        context.registerReceiver(
            wallpaperChanged,
            IntentFilter(Intent.ACTION_WALLPAPER_CHANGED),
            Context.RECEIVER_NOT_EXPORTED,
        )
        requestScene()
        if (isShown) {
            play()
        }
    }

    override fun onDetachedFromWindow() {
        sceneGeneration++
        closeWallpaperLayer()
        wallpaperManager.removeOnColorsChangedListener(colorsListener)
        context.unregisterReceiver(wallpaperChanged)
        context.contentResolver.unregisterContentObserver(settingObserver)
        stop()
        scene?.recycle()
        scene = null
        clearThermal()
        shards = emptyList()
        shardWidth = -1
        shardHeight = -1
        sampleKey = null
        samplePixels = null
        loadedWallpaperId = Int.MIN_VALUE
        loadedWidth = 0
        loadedHeight = 0
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (!isAttachedToWindow) {
            return
        }
        if (visibility == VISIBLE) {
            requestScene()
            play()
        } else {
            stop()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        if (w <= 0 || h <= 0) {
            return
        }
        val current = scene
        if (current != null && (current.width != w || current.height != h)) {
            current.recycle()
            scene = null
            clearThermal()
            loadedWallpaperId = Int.MIN_VALUE
        }
        requestScene()
    }

    override fun onDraw(canvas: Canvas) {
        val frame = scene ?: return
        canvas.drawColor(Color.BLACK)
        bitmapPaint.colorFilter = null
        bitmapPaint.xfermode = null
        bitmapPaint.alpha = 255
        solidPaint.shader = null
        solidPaint.xfermode = null
        solidPaint.style = Paint.Style.FILL
        solidPaint.alpha = 255
        when (style) {
            STYLE_CRT -> drawCrt(canvas, frame)
            STYLE_SCALE -> drawScaled(canvas, frame)
            STYLE_IRIS -> drawIris(canvas, frame)
            STYLE_DESATURATE -> drawDesaturate(canvas, frame)
            STYLE_SHUTTER -> drawShutter(canvas, frame)
            STYLE_BLACKHOLE -> drawBlackhole(canvas, frame)
            STYLE_BURN -> drawBurn(canvas, frame)
            STYLE_PARTICLE -> drawParticle(canvas, frame)
            STYLE_SHATTER -> drawShatter(canvas, frame)
            STYLE_NEON -> drawNeon(canvas, frame)
            STYLE_HALFTONE -> drawHalftone(canvas, frame)
            STYLE_FLASH -> drawFlash(canvas, frame)
            STYLE_THERMAL -> drawThermal(canvas, frame)
            STYLE_PEEL -> drawPeel(canvas, frame)
            STYLE_RIPPLE -> drawRipple(canvas, frame)
            else -> drawFade(canvas, frame)
        }
    }

    private fun drawFade(canvas: Canvas, frame: Bitmap) {
        bitmapPaint.colorFilter = null
        bitmapPaint.xfermode = null
        bitmapPaint.alpha = (level * 255f).toInt().coerceIn(0, 255)
        canvas.drawBitmap(frame, 0f, 0f, bitmapPaint)
        bitmapPaint.alpha = 255
    }

    private fun drawCrt(canvas: Canvas, frame: Bitmap) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (level >= HSTRETCH_DURATION) {
            val stretch = 1f - (level - HSTRETCH_DURATION) / VSTRETCH_DURATION
            val ar = scurve(stretch, 7.5f)
            val ag = scurve(stretch, 8f)
            val ab = scurve(stretch, 8.5f)
            val layer = canvas.saveLayer(0f, 0f, w, h, null)
            drawStretched(canvas, frame, ar, redFilter, additive = false)
            drawStretched(canvas, frame, ag, greenFilter, additive = true)
            drawStretched(canvas, frame, ab, blueFilter, additive = true)
            drawStretchHighlight(canvas, ab, ag)
            canvas.restoreToCount(layer)
        } else if (level > 0f) {
            val stretch = 1f - level / HSTRETCH_DURATION
            val ag = scurve(stretch, 8f)
            val lineW = 2f * w * (1f - ag)
            val tone = ((1f - ag * 0.75f) * 255f).toInt().coerceIn(0, 255)
            val lineH = max(2f, resources.displayMetrics.density)
            solidPaint.color = Color.rgb(tone, tone, tone)
            solidPaint.xfermode = null
            val left = (w - lineW) / 2f
            val top = (h - lineH) / 2f
            canvas.drawRect(left, top, left + lineW, top + lineH, solidPaint)
        }
    }

    private fun drawStretched(
        canvas: Canvas,
        frame: Bitmap,
        amount: Float,
        filter: ColorMatrixColorFilter,
        additive: Boolean,
    ) {
        val scaleY = 1f - amount
        if (scaleY <= 0f) {
            return
        }
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.save()
        canvas.translate(w / 2f, h / 2f)
        canvas.scale(1f + amount, scaleY)
        canvas.translate(-w / 2f, -h / 2f)
        bitmapPaint.colorFilter = filter
        bitmapPaint.xfermode = if (additive) addMode else null
        bitmapPaint.alpha = 255
        canvas.drawBitmap(frame, 0f, 0f, bitmapPaint)
        canvas.restore()
    }

    private fun drawStretchHighlight(canvas: Canvas, amount: Float, tone: Float) {
        val scaleY = 1f - amount
        if (scaleY <= 0f || tone <= 0f) {
            return
        }
        val w = width.toFloat()
        val h = height.toFloat()
        val rectW = w * (1f + amount)
        val rectH = h * scaleY
        val gray = (tone * 255f).toInt().coerceIn(0, 255)
        solidPaint.color = Color.rgb(gray, gray, gray)
        solidPaint.xfermode = addMode
        canvas.drawRect(
            (w - rectW) / 2f,
            (h - rectH) / 2f,
            (w + rectW) / 2f,
            (h + rectH) / 2f,
            solidPaint,
        )
        solidPaint.xfermode = null
    }

    private fun drawScaled(canvas: Canvas, frame: Bitmap) {
        val s = scurve(level, 8f)
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.save()
        canvas.translate(w / 2f, h / 2f)
        canvas.scale(s, s)
        canvas.translate(-w / 2f, -h / 2f)
        bitmapPaint.colorFilter = brightnessFilter(s)
        bitmapPaint.xfermode = null
        bitmapPaint.alpha = 255
        canvas.drawBitmap(frame, 0f, 0f, bitmapPaint)
        canvas.restore()
    }

    private fun drawIris(canvas: Canvas, frame: Bitmap) {
        bitmapPaint.colorFilter = null
        bitmapPaint.xfermode = null
        bitmapPaint.alpha = 255
        canvas.drawBitmap(frame, 0f, 0f, bitmapPaint)
        val w = width.toFloat()
        val h = height.toFloat()
        val feather = max(2f, min(w, h) * IRIS_FEATHER_FRACTION)
        val radius = (hypot(w, h) * 0.5f + feather) * level
        if (radius <= 0f) {
            canvas.drawColor(Color.BLACK)
            return
        }
        val inner = (radius - feather).coerceAtLeast(0f)
        solidPaint.shader = if (inner <= 0f) {
            RadialGradient(
                w / 2f, h / 2f, radius,
                Color.TRANSPARENT, Color.BLACK, Shader.TileMode.CLAMP,
            )
        } else {
            RadialGradient(
                w / 2f, h / 2f, radius,
                intArrayOf(Color.TRANSPARENT, Color.TRANSPARENT, Color.BLACK),
                floatArrayOf(0f, inner / radius, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        solidPaint.xfermode = null
        canvas.drawRect(0f, 0f, w, h, solidPaint)
        solidPaint.shader = null
    }

    private fun drawDesaturate(canvas: Canvas, frame: Bitmap) {
        val saturation = smoothstep(DESATURATE_SATURATION_END, 1f, level)
        val brightness = smoothstep(0f, DESATURATE_FADE_START, level)
        bitmapPaint.colorFilter = brightnessFilter(brightness, saturation)
        bitmapPaint.xfermode = null
        bitmapPaint.alpha = 255
        canvas.drawBitmap(frame, 0f, 0f, bitmapPaint)
    }

    private fun drawShutter(canvas: Canvas, frame: Bitmap) {
        val brightness = SHUTTER_MIN_BRIGHTNESS + (1f - SHUTTER_MIN_BRIGHTNESS) * level
        bitmapPaint.colorFilter = brightnessFilter(brightness)
        bitmapPaint.xfermode = null
        bitmapPaint.alpha = 255
        canvas.drawBitmap(frame, 0f, 0f, bitmapPaint)
        val panel = ceil(height * 0.5f * (1f - level))
        if (panel <= 0f) {
            return
        }
        solidPaint.shader = null
        solidPaint.xfermode = null
        solidPaint.color = Color.BLACK
        val widthF = width.toFloat()
        val heightF = height.toFloat()
        canvas.drawRect(0f, 0f, widthF, panel, solidPaint)
        canvas.drawRect(0f, heightF - panel, widthF, heightF, solidPaint)
    }

    private fun drawBlackhole(canvas: Canvas, frame: Bitmap) {
        val t = 1f - level.coerceIn(0f, 1f)
        val collapse = t * (0.65f + 0.35f * t)
        val scale = (1f - collapse).coerceAtLeast(0f)
        val swirl = 0.85f * smoothstep(0f, 0.85f, t)
        val brightness = 1f - smoothstep(0.68f, 0.98f, t)
        val w = width.toFloat()
        val h = height.toFloat()
        val anchorX = w
        val anchorY = h * powerButtonYFraction()
        canvas.save()
        canvas.translate(anchorX, anchorY)
        canvas.rotate(Math.toDegrees(swirl.toDouble()).toFloat())
        canvas.scale(scale, scale)
        canvas.translate(-anchorX, -anchorY)
        bitmapPaint.colorFilter = brightnessFilter(brightness)
        bitmapPaint.xfermode = null
        bitmapPaint.alpha = 255
        canvas.drawBitmap(frame, 0f, 0f, bitmapPaint)
        canvas.restore()

        val glow = 0.25f * sin(t * Math.PI).toFloat() *
            smoothstep(0f, 0.20f, t) * (1f - smoothstep(0.75f, 0.96f, t))
        if (glow > 0.01f && scale > 0f) {
            val radius = min(w, h) * 0.22f
            solidPaint.shader = RadialGradient(
                anchorX, anchorY, radius,
                Color.argb((glow * 255f).toInt().coerceIn(0, 255), 186, 214, 255),
                Color.TRANSPARENT,
                Shader.TileMode.CLAMP,
            )
            solidPaint.xfermode = null
            canvas.drawCircle(anchorX, anchorY, radius, solidPaint)
            solidPaint.shader = null
        }
    }

    // Level 1 is the picture and level 0 is black, matching ElectronBeam. These
    // effects grow out from the power button.
    private fun drawBurn(canvas: Canvas, frame: Bitmap) {
        val t = (1f - level).coerceIn(0f, 1f)
        val brightness = 1f - smoothstep(0.92f, 1f, t)
        if (brightness <= 0.001f) return
        canvas.drawBitmap(frame, 0f, 0f, bitmapPaint)
        val a = powerAnchor()
        val front = (-0.28f + 1.6f * t) * a.maxDist
        val outer = front + 0.05f * a.maxDist
        if (outer > 1f) {
            val accent = accentColor
            drawRadial(
                canvas, a.x, a.y,
                listOf(
                    0f to Color.BLACK,
                    (front - 0.42f * a.maxDist) to Color.BLACK,
                    (front - 0.08f * a.maxDist) to accent,
                    front to Color.rgb(255, 244, 220),
                    outer to Color.TRANSPARENT,
                ),
            )
        }
        if (brightness >= 0.999f) return
        solidPaint.shader = null
        solidPaint.xfermode = null
        solidPaint.style = Paint.Style.FILL
        solidPaint.color = Color.BLACK
        solidPaint.alpha = ((1f - brightness) * 255f).toInt().coerceIn(0, 255)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), solidPaint)
        solidPaint.alpha = 255
    }

    private fun drawParticle(canvas: Canvas, frame: Bitmap) {
        val t = (1f - level).coerceIn(0f, 1f)
        val brightness = 1f - smoothstep(0.97f, 1f, t)
        if (brightness <= 0.001f) return
        val a = powerAnchor()
        bitmapPaint.alpha = (brightness * 255f).toInt().coerceIn(0, 255)
        canvas.drawBitmap(frame, 0f, 0f, bitmapPaint)
        bitmapPaint.alpha = 255
        val eaten = ((t - 0.01f) / 0.62f).coerceAtLeast(0f) * a.maxDist
        val feather = 0.14f * a.maxDist
        if (eaten > 0f) {
            drawRadial(
                canvas, a.x, a.y,
                listOf(
                    0f to Color.BLACK,
                    eaten to Color.BLACK,
                    eaten + feather to Color.TRANSPARENT,
                ),
            )
        }
        // Coarser than the display shader so the preview stays cheap to draw.
        val grain = max(5f, a.minDim / 40f)
        val cols = ceil(width / grain).toInt()
        val rows = ceil(height / grain).toInt()
        val drift = 0.16f * a.minDim
        solidPaint.style = Paint.Style.FILL
        solidPaint.shader = null
        solidPaint.xfermode = null
        for (y in 0 until rows) {
            for (x in 0 until cols) {
                val cx = (x + 0.5f) * grain
                val cy = (y + 0.5f) * grain
                val dx = cx - a.x
                val dy = cy - a.y
                val dist = hypot(dx, dy)
                val rel = 0.01f + (dist / a.maxDist).coerceIn(0f, 1f) * 0.62f +
                    hash01(x, y, 3) * 0.15f
                val life = (t - rel) / PARTICLE_LIFE
                if (life < 0f || life >= 1f) continue
                val len = max(dist, 1f)
                var dirX = dx / len
                var dirY = dy / len - PARTICLE_LIFT
                val dirLen = max(hypot(dirX, dirY), 0.001f)
                dirX /= dirLen
                dirY /= dirLen
                val spin = (hash01(x, y, 19) - 0.5f) * 1.1f
                val turnX = dirX * cos(spin) - dirY * sin(spin)
                val turnY = dirX * sin(spin) + dirY * cos(spin)
                val travel = drift * (0.35f + 0.9f * hash01(x, y, 73)) * life * (0.3f + 0.7f * life)
                val wobble = sin(life * 9f + hash01(x, y, 19) * 6.2832f) * grain * 1.5f * life
                val px = cx + turnX * travel - turnY * wobble
                val py = cy + turnY * travel + turnX * wobble
                val pixel = sample(frame, cx, cy)
                val gray = (luma(pixel) * 1.3f * 255f).toInt().coerceIn(0, 255)
                val mix = 0.4f + 0.4f * life
                val alpha = ((1f - life).pow(0.9f) * brightness * 255f).toInt().coerceIn(0, 255)
                if (alpha < 4) continue
                solidPaint.color = Color.argb(
                    alpha,
                    mixChannel(Color.red(pixel), gray, mix),
                    mixChannel(Color.green(pixel), gray, mix),
                    mixChannel(Color.blue(pixel), gray, mix),
                )
                canvas.drawCircle(px, py, max(1f, grain * (1f - 0.5f * life) * 0.42f), solidPaint)
            }
        }
    }

    private fun drawShatter(canvas: Canvas, frame: Bitmap) {
        val t = (1f - level).coerceIn(0f, 1f)
        val pieces = shards()
        val a = powerAnchor()
        canvas.drawBitmap(frame, 0f, 0f, bitmapPaint)
        solidPaint.style = Paint.Style.FILL
        solidPaint.shader = null
        solidPaint.xfermode = null
        solidPaint.color = Color.BLACK
        solidPaint.alpha = 255
        for (piece in pieces) {
            if (shardProgress(t, piece) > 0f) {
                canvas.drawPath(piece.path, solidPaint)
            }
        }
        for (piece in pieces) {
            val progress = shardProgress(t, piece)
            val crack = smoothstep(piece.distance * 0.35f, piece.distance * 0.35f + 0.1f, t) *
                (1f - progress)
            if (progress > 0f) {
                val scale = 1f - 0.55f * progress
                val shade = (1f - progress) * (1f - 0.25f * progress)
                if (scale > 0.01f && shade > 0.01f) {
                    val awayX = piece.cx - a.x
                    val awayY = piece.cy - a.y
                    val away = hypot(awayX, awayY).coerceAtLeast(0.001f)
                    val push = a.minDim * (0.03f + 0.12f * piece.rand1) * progress
                    val turn = (piece.rand1 - 0.5f) * 3f * progress * progress
                    canvas.save()
                    canvas.translate(awayX / away * push, awayY / away * push)
                    canvas.translate(piece.cx, piece.cy)
                    canvas.rotate(Math.toDegrees(turn.toDouble()).toFloat())
                    canvas.scale(scale, scale)
                    canvas.translate(-piece.cx, -piece.cy)
                    canvas.clipPath(piece.path)
                    bitmapPaint.alpha = (shade * 255f).toInt().coerceIn(0, 255)
                    canvas.drawBitmap(frame, 0f, 0f, bitmapPaint)
                    if (crack > 0.02f) {
                        strokeCrack(canvas, piece.path, crack, a.minDim)
                    }
                    canvas.restore()
                }
            } else if (crack > 0.02f) {
                strokeCrack(canvas, piece.path, crack, a.minDim)
            }
        }
        bitmapPaint.alpha = 255
        solidPaint.style = Paint.Style.FILL
        solidPaint.alpha = 255
    }

    private fun drawNeon(canvas: Canvas, frame: Bitmap) {
        val t = (1f - level).coerceIn(0f, 1f)
        canvas.drawBitmap(frame, 0f, 0f, bitmapPaint)
        if (t <= 0.001f) return
        val a = powerAnchor()
        val outer = (t / 0.35f) * a.maxDist
        if (outer <= 1f) return
        val solidR = ((t - 0.26f) / 0.35f) * a.maxDist
        if (solidR > 1f) {
            drawRadial(
                canvas, a.x, a.y,
                listOf(
                    0f to Color.BLACK,
                    solidR to Color.BLACK,
                    outer to Color.TRANSPARENT,
                ),
            )
            val flicker = 0.85f + 0.15f * sin(t * 40f)
            solidPaint.style = Paint.Style.STROKE
            solidPaint.shader = null
            solidPaint.xfermode = null
            solidPaint.strokeWidth = a.minDim * 0.055f
            solidPaint.color = accentColor
            solidPaint.alpha = (flicker * 190f).toInt().coerceIn(0, 255)
            canvas.drawCircle(a.x, a.y, solidR, solidPaint)
            solidPaint.strokeWidth = max(1.5f, a.minDim * 0.012f)
            solidPaint.color = Color.WHITE
            solidPaint.alpha = (flicker * 230f).toInt().coerceIn(0, 255)
            canvas.drawCircle(a.x, a.y, solidR, solidPaint)
            solidPaint.style = Paint.Style.FILL
            solidPaint.alpha = 255
        } else {
            val cover = smoothstep(0f, 0.4f, (t / 0.65f).coerceIn(0f, 1f))
            if (cover <= 0.001f) return
            drawRadial(
                canvas, a.x, a.y,
                listOf(
                    0f to Color.argb((cover * 255f).toInt(), 0, 0, 0),
                    outer to Color.TRANSPARENT,
                ),
            )
        }
    }

    private fun drawHalftone(canvas: Canvas, frame: Bitmap) {
        val t = (1f - level).coerceIn(0f, 1f)
        canvas.drawBitmap(frame, 0f, 0f, bitmapPaint)
        if (t <= 0.001f) return
        val a = powerAnchor()
        val spread = (t / 0.4f) * a.maxDist
        if (spread <= 1f) return
        val done = ((t - 0.18f) / 0.4f) * a.maxDist
        drawRadial(
            canvas, a.x, a.y,
            listOf(
                0f to Color.BLACK,
                done.coerceAtLeast(0f) to Color.BLACK,
                spread to Color.TRANSPARENT,
            ),
        )
        val cell = max(8f, a.minDim / 28f)
        val cols = ceil(width / (cell * 0.8660254f)).toInt() + 3
        val rows = ceil(height / (cell * 0.8660254f)).toInt() + 3
        val accent = accentColor
        solidPaint.style = Paint.Style.FILL
        solidPaint.shader = null
        solidPaint.xfermode = null
        for (iy in -2..rows) {
            for (ix in -2..cols) {
                val cx = (0.8660254f * ix - 0.5f * iy) * cell
                val cy = (0.5f * ix + 0.8660254f * iy) * cell
                if (cx < -cell || cy < -cell || cx > width + cell || cy > height + cell) continue
                val rn = hypot(cx - a.x, cy - a.y) / a.maxDist
                val lt = ((t - rn * 0.4f) / 0.6f).coerceIn(0f, 1f)
                if (lt <= 0f || lt >= 1f) continue
                val pixel = sample(frame, cx, cy)
                val tone = luma(pixel)
                val radius = (0.15f + 0.85f * sqrt(tone)) * 0.62f *
                    (1f - smoothstep(0.35f, 1f, lt)) * cell
                if (radius < 0.5f) continue
                val fade = smoothstep(0f, 0.3f, lt) * (1f - smoothstep(0.85f, 1f, lt))
                val alpha = (fade * 255f).toInt().coerceIn(0, 255)
                if (alpha < 4) continue
                solidPaint.color = Color.argb(alpha, halftoneChannel(pixel, tone, accent, 0),
                    halftoneChannel(pixel, tone, accent, 1),
                    halftoneChannel(pixel, tone, accent, 2))
                canvas.drawCircle(cx, cy, radius, solidPaint)
            }
        }
    }

    private fun drawFlash(canvas: Canvas, frame: Bitmap) {
        val t = (1f - level).coerceIn(0f, 1f)
        canvas.drawBitmap(frame, 0f, 0f, bitmapPaint)
        if (t <= 0.001f) return
        val a = powerAnchor()
        val accent = accentColor
        fun radiusAt(lt: Float) = ((t - lt * 0.7f) / 0.3f) * a.maxDist
        val outer = radiusAt(0f)
        if (outer <= 1f) return
        val samples = ArrayList<Pair<Float, Int>>(6)
        samples.add(0f to flashTone((t / 0.7f).coerceIn(0f, 1f), accent))
        for (lt in floatArrayOf(0.85f, 0.6f, 0.35f, 0.15f)) {
            val r = radiusAt(lt)
            if (r > 0f) samples.add(r to flashTone(lt, accent))
        }
        samples.add(outer to Color.TRANSPARENT)
        drawRadial(canvas, a.x, a.y, samples)
        val pop = sin((t / 0.6f).coerceIn(0f, 1f) * Math.PI.toFloat())
        if (pop <= 0.03f) return
        val glow = a.minDim * 0.5f
        solidPaint.shader = RadialGradient(
            a.x, a.y, glow,
            Color.argb(
                (pop * 140f).toInt().coerceIn(0, 255),
                Color.red(accent), Color.green(accent), Color.blue(accent),
            ),
            Color.TRANSPARENT,
            Shader.TileMode.CLAMP,
        )
        solidPaint.xfermode = addMode
        solidPaint.style = Paint.Style.FILL
        canvas.drawCircle(a.x, a.y, glow, solidPaint)
        solidPaint.xfermode = null
        solidPaint.shader = null
    }

    private fun drawThermal(canvas: Canvas, frame: Bitmap) {
        val t = (1f - level).coerceIn(0f, 1f)
        canvas.drawBitmap(frame, 0f, 0f, bitmapPaint)
        if (t <= 0.001f) return
        val a = powerAnchor()
        val outer = (t / 0.3f) * a.maxDist
        if (outer <= 1f) return
        val hotR = ((t - 0.21f) / 0.3f) * a.maxDist
        val heat = thermalOf(frame)
        if (heat != null) {
            val layer = canvas.saveLayer(0f, 0f, width.toFloat(), height.toFloat(), null)
            canvas.drawBitmap(heat, 0f, 0f, bitmapPaint)
            val radius = outer.coerceAtLeast(1f)
            solidPaint.style = Paint.Style.FILL
            solidPaint.alpha = 255
            if (hotR <= 0f) {
                val cover = smoothstep(0f, 0.3f, (t / 0.7f).coerceIn(0f, 1f))
                solidPaint.shader = RadialGradient(
                    a.x, a.y, radius,
                    Color.argb((cover * 255f).toInt().coerceIn(0, 255), 255, 255, 255),
                    Color.TRANSPARENT,
                    Shader.TileMode.CLAMP,
                )
            } else {
                val mid = (hotR / radius).coerceIn(0.001f, 0.999f)
                solidPaint.shader = RadialGradient(
                    a.x, a.y, radius,
                    intArrayOf(Color.BLACK, Color.BLACK, Color.TRANSPARENT),
                    floatArrayOf(0f, mid, 1f),
                    Shader.TileMode.CLAMP,
                )
            }
            solidPaint.xfermode = dstIn
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), solidPaint)
            solidPaint.xfermode = null
            solidPaint.shader = null
            canvas.restoreToCount(layer)
        }
        val coolR = ((t - 0.175f) / 0.3f) * a.maxDist
        if (coolR <= 1f) return
        val cool = smoothstep(0.25f, 1f, (t / 0.7f).coerceIn(0f, 1f))
        if (cool <= 0.001f) return
        solidPaint.shader = RadialGradient(
            a.x, a.y, coolR,
            Color.argb((cool * 255f).toInt(), 0, 0, 0),
            Color.TRANSPARENT,
            Shader.TileMode.CLAMP,
        )
        solidPaint.xfermode = null
        solidPaint.style = Paint.Style.FILL
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), solidPaint)
        solidPaint.shader = null
    }

    private fun drawPeel(canvas: Canvas, frame: Bitmap) {
        val t = (1f - level).coerceIn(0f, 1f)
        val w = width.toFloat()
        val h = height.toFloat()
        val anchorY = h * powerButtonYFraction()
        val cornerX = w
        val cornerY = if (anchorY < h * 0.5f) 0f else h
        val dx = -w
        val dy = if (cornerY == 0f) h else -h
        val span = hypot(dx, dy).coerceAtLeast(1f)
        val dirX = dx / span
        val dirY = dy / span
        val radius = max(2f, 0.07f * min(w, h).coerceAtLeast(1f))
        val start = -2.5f * radius - 1f
        val front = start + (span + radius + 1f - start) * t
        canvas.drawBitmap(frame, 0f, 0f, bitmapPaint)

        val angle = Math.toDegrees(atan2(dirY.toDouble(), dirX.toDouble())).toFloat()
        val extent = hypot(w, h) * 2f
        canvas.save()
        canvas.translate(cornerX, cornerY)
        canvas.rotate(angle)
        solidPaint.shader = null
        solidPaint.xfermode = null
        solidPaint.style = Paint.Style.FILL
        solidPaint.color = Color.BLACK
        solidPaint.alpha = 255
        canvas.drawRect(-extent, -extent, front - radius, extent, solidPaint)
        solidPaint.shader = LinearGradient(
            front + radius, 0f, front + radius * 2.5f, 0f,
            Color.argb(120, 0, 0, 0), Color.TRANSPARENT, Shader.TileMode.CLAMP,
        )
        canvas.drawRect(front + radius, -extent, front + radius * 2.5f, extent, solidPaint)
        solidPaint.shader = null

        canvas.save()
        canvas.clipRect(front - radius, -extent, front + radius, extent)
        canvas.translate(front, 0f)
        canvas.scale(-1f, 1f)
        canvas.translate(-front, 0f)
        canvas.rotate(-angle)
        canvas.translate(-cornerX, -cornerY)
        bitmapPaint.colorFilter = brightnessFilter(0.72f)
        canvas.drawBitmap(frame, 0f, 0f, bitmapPaint)
        bitmapPaint.colorFilter = null
        canvas.restore()

        val accent = accentColor
        solidPaint.shader = LinearGradient(
            front - radius, 0f, front + radius, 0f,
            intArrayOf(
                Color.argb(180, 0, 0, 0),
                Color.argb(50, Color.red(accent), Color.green(accent), Color.blue(accent)),
                Color.argb(170, 0, 0, 0),
            ),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(front - radius, -extent, front + radius, extent, solidPaint)
        solidPaint.shader = null
        canvas.restore()
    }

    private fun drawRipple(canvas: Canvas, frame: Bitmap) {
        val t = (1f - level).coerceIn(0f, 1f)
        canvas.drawBitmap(frame, 0f, 0f, bitmapPaint)
        if (t <= 0.001f) return
        val a = powerAnchor()
        val frontN = t * 1.6f
        val front = frontN * a.maxDist
        val sink = (frontN - 0.5f).coerceAtLeast(0f) * a.maxDist
        if (front > 1f) {
            drawRadial(
                canvas, a.x, a.y,
                listOf(
                    0f to Color.BLACK,
                    sink to Color.BLACK,
                    front to Color.TRANSPARENT,
                ),
            )
        }
        val accent = accentColor
        val spacing = (Math.PI.toFloat() * 2f / 46f) * a.maxDist
        solidPaint.style = Paint.Style.STROKE
        solidPaint.shader = null
        solidPaint.xfermode = null
        var radius = front - spacing * 0.25f
        var band = 0
        while (band < 5 && radius > sink) {
            val falloff = exp(-(front - radius) / a.maxDist * 3f) *
                smoothstep(0f, 0.04f, (front - radius) / a.maxDist)
            val alpha = (falloff * 0.45f * 255f).toInt().coerceIn(0, 255)
            if (alpha >= 4) {
                solidPaint.strokeWidth = max(2f, a.minDim * 0.02f)
                solidPaint.color = Color.argb(
                    (alpha * 0.7f).toInt().coerceIn(0, 255),
                    Color.red(accent), Color.green(accent), Color.blue(accent),
                )
                canvas.drawCircle(a.x, a.y, radius, solidPaint)
                solidPaint.strokeWidth = max(1.5f, a.minDim * 0.01f)
                solidPaint.color = Color.argb(alpha, 255, 255, 255)
                canvas.drawCircle(a.x, a.y, radius, solidPaint)
            }
            radius -= spacing
            band++
        }
        solidPaint.style = Paint.Style.FILL
        solidPaint.alpha = 255
    }

    private fun drawRadial(canvas: Canvas, cx: Float, cy: Float, samples: List<Pair<Float, Int>>) {
        if (samples.size < 2) return
        val ordered = samples.sortedBy { it.first }
        val radius = ordered.last().first
        if (radius <= 1f) return
        val colors = ArrayList<Int>(ordered.size)
        val stops = ArrayList<Float>(ordered.size)
        var previous = -1f
        for (i in ordered.indices) {
            val last = i == ordered.lastIndex
            var stop = (ordered[i].first.coerceAtLeast(0f) / radius).coerceIn(0f, 1f)
            if (last) {
                stop = 1f
            } else if (stop <= previous) {
                stop = (previous + 0.012f).coerceAtMost(0.98f)
            }
            if (!last && (stop <= previous || stop >= 1f)) continue
            colors.add(ordered[i].second)
            stops.add(stop)
            previous = stop
        }
        if (colors.size < 2) return
        for (i in 1 until stops.size) {
            if (stops[i] <= stops[i - 1]) return
        }
        solidPaint.shader = RadialGradient(
            cx, cy, radius, colors.toIntArray(), stops.toFloatArray(), Shader.TileMode.CLAMP,
        )
        solidPaint.style = Paint.Style.FILL
        solidPaint.xfermode = null
        solidPaint.alpha = 255
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), solidPaint)
        solidPaint.shader = null
    }

    private fun strokeCrack(canvas: Canvas, path: Path, crack: Float, minDim: Float) {
        solidPaint.style = Paint.Style.STROKE
        solidPaint.shader = null
        solidPaint.xfermode = null
        solidPaint.strokeWidth = max(1f, minDim * 0.007f)
        solidPaint.color = accentColor
        solidPaint.alpha = (crack * 0.4f * 255f).toInt().coerceIn(0, 255)
        canvas.drawPath(path, solidPaint)
        solidPaint.strokeWidth = max(1f, minDim * 0.0035f)
        solidPaint.color = Color.WHITE
        solidPaint.alpha = (crack * 0.9f * 255f).toInt().coerceIn(0, 255)
        canvas.drawPath(path, solidPaint)
        solidPaint.style = Paint.Style.FILL
    }

    private fun shards(): List<Shard> {
        if (shardWidth != width || shardHeight != height || shards.isEmpty()) {
            shards = buildShards()
            shardWidth = width
            shardHeight = height
        }
        return shards
    }

    private fun buildShards(): List<Shard> {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return emptyList()
        val anchorY = h * powerButtonYFraction()
        val sectors = 12
        val rings = 2
        val farthest = hypot(w, max(anchorY, h - anchorY)).coerceAtLeast(1f)
        val vx = FloatArray((rings + 1) * sectors)
        val vy = FloatArray((rings + 1) * sectors)
        for (k in 1..rings) {
            for (j in 0 until sectors) {
                val outer = k == rings
                val angleJitter = if (outer) 0f else (hash01(k, j, 1) - 0.5f) * 0.6f
                val radius = if (outer) {
                    1.25f * farthest
                } else {
                    (k.toFloat() / rings).pow(1.6f) *
                        (1f + (hash01(k, j, 2) - 0.5f) * 0.16f) * farthest
                }
                val angle = (j + angleJitter) * (Math.PI * 2.0 / sectors)
                vx[k * sectors + j] = w + radius * cos(angle).toFloat()
                vy[k * sectors + j] = anchorY + radius * sin(angle).toFloat()
            }
        }
        val result = ArrayList<Shard>(sectors * (2 * rings - 1))
        var index = 0
        fun add(ax: Float, ay: Float, bx: Float, by: Float, tx: Float, ty: Float) {
            val path = Path()
            path.moveTo(ax, ay)
            path.lineTo(bx, by)
            path.lineTo(tx, ty)
            path.close()
            val bounds = RectF()
            path.computeBounds(bounds, true)
            val pad = farthest * 0.2f
            val shard = index++
            if (bounds.right < -pad || bounds.bottom < -pad ||
                bounds.left > w + pad || bounds.top > h + pad
            ) {
                return
            }
            val mx = (ax + bx + tx) / 3f
            val my = (ay + by + ty) / 3f
            result.add(
                Shard(
                    path, mx, my,
                    (hypot(mx - w, my - anchorY) / farthest).coerceIn(0f, 1f),
                    hash01(shard, 7, 4), hash01(shard, 11, 5),
                ),
            )
        }
        for (j in 0 until sectors) {
            val b = sectors + j
            val c = sectors + (j + 1) % sectors
            add(w, anchorY, vx[b], vy[b], vx[c], vy[c])
        }
        for (k in 1 until rings) {
            for (j in 0 until sectors) {
                val a = k * sectors + j
                val b = k * sectors + (j + 1) % sectors
                val c = (k + 1) * sectors + (j + 1) % sectors
                val d = (k + 1) * sectors + j
                if (hash01(k, j, 3) < 0.5f) {
                    add(vx[a], vy[a], vx[b], vy[b], vx[c], vy[c])
                    add(vx[a], vy[a], vx[c], vy[c], vx[d], vy[d])
                } else {
                    add(vx[a], vy[a], vx[b], vy[b], vx[d], vy[d])
                    add(vx[b], vy[b], vx[c], vy[c], vx[d], vy[d])
                }
            }
        }
        return result
    }

    private fun thermalOf(frame: Bitmap): Bitmap? {
        val cached = thermal
        if (cached != null && !cached.isRecycled &&
            cached.width == frame.width && cached.height == frame.height
        ) {
            return cached
        }
        if (thermalBakingGeneration == thermalGeneration || frame.isRecycled) return null
        val source = try {
            frame.copy(Bitmap.Config.ARGB_8888, false)
        } catch (_: RuntimeException) {
            null
        } ?: return null
        val generation = thermalGeneration
        thermalBakingGeneration = generation
        wallpaperLoader.execute {
            val baked = try {
                bakeThermal(source)
            } catch (_: RuntimeException) {
                null
            }
            source.recycle()
            handler.post {
                if (generation != thermalGeneration || !isAttachedToWindow) {
                    baked?.recycle()
                    return@post
                }
                thermal?.recycle()
                thermal = baked
                invalidate()
            }
        }
        return null
    }

    private fun clearThermal() {
        thermalGeneration++
        thermal?.recycle()
        thermal = null
        sampleKey = null
        samplePixels = null
    }

    private fun powerAnchor(): Anchor {
        val w = width.toFloat()
        val h = height.toFloat()
        val y = h * powerButtonYFraction()
        val minDim = min(w, h).coerceAtLeast(1f)
        return Anchor(w, y, minDim, hypot(w, max(y, h - y)).coerceAtLeast(1f))
    }

    private fun resolveAccent(): Int {
        return try {
            context.getColor(android.R.color.system_accent1_500) or 0xFF000000.toInt()
        } catch (_: RuntimeException) {
            DEFAULT_ACCENT
        }
    }

    private fun sample(frame: Bitmap, x: Float, y: Float): Int {
        if (frame.width <= 0 || frame.height <= 0 || frame.isRecycled) return Color.BLACK
        val pixels = pixelsOf(frame) ?: return Color.BLACK
        val px = x.toInt().coerceIn(0, frame.width - 1)
        val py = y.toInt().coerceIn(0, frame.height - 1)
        return pixels[py * frame.width + px]
    }

    private fun pixelsOf(frame: Bitmap): IntArray? {
        if (sampleKey === frame) return samplePixels
        return try {
            val pixels = IntArray(frame.width * frame.height)
            frame.getPixels(pixels, 0, frame.width, 0, 0, frame.width, frame.height)
            samplePixels = pixels
            sampleKey = frame
            pixels
        } catch (_: RuntimeException) {
            samplePixels = null
            sampleKey = frame
            null
        }
    }

    private fun shardProgress(t: Float, piece: Shard): Float {
        return ((t - (0.12f + piece.distance * 0.38f + piece.rand0 * 0.1f)) / 0.4f)
            .coerceIn(0f, 1f)
    }

    private fun flashTone(lt: Float, accent: Int): Int {
        val accentMix = smoothstep(0.4f, 0.7f, lt)
        val fade = 1f - smoothstep(0.55f, 1f, lt)
        val cover = smoothstep(0f, 0.22f, lt)
        val r = (1f + (Color.red(accent) / 255f - 1f) * accentMix) * fade
        val g = (1f + (Color.green(accent) / 255f - 1f) * accentMix) * fade
        val b = (1f + (Color.blue(accent) / 255f - 1f) * accentMix) * fade
        return Color.argb(
            (cover * 255f).toInt().coerceIn(0, 255),
            (r * 255f).toInt().coerceIn(0, 255),
            (g * 255f).toInt().coerceIn(0, 255),
            (b * 255f).toInt().coerceIn(0, 255),
        )
    }

    private fun halftoneChannel(pixel: Int, tone: Float, accent: Int, channel: Int): Int {
        val scale = 0.35f + 0.9f * tone
        val accentChannel = when (channel) {
            0 -> Color.red(accent)
            1 -> Color.green(accent)
            else -> Color.blue(accent)
        }
        val source = when (channel) {
            0 -> Color.red(pixel)
            1 -> Color.green(pixel)
            else -> Color.blue(pixel)
        }
        return (source * 0.45f + accentChannel * scale * 0.55f).toInt().coerceIn(0, 255)
    }

    private fun mixChannel(source: Int, gray: Int, mix: Float): Int {
        return (source * (1f - mix) + gray * mix).toInt().coerceIn(0, 255)
    }

    private fun luma(color: Int): Float {
        return (Color.red(color) * 0.2126f + Color.green(color) * 0.7152f +
            Color.blue(color) * 0.0722f) / 255f
    }

    private class Anchor(
        val x: Float,
        val y: Float,
        val minDim: Float,
        val maxDist: Float,
    )

    private class Shard(
        val path: Path,
        val cx: Float,
        val cy: Float,
        val distance: Float,
        val rand0: Float,
        val rand1: Float,
    )

    private fun play() {
        handler.removeCallbacks(restart)
        playing = false
        animator.cancel()
        level = 1f
        playing = true
        animator.start()
    }

    private fun stop() {
        playing = false
        handler.removeCallbacks(restart)
        animator.cancel()
    }

    private fun readStyle(): Int {
        val value = Settings.System.getInt(
            context.contentResolver,
            Settings.System.SCREEN_OFF_ANIMATION,
            STYLE_FADE,
        )
        return if (value in STYLE_CRT..STYLE_RIPPLE) value else STYLE_FADE
    }

    /** Matches the power button drawn beside this preview. */
    private fun powerButtonYFraction(): Float {
        val screen = resources.getDimension(R.dimen.phone_preview_screen_height)
        val inset = resources.getDimension(R.dimen.edge_light_preview_shell_content_inset)
        val volume = resources.getDimension(R.dimen.phone_preview_hardware_volume_height)
        val powerDy = resources.getDimension(R.dimen.phone_preview_hardware_power_above_volume_dy)
        val power = resources.getDimension(R.dimen.phone_preview_hardware_power_height)
        val centerOnCard = screen / 2f - volume / 2f + powerDy + power / 2f
        val content = (screen - 2f * inset).coerceAtLeast(1f)
        return ((centerOnCard - inset) / content).coerceIn(0.05f, 0.95f)
    }

    private fun requestScene() {
        val w = width
        val h = height
        if (w <= 0 || h <= 0 || !isAttachedToWindow) {
            return
        }
        val wallpaperId = wallpaperId()
        if (scene != null && wallpaperId == loadedWallpaperId && w == loadedWidth && h == loadedHeight) {
            return
        }
        val generation = ++sceneGeneration
        closeWallpaperLayer()
        wallpaperLoader.execute {
            val prepared = try {
                prepareScene(w, h)
            } catch (_: Exception) {
                Prepared(createScene(w, h), captureLiveFrame = false)
            }
            handler.post {
                if (generation != sceneGeneration || !isAttachedToWindow || width != w || height != h) {
                    prepared.bitmap?.recycle()
                    return@post
                }
                scene?.recycle()
                scene = prepared.bitmap
                clearThermal()
                loadedWallpaperId = wallpaperId
                loadedWidth = w
                loadedHeight = h
                invalidate()
                if (prepared.captureLiveFrame) {
                    startLiveCapture(generation, w, h)
                }
            }
        }
    }

    private fun prepareScene(w: Int, h: Int): Prepared {
        val source = AboutHeaderWallpaper.loadLock(context)
        val drawable = source.drawable
        val bitmap = when (drawable) {
            is BitmapDrawable -> drawable.bitmap
                ?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }
                ?.let { bitmapToScene(it, w, h, owned = false) }
            is ColorDrawable -> colorScene(drawable.color, w, h)
            else -> null
        } ?: createScene(w, h)
        return Prepared(bitmap, source.captureLiveFrame)
    }

    private fun startLiveCapture(generation: Int, w: Int, h: Int) {
        val activity = AboutHeaderWallpaper.findActivity(context) ?: return
        closeWallpaperLayer()
        wallpaperLayer = AboutHeaderWallpaper.Layer(activity.window)
        scheduleCapture(generation, 0, w, h)
    }

    private fun scheduleCapture(generation: Int, attempt: Int, w: Int, h: Int) {
        handler.postDelayed({
            if (generation != sceneGeneration || !isAttachedToWindow) {
                return@postDelayed
            }
            wallpaperLoader.execute {
                val frame = AboutHeaderWallpaper.captureFrame()
                val next = frame?.let { bitmapToScene(it, w, h, owned = true) }
                handler.post {
                    if (generation != sceneGeneration || !isAttachedToWindow
                        || width != w || height != h
                    ) {
                        next?.recycle()
                        return@post
                    }
                    if (next != null) {
                        scene?.recycle()
                        scene = next
                        clearThermal()
                        invalidate()
                        closeWallpaperLayer()
                    } else if (attempt + 1 < CAPTURE_ATTEMPTS) {
                        scheduleCapture(generation, attempt + 1, w, h)
                    } else {
                        closeWallpaperLayer()
                    }
                }
            }
        }, CAPTURE_INTERVAL_MS)
    }

    private fun closeWallpaperLayer() {
        wallpaperLayer?.close()
        wallpaperLayer = null
    }

    private fun colorScene(color: Int, w: Int, h: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).drawColor(color)
        return bitmap
    }

    private fun bitmapToScene(source: Bitmap, w: Int, h: Int, owned: Boolean): Bitmap? {
        var working = source
        var workingOwned = owned
        if (working.config == Bitmap.Config.HARDWARE) {
            val copy = working.copy(Bitmap.Config.ARGB_8888, false)
            if (workingOwned) {
                working.recycle()
            }
            if (copy == null) {
                return null
            }
            working = copy
            workingOwned = true
        }
        val cropped = centerCrop(working, w, h)
        if (workingOwned && working !== cropped) {
            working.recycle()
        }
        return cropped
    }

    private data class Prepared(val bitmap: Bitmap?, val captureLiveFrame: Boolean)

    /** Lock wallpaper when one is set, otherwise the home wallpaper. */
    private fun wallpaperId(): Int {
        return try {
            val lock = wallpaperManager.getWallpaperId(WallpaperManager.FLAG_LOCK)
            if (lock >= 0) lock else wallpaperManager.getWallpaperId(WallpaperManager.FLAG_SYSTEM)
        } catch (_: RuntimeException) {
            -1
        }
    }

    private fun centerCrop(source: Bitmap, w: Int, h: Int): Bitmap {
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val scale = max(w.toFloat() / source.width, h.toFloat() / source.height)
        val drawnW = source.width * scale
        val drawnH = source.height * scale
        val dest = RectF(
            (w - drawnW) / 2f,
            (h - drawnH) / 2f,
            (w + drawnW) / 2f,
            (h + drawnH) / 2f,
        )
        Canvas(out).drawBitmap(source, null, dest, cropPaint)
        return out
    }

    private fun createScene(w: Int, h: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.shader = LinearGradient(
            0f, 0f, 0f, h.toFloat(),
            Color.parseColor("#1A3A6E"),
            Color.parseColor("#E36B2C"),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
        paint.shader = null
        paint.color = Color.parseColor("#FFD56A")
        canvas.drawCircle(w * 0.74f, h * 0.16f, w * 0.11f, paint)

        paint.color = Color.parseColor("#2F6D4F")
        val hill = Path()
        hill.moveTo(0f, h * 0.78f)
        hill.quadTo(w * 0.45f, h * 0.60f, w.toFloat(), h * 0.82f)
        hill.lineTo(w.toFloat(), h.toFloat())
        hill.lineTo(0f, h.toFloat())
        hill.close()
        canvas.drawPath(hill, paint)

        paint.color = Color.WHITE
        paint.textAlign = Paint.Align.CENTER
        paint.typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
        paint.textSize = h * 0.12f
        canvas.drawText("9:41", w / 2f, h * 0.42f, paint)

        paint.color = Color.argb(220, 255, 255, 255)
        val card = RectF()
        card.set(w * 0.08f, h * 0.52f, w * 0.92f, h * 0.64f)
        canvas.drawRoundRect(card, w * 0.045f, w * 0.045f, paint)
        paint.color = Color.parseColor("#3DDC84")
        canvas.drawCircle(w * 0.18f, h * 0.58f, w * 0.035f, paint)

        paint.color = Color.argb(220, 255, 255, 255)
        card.set(w * 0.08f, h * 0.68f, w * 0.92f, h * 0.80f)
        canvas.drawRoundRect(card, w * 0.045f, w * 0.045f, paint)
        paint.color = Color.parseColor("#4C8DFF")
        canvas.drawCircle(w * 0.18f, h * 0.74f, w * 0.035f, paint)
        return bitmap
    }

    private fun brightnessFilter(brightness: Float, saturation: Float = 1f): ColorMatrixColorFilter {
        val matrix = ColorMatrix()
        matrix.setSaturation(saturation)
        val scale = brightness.coerceIn(0f, 1f)
        matrix.postConcat(
            ColorMatrix(
                floatArrayOf(
                    scale, 0f, 0f, 0f, 0f,
                    0f, scale, 0f, 0f, 0f,
                    0f, 0f, scale, 0f, 0f,
                    0f, 0f, 0f, 1f, 0f,
                ),
            ),
        )
        return ColorMatrixColorFilter(matrix)
    }

    companion object {
        private const val STYLE_FADE = 0
        private const val STYLE_CRT = 1
        private const val STYLE_SCALE = 2
        private const val STYLE_IRIS = 3
        private const val STYLE_DESATURATE = 4
        private const val STYLE_SHUTTER = 5
        private const val STYLE_BLACKHOLE = 6
        private const val STYLE_BURN = 7
        private const val STYLE_PARTICLE = 8
        private const val STYLE_SHATTER = 9
        private const val STYLE_NEON = 10
        private const val STYLE_HALFTONE = 11
        private const val STYLE_FLASH = 12
        private const val STYLE_THERMAL = 13
        private const val STYLE_PEEL = 14
        private const val STYLE_RIPPLE = 15

        private val DEFAULT_ACCENT = Color.rgb(255, 110, 64)
        private const val PARTICLE_LIFE = 0.22f
        private const val PARTICLE_LIFT = 0.7f

        private const val HSTRETCH_DURATION = 0.5f
        private const val VSTRETCH_DURATION = 1f - HSTRETCH_DURATION
        private const val DESATURATE_SATURATION_END = 0.35f
        private const val DESATURATE_FADE_START = 0.65f
        private const val IRIS_FEATHER_FRACTION = 0.03f
        private const val SHUTTER_MIN_BRIGHTNESS = 0.6f

        private const val PLAY_MS = 1650L
        private const val HOLD_OFF_MS = 450L
        private const val HOLD_ON_FRACTION = 0.15f

        private const val CAPTURE_ATTEMPTS = 20
        private const val CAPTURE_INTERVAL_MS = 150L

        private val wallpaperLoader = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "ScreenOffWallpaper").apply { isDaemon = true }
        }
        private val cropPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

        private fun channelFilter(
            keepRed: Boolean = false,
            keepGreen: Boolean = false,
            keepBlue: Boolean = false,
        ): ColorMatrixColorFilter {
            val r = if (keepRed) 1f else 0f
            val g = if (keepGreen) 1f else 0f
            val b = if (keepBlue) 1f else 0f
            return ColorMatrixColorFilter(
                ColorMatrix(
                    floatArrayOf(
                        r, 0f, 0f, 0f, 0f,
                        0f, g, 0f, 0f, 0f,
                        0f, 0f, b, 0f, 0f,
                        0f, 0f, 0f, 1f, 0f,
                    ),
                ),
            )
        }

        private fun scurve(value: Float, s: Float): Float {
            val y = sigmoid(value - 0.5f, s) - 0.5f
            val v = sigmoid(0.5f, s) - 0.5f
            return y / v * 0.5f + 0.5f
        }

        private fun sigmoid(x: Float, s: Float): Float {
            return 1f / (1f + exp(-x * s))
        }

        private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
            val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }

        private fun hash01(a: Int, b: Int, c: Int): Float {
            var h = a * 73856093 xor b * 19349663 xor c * 83492791
            h = h xor (h ushr 13)
            h *= 0x5bd1e995
            h = h xor (h ushr 15)
            return (h and 0xFFFFFF) / 16777216f
        }

        private fun bakeThermal(source: Bitmap): Bitmap? {
            val w = source.width
            val h = source.height
            if (w <= 0 || h <= 0 || source.isRecycled) return null
            val pixels = IntArray(w * h)
            source.getPixels(pixels, 0, w, 0, 0, w, h)
            for (i in pixels.indices) {
                val color = pixels[i]
                val tone = (Color.red(color) * 0.2126f + Color.green(color) * 0.7152f +
                    Color.blue(color) * 0.0722f) / 255f
                pixels[i] = thermalColor((tone * 0.85f + 0.15f).coerceIn(0f, 1f))
            }
            val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            out.setPixels(pixels, 0, w, 0, 0, w, h)
            return out
        }

        private fun thermalColor(heat: Float): Int {
            val h = heat.coerceIn(0f, 1f)
            var r = 0f
            var g = 0f
            var b = 0f
            fun mix(targetR: Float, targetG: Float, targetB: Float, amount: Float) {
                r += (targetR - r) * amount
                g += (targetG - g) * amount
                b += (targetB - b) * amount
            }
            mix(0.32f, 0f, 0.45f, smoothstep(0f, 0.2f, h))
            mix(0.85f, 0.05f, 0.25f, smoothstep(0.2f, 0.45f, h))
            mix(1f, 0.5f, 0f, smoothstep(0.45f, 0.7f, h))
            mix(1f, 0.92f, 0.3f, smoothstep(0.7f, 0.88f, h))
            mix(1f, 1f, 1f, smoothstep(0.88f, 1f, h))
            return Color.rgb(
                (r * 255f).toInt().coerceIn(0, 255),
                (g * 255f).toInt().coerceIn(0, 255),
                (b * 255f).toInt().coerceIn(0, 255),
            )
        }
    }
}
