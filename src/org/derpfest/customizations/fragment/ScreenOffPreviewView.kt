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

import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Loops a stand-in of the screen-off animation selected in
 * [Settings.System.SCREEN_OFF_ANIMATION]. Modes and timing follow the display
 * service: ColorFade, CRT, scale, iris, desaturate, shutter, and blackhole.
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
            loadedWallpaperId = Int.MIN_VALUE
        }
        requestScene()
    }

    override fun onDraw(canvas: Canvas) {
        val frame = scene ?: return
        canvas.drawColor(Color.BLACK)
        when (style) {
            STYLE_CRT -> drawCrt(canvas, frame)
            STYLE_SCALE -> drawScaled(canvas, frame)
            STYLE_IRIS -> drawIris(canvas, frame)
            STYLE_DESATURATE -> drawDesaturate(canvas, frame)
            STYLE_SHUTTER -> drawShutter(canvas, frame)
            STYLE_BLACKHOLE -> drawBlackhole(canvas, frame)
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
        return when (value) {
            STYLE_CRT, STYLE_SCALE, STYLE_IRIS, STYLE_DESATURATE, STYLE_SHUTTER, STYLE_BLACKHOLE ->
                value
            else -> STYLE_FADE
        }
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
    }
}
