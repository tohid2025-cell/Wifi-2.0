package com.example.usb

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.util.TypedValue
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Visibility rules for the floating signal bubble overlay.
 */
enum class FloatingBubbleVisibilityMode(
    val id: String,
    val label: String,
    val description: String,
) {
    ONLY_WHEN_DONGLE_CONNECTED(
        id = "dongle_connected",
        label = "Only when dongle connected",
        description = "Shows while the USB Wi-Fi dongle is linked to a router.",
    ),
    ONLY_WHEN_VPN_ACTIVE(
        id = "vpn_active",
        label = "Only when internet connected (VPN active)",
        description = "Shows only when the dongle VPN tunnel is active.",
    ),
    ALWAYS_ON(
        id = "always_on",
        label = "Always on",
        description = "Stays visible and shows a grey -- state when disconnected.",
    );

    companion object {
        val ALL_MODES: List<FloatingBubbleVisibilityMode> = entries

        fun fromId(id: String?): FloatingBubbleVisibilityMode =
            entries.firstOrNull { it.id == id } ?: ONLY_WHEN_DONGLE_CONNECTED
    }
}

/**
 * Extensible registry of built-in floating signal bubble icon styles.
 * Add a new entry here and implement its draw branch in [BubbleIconView] to extend later.
 */
enum class FloatingBubbleStyle(
    val id: String,
    val label: String,
) {
    BARS("bars", "Signal bars"),
    ARC_GAUGE("arc_gauge", "Arc gauge"),
    WIFI_FILL("wifi_fill", "Wi-Fi fill"),
    DOT_NUMBER("dot_number", "Dot & number"),
    NUMBER_ONLY("number_only", "Number only");

    companion object {
        val ALL_STYLES: List<FloatingBubbleStyle> = entries

        fun fromId(id: String?): FloatingBubbleStyle =
            entries.firstOrNull { it.id == id } ?: BARS
    }
}

enum class FloatingBubbleSpeedMode(
    val id: String,
    val label: String,
) {
    DOWNLOAD_ONLY("download_only", "Download only"),
    DOWNLOAD_AND_UPLOAD("download_upload", "Download + Upload");

    companion object {
        val ALL_MODES: List<FloatingBubbleSpeedMode> = entries

        fun fromId(id: String?): FloatingBubbleSpeedMode =
            entries.firstOrNull { it.id == id } ?: DOWNLOAD_ONLY
    }
}

enum class FloatingBubbleSpeedTextSize(
    val id: String,
    val label: String,
    val scaleFactor: Float,
) {
    SMALL("small", "Small", 0.145f),
    MEDIUM("medium", "Medium", 0.175f),
    LARGE("large", "Large", 0.21f);

    companion object {
        val ALL_SIZES: List<FloatingBubbleSpeedTextSize> = entries

        fun fromId(id: String?): FloatingBubbleSpeedTextSize =
            entries.firstOrNull { it.id == id } ?: SMALL
    }
}

object FloatingBubblePolicy {
    const val MIN_SIZE_DP = 40
    const val MAX_SIZE_DP = 120
    const val DEFAULT_SIZE_DP = 64

    fun clampSizeDp(sizeDp: Int): Int = sizeDp.coerceIn(MIN_SIZE_DP, MAX_SIZE_DP)

    /**
     * Formats throughput using auto-units: KB/s below 1 Mbps, Mbps at/above 1 Mbps.
     * Uses decimal networking units (1 Mbps = 125 KB/s).
     */
    fun formatAutoSpeedRate(mbps: Double): String {
        val safe = mbps.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        return if (safe < 1.0) {
            val kbps = safe * 125.0
            if (kbps < 10.0 && kbps > 0.0) {
                String.format(Locale.US, "%.1f KB/s", kbps)
            } else {
                String.format(Locale.US, "%.0f KB/s", kbps)
            }
        } else if (safe < 10.0) {
            String.format(Locale.US, "%.1f Mbps", safe)
        } else {
            String.format(Locale.US, "%.0f Mbps", safe)
        }
    }

    fun formatBubbleSpeedText(
        rxMbps: Double,
        txMbps: Double,
        mode: FloatingBubbleSpeedMode,
    ): String {
        val dl = formatAutoSpeedRate(rxMbps)
        return when (mode) {
            FloatingBubbleSpeedMode.DOWNLOAD_ONLY -> "↓$dl"
            FloatingBubbleSpeedMode.DOWNLOAD_AND_UPLOAD -> "↓$dl\n↑${formatAutoSpeedRate(txMbps)}"
        }
    }

    fun computeSpeedTextSp(
        bubbleSizeDp: Int,
        textSize: FloatingBubbleSpeedTextSize,
    ): Float {
        val clamped = clampSizeDp(bubbleSizeDp)
        return (clamped * textSize.scaleFactor).coerceIn(7.5f, 20f)
    }

    fun shouldShowBubble(
        enabled: Boolean,
        mode: FloatingBubbleVisibilityMode,
        sessionState: SessionConnectionState,
        vpnState: VpnBridgeState,
        canDrawOverlays: Boolean,
        standaloneVpnActive: Boolean = false,
    ): Boolean {
        if (!enabled || !canDrawOverlays) return false
        return when (mode) {
            FloatingBubbleVisibilityMode.ONLY_WHEN_DONGLE_CONNECTED ->
                sessionState == SessionConnectionState.CONNECTED
            FloatingBubbleVisibilityMode.ONLY_WHEN_VPN_ACTIVE ->
                (sessionState == SessionConnectionState.CONNECTED && vpnState == VpnBridgeState.ACTIVE) ||
                    standaloneVpnActive
            FloatingBubbleVisibilityMode.ALWAYS_ON -> true
        }
    }

    fun isDisconnectedPlaceholder(
        sessionState: SessionConnectionState,
    ): Boolean = sessionState != SessionConnectionState.CONNECTED

    fun snapTargetX(
        currentX: Int,
        bubbleWidthPx: Int,
        screenWidthPx: Int,
        edgeMarginPx: Int,
    ): Int {
        val safeMaxX = (screenWidthPx - bubbleWidthPx - edgeMarginPx).coerceAtLeast(edgeMarginPx)
        val centerX = currentX + bubbleWidthPx / 2
        return if (centerX < screenWidthPx / 2) edgeMarginPx else safeMaxX
    }

    fun formatBubbleLines(
        rssiDbm: Int?,
        state: SessionConnectionState,
        previousTier: BackgroundPersistencePolicy.SignalQualityTier? = null,
    ): Pair<String, String> {
        if (state != SessionConnectionState.CONNECTED) {
            return "--" to "--"
        }
        val tier = BackgroundPersistencePolicy.classifySignalTier(rssiDbm, state, previousTier)
        val dbmText = rssiDbm?.let { "$it dBm" } ?: "--"
        val shortTier = when (tier) {
            BackgroundPersistencePolicy.SignalQualityTier.VERY_CLOSE -> "4/4"
            BackgroundPersistencePolicy.SignalQualityTier.GOOD -> "3/4"
            BackgroundPersistencePolicy.SignalQualityTier.MEDIUM -> "2/4"
            BackgroundPersistencePolicy.SignalQualityTier.WEAK -> "1/4"
            BackgroundPersistencePolicy.SignalQualityTier.DISCONNECTED -> "--"
        }
        return dbmText to shortTier
    }

    fun formatShortNumber(rssiDbm: Int?, state: SessionConnectionState): String {
        if (state != SessionConnectionState.CONNECTED) return "--"
        return rssiDbm?.toString() ?: "--"
    }
}

/**
 * Custom Canvas view rendering all built-in floating signal bubble icon styles.
 * Scales smoothly from 40 dp to 120 dp and supports 4 signal levels plus grey "--" disconnected state.
 */
class BubbleIconView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }
    private val arcRect = RectF()

    private var style: FloatingBubbleStyle = FloatingBubbleStyle.BARS
    private var levelBars: Int = 0
    private var accentColor: Int = Color.parseColor("#94A3B8")
    private var numberText: String = "--"
    private var disconnected: Boolean = true

    fun render(
        style: FloatingBubbleStyle,
        levelBars: Int,
        accentColor: Int,
        numberText: String,
        disconnected: Boolean,
    ) {
        this.style = style
        this.levelBars = levelBars.coerceIn(0, 4)
        this.accentColor = accentColor
        this.numberText = numberText
        this.disconnected = disconnected
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = w / 2f
        val cy = h / 2f
        val unit = min(w, h)
        val mutedColor = Color.argb(72, 148, 163, 184)

        when (style) {
            FloatingBubbleStyle.BARS -> drawBars(canvas, cx, cy, unit, mutedColor)
            FloatingBubbleStyle.ARC_GAUGE -> drawArcGauge(canvas, cx, cy, unit, mutedColor)
            FloatingBubbleStyle.WIFI_FILL -> drawWifiFill(canvas, cx, cy, unit, mutedColor)
            FloatingBubbleStyle.DOT_NUMBER -> drawDotNumber(canvas, cx, cy, unit)
            FloatingBubbleStyle.NUMBER_ONLY -> drawNumberOnly(canvas, cx, cy, unit)
        }
    }

    private fun drawBars(canvas: Canvas, cx: Float, cy: Float, unit: Float, mutedColor: Int) {
        if (disconnected) {
            drawDisconnectedDash(canvas, cx, cy, unit)
            return
        }
        val barWidth = unit * 0.095f
        val gap = unit * 0.055f
        val totalW = barWidth * 4f + gap * 3f
        val startX = cx - totalW / 2f
        val baseY = cy + unit * 0.14f
        val maxH = unit * 0.36f
        paint.style = Paint.Style.FILL
        for (i in 0 until 4) {
            val bh = maxH * ((i + 1) / 4f)
            val left = startX + i * (barWidth + gap)
            paint.color = if (i < levelBars) accentColor else mutedColor
            canvas.drawRoundRect(left, baseY - bh, left + barWidth, baseY, barWidth * 0.4f, barWidth * 0.4f, paint)
        }
        textPaint.color = accentColor
        textPaint.textSize = unit * 0.19f
        canvas.drawText(numberText, cx, cy + unit * 0.34f, textPaint)
    }

    private fun drawArcGauge(canvas: Canvas, cx: Float, cy: Float, unit: Float, mutedColor: Int) {
        val radius = unit * 0.33f
        val stroke = (unit * 0.09f).coerceAtLeast(3f)
        arcRect.set(cx - radius, cy - radius, cx + radius, cy + radius)
        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeWidth = stroke
        paint.color = mutedColor
        canvas.drawArc(arcRect, 135f, 270f, false, paint)

        if (!disconnected && levelBars > 0) {
            paint.color = accentColor
            canvas.drawArc(arcRect, 135f, 270f * (levelBars / 4f), false, paint)
        }
        textPaint.color = accentColor
        textPaint.textSize = unit * 0.25f
        val baseline = cy - (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText(numberText, cx, baseline, textPaint)
    }

    private fun drawWifiFill(canvas: Canvas, cx: Float, cy: Float, unit: Float, mutedColor: Int) {
        if (disconnected) {
            drawDisconnectedDash(canvas, cx, cy, unit)
            return
        }
        val originY = cy + unit * 0.20f
        val stroke = (unit * 0.075f).coerceAtLeast(2.5f)
        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeWidth = stroke
        // 3 arcs + center dot = 4 levels
        val radii = floatArrayOf(unit * 0.17f, unit * 0.29f, unit * 0.41f)
        for (i in radii.indices) {
            val r = radii[i]
            arcRect.set(cx - r, originY - r, cx + r, originY + r)
            paint.color = if (levelBars >= i + 2) accentColor else mutedColor
            canvas.drawArc(arcRect, 225f, 90f, false, paint)
        }
        paint.style = Paint.Style.FILL
        paint.color = if (levelBars >= 1) accentColor else mutedColor
        canvas.drawCircle(cx, originY, unit * 0.065f, paint)
    }

    private fun drawDotNumber(canvas: Canvas, cx: Float, cy: Float, unit: Float) {
        paint.style = Paint.Style.FILL
        paint.color = accentColor
        canvas.drawCircle(cx, cy - unit * 0.16f, unit * 0.11f, paint)
        textPaint.color = accentColor
        textPaint.textSize = unit * 0.26f
        canvas.drawText(numberText, cx, cy + unit * 0.23f, textPaint)
    }

    private fun drawNumberOnly(canvas: Canvas, cx: Float, cy: Float, unit: Float) {
        textPaint.color = accentColor
        textPaint.textSize = unit * 0.34f
        val baseline = cy - (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText(numberText, cx, baseline, textPaint)
    }

    private fun drawDisconnectedDash(canvas: Canvas, cx: Float, cy: Float, unit: Float) {
        textPaint.color = accentColor
        textPaint.textSize = unit * 0.32f
        val baseline = cy - (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText("--", cx, baseline, textPaint)
    }
}

/**
 * Process-wide singleton host so both UsbSwitcherViewModel and Mt7601uSessionService
 * control the exact same floating bubble instance without duplicates.
 */
object FloatingSignalBubbleHost {
    @Volatile
    private var instance: FloatingSignalBubbleManager? = null

    private fun getOrCreate(context: Context): FloatingSignalBubbleManager {
        val existing = instance
        if (existing != null) return existing
        return synchronized(this) {
            instance ?: FloatingSignalBubbleManager(context.applicationContext).also { instance = it }
        }
    }

    fun updateFromPrefs(
        context: Context,
        sessionState: SessionConnectionState,
        vpnState: VpnBridgeState,
        rssiDbm: Int?,
    ) {
        val mgr = getOrCreate(context)
        mgr.update(
            enabled = BackgroundPersistencePrefs.isFloatingBubbleEnabled(context),
            visibilityMode = BackgroundPersistencePrefs.getFloatingBubbleVisibilityMode(context),
            style = BackgroundPersistencePrefs.getFloatingBubbleStyle(context),
            sizeDp = BackgroundPersistencePrefs.getFloatingBubbleSizeDp(context),
            sessionState = sessionState,
            vpnState = vpnState,
            rssiDbm = rssiDbm,
            showSpeed = BackgroundPersistencePrefs.isFloatingBubbleShowSpeed(context),
            speedMode = BackgroundPersistencePrefs.getFloatingBubbleSpeedMode(context),
            speedTextSize = BackgroundPersistencePrefs.getFloatingBubbleSpeedTextSize(context),
        )
    }

    fun hide() {
        instance?.hide()
    }
}

/**
 * Manages the optional draggable circular signal-strength overlay bubble.
 * Shows ONLY signal tier/bars/dBm and green/yellow/red (or grey "--" when Always-on & disconnected),
 * never the SSID. Safely catches MIUI/HyperOS overlay denial / BadTokenException / SecurityException.
 */
class FloatingSignalBubbleManager(private val context: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager: WindowManager? by lazy {
        runCatching { context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager }.getOrNull()
    }

    private var bubbleView: LinearLayout? = null
    private var circleView: FrameLayout? = null
    private var iconView: BubbleIconView? = null
    private var speedTextView: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var currentSizePx: Int = 0
    private var lastRenderedKey: String? = null
    private var lastRenderedSpeedKey: String? = null
    private var lastSignalTier: BackgroundPersistencePolicy.SignalQualityTier? = null
    private var lastRenderedDbm: Int? = null
    private var snapAnimator: ValueAnimator? = null

    @Volatile
    private var activeShowSpeed: Boolean = true
    @Volatile
    private var activeSpeedMode: FloatingBubbleSpeedMode = FloatingBubbleSpeedMode.DOWNLOAD_ONLY
    @Volatile
    private var activeSpeedTextSize: FloatingBubbleSpeedTextSize = FloatingBubbleSpeedTextSize.SMALL
    @Volatile
    private var activeSizeDp: Int = FloatingBubblePolicy.DEFAULT_SIZE_DP
    @Volatile
    private var speedTickerRunning: Boolean = false

    private val speedTickerRunnable = object : Runnable {
        override fun run() {
            if (!speedTickerRunning || bubbleView == null) return
            updateSpeedTextInternal()
            mainHandler.postDelayed(this, 1_000L)
        }
    }

    fun canDrawOverlays(): Boolean = Companion.canDrawOverlays(context)

    fun update(
        enabled: Boolean,
        state: SessionConnectionState,
        rssiDbm: Int?,
    ) {
        update(
            enabled = enabled,
            visibilityMode = FloatingBubbleVisibilityMode.ONLY_WHEN_DONGLE_CONNECTED,
            style = FloatingBubbleStyle.BARS,
            sizeDp = FloatingBubblePolicy.DEFAULT_SIZE_DP,
            sessionState = state,
            vpnState = VpnBridgeState.IDLE,
            rssiDbm = rssiDbm,
        )
    }

    fun update(
        enabled: Boolean,
        visibilityMode: FloatingBubbleVisibilityMode,
        style: FloatingBubbleStyle,
        sizeDp: Int,
        sessionState: SessionConnectionState,
        vpnState: VpnBridgeState,
        rssiDbm: Int?,
        showSpeed: Boolean = BackgroundPersistencePrefs.isFloatingBubbleShowSpeed(context),
        speedMode: FloatingBubbleSpeedMode = BackgroundPersistencePrefs.getFloatingBubbleSpeedMode(context),
        speedTextSize: FloatingBubbleSpeedTextSize = BackgroundPersistencePrefs.getFloatingBubbleSpeedTextSize(context),
    ) {
        mainHandler.post {
            val standaloneActive = StandaloneVpnController.isActive()
            val shouldShow = FloatingBubblePolicy.shouldShowBubble(
                enabled = enabled,
                mode = visibilityMode,
                sessionState = sessionState,
                vpnState = vpnState,
                canDrawOverlays = canDrawOverlays(),
                standaloneVpnActive = standaloneActive,
            )
            if (!shouldShow) {
                hideInternal()
                return@post
            }
            val safeSizeDp = FloatingBubblePolicy.clampSizeDp(sizeDp)
            activeShowSpeed = showSpeed
            activeSpeedMode = speedMode
            activeSpeedTextSize = speedTextSize
            activeSizeDp = safeSizeDp
            ensureAttachedInternal(safeSizeDp)
            applySizeIfChangedInternal(safeSizeDp)
            applySignalVisualInternal(rssiDbm, sessionState, style, safeSizeDp)
            updateSpeedTextInternal(force = true)
            startSpeedTickerIfNeeded()
        }
    }

    fun hide() {
        mainHandler.post {
            hideInternal()
        }
    }

    private fun startSpeedTickerIfNeeded() {
        if (speedTickerRunning) return
        if (bubbleView == null || !activeShowSpeed) return
        speedTickerRunning = true
        mainHandler.removeCallbacks(speedTickerRunnable)
        mainHandler.postDelayed(speedTickerRunnable, 1_000L)
    }

    private fun stopSpeedTicker() {
        speedTickerRunning = false
        mainHandler.removeCallbacks(speedTickerRunnable)
    }

    private fun hideInternal() {
        stopSpeedTicker()
        snapAnimator?.cancel()
        snapAnimator = null
        val view = bubbleView
        bubbleView = null
        circleView = null
        iconView = null
        speedTextView = null
        layoutParams = null
        currentSizePx = 0
        lastRenderedKey = null
        lastRenderedSpeedKey = null
        lastSignalTier = null
        lastRenderedDbm = null
        if (view != null) {
            runCatching { windowManager?.removeViewImmediate(view) }
        }
    }

    private fun applySizeIfChangedInternal(sizeDp: Int) {
        val root = bubbleView ?: return
        val circle = circleView ?: return
        val params = layoutParams ?: return
        val wm = windowManager ?: return
        val density = context.resources.displayMetrics.density
        val newSizePx = (sizeDp * density).toInt().coerceAtLeast(1)
        if (newSizePx == currentSizePx) return
        currentSizePx = newSizePx
        circle.layoutParams = (circle.layoutParams as LinearLayout.LayoutParams).apply {
            width = newSizePx
            height = newSizePx
        }
        val maxX = (context.resources.displayMetrics.widthPixels - newSizePx).coerceAtLeast(0)
        val maxY = (context.resources.displayMetrics.heightPixels - newSizePx).coerceAtLeast(0)
        params.x = params.x.coerceIn(0, maxX)
        params.y = params.y.coerceIn(0, maxY)
        runCatching { wm.updateViewLayout(root, params) }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun ensureAttachedInternal(initialSizeDp: Int) {
        if (bubbleView != null) return
        val wm = windowManager ?: return
        val density = context.resources.displayMetrics.density
        val sizePx = (initialSizeDp * density).toInt()
        val marginPx = (12f * density).toInt()
        val screenWidth = context.resources.displayMetrics.widthPixels.coerceAtLeast(sizePx * 2)
        val screenHeight = context.resources.displayMetrics.heightPixels.coerceAtLeast(sizePx * 4)

        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = screenWidth - sizePx - marginPx
            y = (screenHeight * 0.28f).toInt()
        }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        val container = FrameLayout(context).apply {
            val pad = (4f * density).toInt()
            setPadding(pad, pad, pad, pad)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                elevation = 10f * density
            }
        }

        val customIcon = BubbleIconView(context)
        container.addView(
            customIcon,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        root.addView(container, LinearLayout.LayoutParams(sizePx, sizePx))

        val speedBadge = TextView(context).apply {
            gravity = Gravity.CENTER
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#E2E8F0"))
            setPadding((5f * density).toInt(), (2f * density).toInt(), (5f * density).toInt(), (2f * density).toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 8f * density
                setColor(Color.parseColor("#CC0F172A"))
                setStroke((1f * density).toInt().coerceAtLeast(1), Color.parseColor("#5594A3B8"))
            }
            visibility = if (activeShowSpeed) View.VISIBLE else View.GONE
        }
        val speedLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
            topMargin = (2f * density).toInt()
        }
        root.addView(speedBadge, speedLp)

        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        val touchSlopPx = 8f * density

        root.setOnTouchListener { _, event ->
            val currentParams = layoutParams ?: return@setOnTouchListener false
            val activeWidth = root.width.takeIf { it > 0 } ?: currentSizePx.coerceAtLeast(sizePx)
            val activeHeight = root.height.takeIf { it > 0 } ?: currentSizePx.coerceAtLeast(sizePx)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    snapAnimator?.cancel()
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = currentParams.x
                    startY = currentParams.y
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging && (abs(dx) > touchSlopPx || abs(dy) > touchSlopPx)) {
                        dragging = true
                    }
                    if (dragging) {
                        val maxX = (context.resources.displayMetrics.widthPixels - activeWidth).coerceAtLeast(0)
                        val maxY = (context.resources.displayMetrics.heightPixels - activeHeight).coerceAtLeast(0)
                        currentParams.x = (startX + dx.toInt()).coerceIn(0, maxX)
                        currentParams.y = (startY + dy.toInt()).coerceIn(0, maxY)
                        runCatching { wm.updateViewLayout(root, currentParams) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val dispWidth = context.resources.displayMetrics.widthPixels.coerceAtLeast(activeWidth * 2)
                    val targetX = FloatingBubblePolicy.snapTargetX(
                        currentX = currentParams.x,
                        bubbleWidthPx = activeWidth,
                        screenWidthPx = dispWidth,
                        edgeMarginPx = marginPx,
                    )
                    val fromX = currentParams.x
                    snapAnimator?.cancel()
                    snapAnimator = ValueAnimator.ofInt(fromX, targetX).apply {
                        duration = 180L
                        interpolator = DecelerateInterpolator()
                        addUpdateListener { anim ->
                            val curView = bubbleView ?: return@addUpdateListener
                            val p = layoutParams ?: return@addUpdateListener
                            p.x = anim.animatedValue as Int
                            runCatching { wm.updateViewLayout(curView, p) }
                        }
                        start()
                    }
                    true
                }
                else -> false
            }
        }

        val added = runCatching {
            wm.addView(root, params)
        }.isSuccess

        if (added) {
            bubbleView = root
            circleView = container
            iconView = customIcon
            speedTextView = speedBadge
            layoutParams = params
            currentSizePx = sizePx
        } else {
            // Gracefully stay hidden if OEM (MIUI/HyperOS) blocks background/popup window
            lastRenderedKey = null
        }
    }

    private fun updateSpeedTextInternal(force: Boolean = false) {
        val label = speedTextView ?: return
        if (!activeShowSpeed) {
            if (label.visibility != View.GONE) {
                label.visibility = View.GONE
                lastRenderedSpeedKey = null
            }
            stopSpeedTicker()
            return
        }
        if (label.visibility != View.VISIBLE) {
            label.visibility = View.VISIBLE
        }
        val (rxMbps, txMbps) = if (StandaloneVpnController.isActive()) {
            val s = StandaloneVpnController.snapshot.value
            s.rxMbps to s.txMbps
        } else {
            val t = SpeedDebugController.telemetry.value
            t.rxMbps to t.txMbps
        }
        val text = FloatingBubblePolicy.formatBubbleSpeedText(rxMbps, txMbps, activeSpeedMode)
        val spSize = FloatingBubblePolicy.computeSpeedTextSp(activeSizeDp, activeSpeedTextSize)
        val key = "$text:${spSize.roundToInt()}:${activeSpeedMode.id}"
        if (!force && key == lastRenderedSpeedKey) return
        lastRenderedSpeedKey = key
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, spSize)
        label.text = text
    }

    private fun applySignalVisualInternal(
        rssiDbm: Int?,
        state: SessionConnectionState,
        style: FloatingBubbleStyle,
        sizeDp: Int,
    ) {
        val view = circleView ?: return
        val icon = iconView ?: return
        val disconnected = FloatingBubblePolicy.isDisconnectedPlaceholder(state)
        val tier = BackgroundPersistencePolicy.classifySignalTier(rssiDbm, state, lastSignalTier)
        val numberText = FloatingBubblePolicy.formatShortNumber(rssiDbm, state)
        val colorKey = if (disconnected) {
            "GREY"
        } else {
            BackgroundPersistencePolicy.bubbleColorForRssi(rssiDbm, state, tier).name
        }
        val renderKey = "$colorKey:${tier.name}:${style.id}:$sizeDp:$numberText:$disconnected"
        if (renderKey == lastRenderedKey && rssiDbm == lastRenderedDbm) return
        lastSignalTier = tier
        lastRenderedDbm = rssiDbm
        lastRenderedKey = renderKey

        val density = context.resources.displayMetrics.density
        val (strokeColor, fillColor) = if (disconnected) {
            Color.parseColor("#94A3B8") to Color.parseColor("#D91A2230")
        } else {
            when (BackgroundPersistencePolicy.bubbleColorForRssi(rssiDbm, state, tier)) {
                BackgroundPersistencePolicy.BubbleSignalColor.GREEN ->
                    Color.parseColor("#34D399") to Color.parseColor("#D90D231C")
                BackgroundPersistencePolicy.BubbleSignalColor.YELLOW ->
                    Color.parseColor("#FBBF24") to Color.parseColor("#D9261E0B")
                BackgroundPersistencePolicy.BubbleSignalColor.RED ->
                    Color.parseColor("#F87171") to Color.parseColor("#D9291014")
            }
        }
        val strokeWidth = (sizeDp * 0.036f * density).toInt().coerceAtLeast((2f * density).toInt())
        view.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fillColor)
            setStroke(strokeWidth, strokeColor)
        }
        icon.render(
            style = style,
            levelBars = if (disconnected) 0 else tier.bars,
            accentColor = strokeColor,
            numberText = numberText,
            disconnected = disconnected,
        )
    }

    companion object {
        fun canDrawOverlays(context: Context): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)
            } else {
                true
            }
        }

        fun buildOverlayPermissionIntent(context: Context): Intent {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${context.packageName}"),
                ).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            } else {
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:${context.packageName}"),
                ).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
        }

        fun isXiaomiOrHyperOs(): Boolean {
            val mfg = Build.MANUFACTURER.orEmpty()
            val brand = Build.BRAND.orEmpty()
            return mfg.equals("Xiaomi", ignoreCase = true) ||
                brand.equals("Xiaomi", ignoreCase = true) ||
                brand.equals("Redmi", ignoreCase = true) ||
                brand.equals("POCO", ignoreCase = true)
        }

        fun buildMiuiPopupPermissionIntent(context: Context): Intent {
            return Intent("miui.intent.action.APP_PERM_EDITOR").apply {
                setClassName(
                    "com.miui.securitycenter",
                    "com.miui.permcenter.permissions.PermissionsEditorActivity",
                )
                putExtra("extra_pkgname", context.packageName)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    }
}
