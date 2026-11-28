package com.negativeshowtaps.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.TouchInteractionController
import android.animation.ValueAnimator
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.animation.DecelerateInterpolator
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import java.lang.ref.WeakReference
import kotlin.math.roundToInt

/**
 * Shared preference + live controller bridge between MainActivity and TouchOverlayService.
 */
object OverlayPreferences {
    private const val PREFS_NAME = "negative_show_taps_prefs"
    const val KEY_ENABLED = "service_enabled"
    const val KEY_HIGH_CONTRAST = "high_contrast_mode"
    const val KEY_RADIUS_DP = "circle_radius_dp"
    const val KEY_ALPHA_PERCENT = "circle_alpha_percent"

    const val DEFAULT_RADIUS_DP = 40f
    const val DEFAULT_ALPHA_PERCENT = 85

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isServiceEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, false)

    fun setServiceEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun isHighContrastMode(context: Context): Boolean =
        prefs(context).getBoolean(KEY_HIGH_CONTRAST, false)

    fun setHighContrastMode(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_HIGH_CONTRAST, enabled).apply()
    }

    fun getRadiusDp(context: Context): Float =
        prefs(context).getFloat(KEY_RADIUS_DP, DEFAULT_RADIUS_DP)

    fun setRadiusDp(context: Context, radiusDp: Float) {
        prefs(context).edit().putFloat(KEY_RADIUS_DP, radiusDp).apply()
    }

    fun getAlphaPercent(context: Context): Int =
        prefs(context).getInt(KEY_ALPHA_PERCENT, DEFAULT_ALPHA_PERCENT)

    fun setAlphaPercent(context: Context, alphaPercent: Int) {
        prefs(context).edit().putInt(KEY_ALPHA_PERCENT, alphaPercent).apply()
    }
}

class TouchOverlayService : AccessibilityService(),
    SharedPreferences.OnSharedPreferenceChangeListener {

    companion object {
        const val ACTION_START_PROJECTION = "com.negativeshowtaps.app.ACTION_START_PROJECTION"
        const val ACTION_STOP_PROJECTION = "com.negativeshowtaps.app.ACTION_STOP_PROJECTION"
        const val ACTION_REFRESH_CONFIG = "com.negativeshowtaps.app.ACTION_REFRESH_CONFIG"

        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        private const val NOTIFICATION_CHANNEL_ID = "negative_show_taps_capture"
        private const val NOTIFICATION_ID = 4041
        private const val SAMPLE_THROTTLE_MS = 24L

        private var instanceRef: WeakReference<TouchOverlayService>? = null

        fun isAccessibilityServiceRunning(): Boolean = instanceRef?.get() != null

        fun hasActiveMediaProjection(): Boolean = instanceRef?.get()?.mediaProjection != null
    }

    private lateinit var windowManager: WindowManager
    private lateinit var projectionManager: MediaProjectionManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var indicatorView: TouchIndicatorView? = null
    private var outsideTouchSensorView: View? = null

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var screenWidth = 1080
    private var screenHeight = 1920
    private var screenDensityDpi = DisplayMetrics.DENSITY_HIGH
    private var lastSampleTimestampMs = 0L

    private var isServiceEnabled = false
    private var isHighContrastMode = false

    override fun onCreate() {
        super.onCreate()
        instanceRef = WeakReference(this)
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        updateDisplayMetrics()

        getSharedPreferences("negative_show_taps_prefs", Context.MODE_PRIVATE)
            .registerOnSharedPreferenceChangeListener(this)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instanceRef = WeakReference(this)
        updateDisplayMetrics()

        // Configure API 33 delegating touch inspection so single-finger taps pass straight through
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            setupApi33TouchController()
        } else {
            // On Android 11-12, ensure normal touch passthrough stays intact without TalkBack lock-in
            serviceInfo = serviceInfo?.apply {
                flags = flags and AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE.inv()
            }
        }

        loadConfigAndSyncOverlays()
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun setupApi33TouchController() {
        // Enable TouchExploration flag only with immediate requestDelegating() so apps receive normal taps
        serviceInfo = serviceInfo?.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE
        }
        val controller = getTouchInteractionController(Display.DEFAULT_DISPLAY)
        controller.registerCallback(mainExecutor, object : TouchInteractionController.Callback {
            override fun onMotionEvent(event: MotionEvent) {
                if (!isServiceEnabled) return
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN,
                    MotionEvent.ACTION_POINTER_DOWN -> {
                        // Immediately delegate so user touches are never blocked or converted into TalkBack gestures
                        if (controller.state == TouchInteractionController.STATE_TOUCH_INTERACTING) {
                            controller.requestDelegating()
                        }
                        handleTouchDownOrMove(event.rawX, event.rawY)
                    }
                    MotionEvent.ACTION_MOVE -> {
                        handleTouchDownOrMove(event.rawX, event.rawY)
                    }
                    MotionEvent.ACTION_UP,
                    MotionEvent.ACTION_CANCEL -> {
                        handleTouchUp()
                    }
                }
            }

            override fun onStateChanged(state: Int) {
                if (state == TouchInteractionController.STATE_TOUCH_INTERACTING) {
                    controller.requestDelegating()
                } else if (state == TouchInteractionController.STATE_CLEAR) {
                    handleTouchUp()
                }
            }
        })
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_PROJECTION -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                if (resultCode == Activity.RESULT_OK && resultData != null) {
                    promoteToForeground()
                    startMediaProjection(resultCode, resultData)
                }
            }
            ACTION_STOP_PROJECTION -> {
                stopMediaProjection()
                stopForeground(STOP_FOREGROUND_REMOVE)
            }
            ACTION_REFRESH_CONFIG -> {
                loadConfigAndSyncOverlays()
            }
        }
        return START_STICKY
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!isServiceEnabled || event == null) return
        // Provide fallback pulse feedback when accessibility interaction starts/ends on API 30-32
        if (event.eventType == AccessibilityEvent.TYPE_TOUCH_INTERACTION_END) {
            handleTouchUp()
        }
    }

    override fun onInterrupt() {
        handleTouchUp()
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        loadConfigAndSyncOverlays()
    }

    private fun loadConfigAndSyncOverlays() {
        isServiceEnabled = OverlayPreferences.isServiceEnabled(this)
        isHighContrastMode = OverlayPreferences.isHighContrastMode(this)
        val radiusDp = OverlayPreferences.getRadiusDp(this)
        val alphaPercent = OverlayPreferences.getAlphaPercent(this)

        if (isServiceEnabled) {
            attachIndicatorOverlayIfNeeded()
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                attachOutsideTouchSensorIfNeeded()
            }
            indicatorView?.updateStyle(
                radiusDp = radiusDp,
                alphaFraction = alphaPercent / 100f,
                highContrastMode = isHighContrastMode
            )
            if (isHighContrastMode) {
                // Save battery by pausing VirtualDisplay pixel capture when High-Contrast fallback is active
                pauseVirtualDisplay()
            } else if (mediaProjection != null && virtualDisplay == null) {
                createVirtualDisplay()
            }
        } else {
            detachOverlays()
            pauseVirtualDisplay()
        }
    }

    private fun attachIndicatorOverlayIfNeeded() {
        if (indicatorView != null) return

        val view = TouchIndicatorView(this).apply {
            updateStyle(
                radiusDp = OverlayPreferences.getRadiusDp(this@TouchOverlayService),
                alphaFraction = OverlayPreferences.getAlphaPercent(this@TouchOverlayService) / 100f,
                highContrastMode = isHighContrastMode
            )
        }

        // FLAG_NOT_TOUCHABLE + FLAG_NOT_FOCUSABLE guarantees zero touch blocking across all apps
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        try {
            windowManager.addView(view, params)
            indicatorView = view
        } catch (_: Exception) {
            indicatorView = null
        }
    }

    /**
     * Non-blocking outside-touch sensor for Android 11–12.
     * Observes ACTION_OUTSIDE events without intercepting or consuming taps meant for other apps.
     */
    private fun attachOutsideTouchSensorIfNeeded() {
        if (outsideTouchSensorView != null) return

        val sensor = View(this).apply {
            setOnTouchListener { _, event ->
                if (isServiceEnabled && event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                    if (event.rawX > 0f || event.rawY > 0f) {
                        handleTouchDownOrMove(event.rawX, event.rawY)
                        mainHandler.removeCallbacks(autoFadeRunnable)
                        mainHandler.postDelayed(autoFadeRunnable, 160L)
                    }
                }
                false
            }
        }

        val params = WindowManager.LayoutParams(
            1,
            1,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }

        try {
            windowManager.addView(sensor, params)
            outsideTouchSensorView = sensor
        } catch (_: Exception) {
            outsideTouchSensorView = null
        }
    }

    private val autoFadeRunnable = Runnable { handleTouchUp() }

    private fun detachOverlays() {
        indicatorView?.let { view ->
            runCatching { windowManager.removeViewImmediate(view) }
        }
        indicatorView = null

        outsideTouchSensorView?.let { sensor ->
            runCatching { windowManager.removeViewImmediate(sensor) }
        }
        outsideTouchSensorView = null
    }

    private fun handleTouchDownOrMove(rawX: Float, rawY: Float) {
        val view = indicatorView ?: return

        val fillColor = if (isHighContrastMode) {
            Color.WHITE
        } else {
            sampleInvertedPixelColor(rawX, rawY)
        }

        view.showAt(rawX, rawY, fillColor)
    }

    private fun handleTouchUp() {
        indicatorView?.fadeOutPulse()
    }

    private fun promoteToForeground() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_desc)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)

        val notification: Notification = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.notification_running_text))
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        startForeground(NOTIFICATION_ID, notification)
    }

    private fun startMediaProjection(resultCode: Int, data: Intent) {
        stopMediaProjection()
        mediaProjection = projectionManager.getMediaProjection(resultCode, data)?.apply {
            registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    mainHandler.post {
                        stopMediaProjection()
                    }
                }
            }, mainHandler)
        }
        if (!isHighContrastMode && isServiceEnabled) {
            createVirtualDisplay()
        }
    }

    private fun createVirtualDisplay() {
        val projection = mediaProjection ?: return
        pauseVirtualDisplay()
        updateDisplayMetrics()

        imageReader = ImageReader.newInstance(
            screenWidth,
            screenHeight,
            PixelFormat.RGBA_8888,
            2
        )

        virtualDisplay = projection.createVirtualDisplay(
            "NegativeShowTapsDisplay",
            screenWidth,
            screenHeight,
            screenDensityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface,
            null,
            mainHandler
        )
    }

    private fun pauseVirtualDisplay() {
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
    }

    private fun stopMediaProjection() {
        pauseVirtualDisplay()
        mediaProjection?.stop()
        mediaProjection = null
    }

    /**
     * Samples the exact 1x1 pixel beneath (rawX, rawY) directly from the ImageReader RGBA buffer
     * with zero full-screen Bitmap allocations, then returns Color.rgb(255 - R, 255 - G, 255 - B).
     */
    private fun sampleInvertedPixelColor(rawX: Float, rawY: Float): Int {
        val reader = imageReader ?: return Color.WHITE
        val now = SystemClock.uptimeMillis()
        if (now - lastSampleTimestampMs < SAMPLE_THROTTLE_MS) {
            return indicatorView?.currentFillColor ?: Color.WHITE
        }

        var image: Image? = null
        return try {
            image = reader.acquireLatestImage() ?: return indicatorView?.currentFillColor ?: Color.WHITE
            lastSampleTimestampMs = now

            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride

            val x = rawX.roundToInt().coerceIn(0, image.width - 1)
            val y = rawY.roundToInt().coerceIn(0, image.height - 1)
            val offset = y * rowStride + x * pixelStride

            if (offset + 2 >= buffer.limit()) {
                return Color.WHITE
            }

            val r = buffer.get(offset).toInt() and 0xFF
            val g = buffer.get(offset + 1).toInt() and 0xFF
            val b = buffer.get(offset + 2).toInt() and 0xFF

            Color.rgb(255 - r, 255 - g, 255 - b)
        } catch (_: Exception) {
            indicatorView?.currentFillColor ?: Color.WHITE
        } finally {
            image?.close()
        }
    }

    private fun updateDisplayMetrics() {
        val metrics = resources.displayMetrics
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            screenWidth = bounds.width().coerceAtLeast(1)
            screenHeight = bounds.height().coerceAtLeast(1)
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            screenWidth = metrics.widthPixels.coerceAtLeast(1)
            screenHeight = metrics.heightPixels.coerceAtLeast(1)
        }
        screenDensityDpi = metrics.densityDpi
    }

    override fun onDestroy() {
        getSharedPreferences("negative_show_taps_prefs", Context.MODE_PRIVATE)
            .unregisterOnSharedPreferenceChangeListener(this)
        detachOverlays()
        stopMediaProjection()
        instanceRef = null
        super.onDestroy()
    }

    /**
     * Hardware-accelerated transparent Canvas view that draws the active touch circle
     * and plays a smooth expanding fade-out pulse on finger lift.
     */
    private class TouchIndicatorView(context: Context) : View(context) {

        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.WHITE
        }

        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.BLACK
        }

        private var touchX = -1000f
        private var touchY = -1000f
        private var baseRadiusPx = dpToPx(OverlayPreferences.DEFAULT_RADIUS_DP)
        private var baseAlpha = 0.85f
        private var highContrast = false

        private var pulseScale = 1f
        private var pulseAlpha = 0f
        private var fadeAnimator: ValueAnimator? = null

        var currentFillColor: Int = Color.WHITE
            private set

        init {
            setLayerType(LAYER_TYPE_HARDWARE, null)
        }

        fun updateStyle(radiusDp: Float, alphaFraction: Float, highContrastMode: Boolean) {
            baseRadiusPx = dpToPx(radiusDp)
            baseAlpha = alphaFraction.coerceIn(0.1f, 1.0f)
            highContrast = highContrastMode
            strokePaint.strokeWidth = if (highContrast) dpToPx(4.5f) else dpToPx(1.5f)
            invalidate()
        }

        fun showAt(x: Float, y: Float, fillColor: Int) {
            fadeAnimator?.cancel()
            touchX = x
            touchY = y
            currentFillColor = fillColor
            pulseScale = 1f
            pulseAlpha = 1f
            invalidate()
        }

        fun fadeOutPulse() {
            if (pulseAlpha <= 0f) return
            fadeAnimator?.cancel()
            fadeAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 260L
                interpolator = DecelerateInterpolator()
                addUpdateListener { animator ->
                    val fraction = animator.animatedValue as Float
                    pulseScale = 1f + (fraction * 0.38f)
                    pulseAlpha = 1f - fraction
                    invalidate()
                }
                start()
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (pulseAlpha <= 0.01f) return

            val effectiveAlpha = (baseAlpha * pulseAlpha * 255).roundToInt().coerceIn(0, 255)
            val radius = baseRadiusPx * pulseScale

            if (highContrast) {
                fillPaint.color = Color.WHITE
                fillPaint.alpha = effectiveAlpha
                strokePaint.color = Color.BLACK
                strokePaint.alpha = effectiveAlpha
                canvas.drawCircle(touchX, touchY, radius, fillPaint)
                canvas.drawCircle(touchX, touchY, radius, strokePaint)
            } else {
                fillPaint.color = currentFillColor
                fillPaint.alpha = effectiveAlpha
                // Subtle adaptive rim helps crisp edge definition across mixed textures
                val luminance = Color.luminance(currentFillColor)
                strokePaint.color = if (luminance > 0.5f) Color.argb(90, 0, 0, 0) else Color.argb(110, 255, 255, 255)
                strokePaint.alpha = ((strokePaint.alpha / 255f) * effectiveAlpha).roundToInt()
                canvas.drawCircle(touchX, touchY, radius, fillPaint)
                canvas.drawCircle(touchX, touchY, radius, strokePaint)
            }
        }

        private fun dpToPx(dp: Float): Float =
            dp * resources.displayMetrics.density
    }
}
