package com.jinbit.fastvideo.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.BatteryManager
import android.text.format.DateFormat
import android.util.TypedValue
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Date

/**
 * Self-contained top-right system clock (`HH:mm`) + vector battery indicator for [PlayerActivity].
 *
 * Uses event-driven system broadcasts (`ACTION_TIME_TICK`, `ACTION_BATTERY_CHANGED`) only while
 * [PlayerActivity] is resumed in the foreground — zero background timers or polling overhead.
 */
internal class PlayerStatusCluster(private val context: Context) {

    internal data class BatteryVisualState(
        val percent: Int,
        val isCharging: Boolean,
        val fillColorHex: String
    )

    private val density = context.resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density).toInt()
    private fun dpF(v: Float): Float = v * density

    private val batteryDrawable = BatteryVectorDrawable()
    private var attached = false

    private val tvClock = TextView(context).apply {
        setTextColor(Color.parseColor("#F8FAFC"))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        typeface = Typeface.DEFAULT_BOLD
        fontFeatureSettings = "tnum"
        includeFontPadding = false
        setShadowLayer(dpF(2.6f), 0f, dpF(0.8f), 0xB0000000.toInt())
    }

    private val ivBattery = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER
        setImageDrawable(batteryDrawable)
    }

    val view: LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(tvClock)
        addView(
            ivBattery,
            LinearLayout.LayoutParams(dp(26), dp(14)).apply {
                leftMargin = dp(6)
            }
        )
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_BATTERY_CHANGED -> applyBatteryIntent(intent)
                Intent.ACTION_TIME_TICK,
                Intent.ACTION_TIME_CHANGED,
                Intent.ACTION_TIMEZONE_CHANGED -> updateClockText()
            }
        }
    }

    fun attach() {
        if (attached) {
            refreshNow()
            return
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_TIME_TICK)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(Intent.ACTION_BATTERY_CHANGED)
        }
        val stickyBattery = runCatching { context.registerReceiver(receiver, filter) }.getOrNull()
        attached = true
        updateClockText()
        if (stickyBattery != null) {
            applyBatteryIntent(stickyBattery)
        } else {
            refreshBatteryFromManager()
        }
    }

    fun detach() {
        if (!attached) return
        attached = false
        runCatching { context.unregisterReceiver(receiver) }
    }

    fun refreshNow() {
        updateClockText()
        val sticky = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        if (sticky != null) {
            applyBatteryIntent(sticky)
        } else {
            refreshBatteryFromManager()
        }
    }

    private fun updateClockText() {
        tvClock.text = DateFormat.format("HH:mm", Date())
    }

    private fun applyBatteryIntent(intent: Intent) {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val state = resolveBatteryVisualState(level, scale, status, plugged)
        batteryDrawable.update(state)
        view.contentDescription = "${tvClock.text} · ${state.percent}%"
    }

    private fun refreshBatteryFromManager() {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val pct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 } ?: 100
        val charging = bm?.isCharging == true
        val status = if (charging) BatteryManager.BATTERY_STATUS_CHARGING else BatteryManager.BATTERY_STATUS_DISCHARGING
        val state = resolveBatteryVisualState(pct, 100, status, if (charging) 1 else 0)
        batteryDrawable.update(state)
        view.contentDescription = "${tvClock.text} · ${state.percent}%"
    }

    private inner class BatteryVectorDrawable : Drawable() {
        private var percent: Int = 100
        private var isCharging: Boolean = false
        private var fillColor: Int = Color.parseColor(COLOR_NORMAL_GREEN)

        private val shadowOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dpF(2.3f)
            color = 0x66000000
        }
        private val shellPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dpF(1.45f)
            color = Color.parseColor("#F8FAFC")
        }
        private val capPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#F8FAFC")
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = fillColor
        }
        private val boltHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dpF(1.4f)
            strokeJoin = Paint.Join.ROUND
            color = 0x99000000.toInt()
        }
        private val boltPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.WHITE
        }

        private val bodyRect = RectF()
        private val capRect = RectF()
        private val fillRect = RectF()
        private val boltPath = Path()

        fun update(state: BatteryVisualState) {
            val nextColor = Color.parseColor(state.fillColorHex)
            if (percent == state.percent && isCharging == state.isCharging && fillColor == nextColor) {
                return
            }
            percent = state.percent
            isCharging = state.isCharging
            fillColor = nextColor
            fillPaint.color = nextColor
            invalidateSelf()
        }

        override fun getIntrinsicWidth(): Int = dp(26)
        override fun getIntrinsicHeight(): Int = dp(14)

        override fun draw(canvas: Canvas) {
            val cx = bounds.exactCenterX()
            val cy = bounds.exactCenterY()

            val bodyW = dpF(20.6f)
            val bodyH = dpF(11.0f)
            val capW = dpF(1.8f)
            val capGap = dpF(0.9f)
            val totalW = bodyW + capGap + capW

            val bodyLeft = cx - totalW / 2f
            val bodyTop = cy - bodyH / 2f
            val bodyRight = bodyLeft + bodyW
            val bodyBot = bodyTop + bodyH
            val shellRadius = dpF(2.8f)

            bodyRect.set(bodyLeft, bodyTop, bodyRight, bodyBot)
            // Subtle outer contrast halo so the white outline stays crisp over bright video frames
            canvas.drawRoundRect(bodyRect, shellRadius, shellRadius, shadowOutlinePaint)
            canvas.drawRoundRect(bodyRect, shellRadius, shellRadius, shellPaint)

            val capH = dpF(4.4f)
            capRect.set(
                bodyRight + capGap,
                cy - capH / 2f,
                bodyRight + capGap + capW,
                cy + capH / 2f
            )
            canvas.drawRoundRect(capRect, dpF(0.9f), dpF(0.9f), capPaint)

            val inset = dpF(2.15f)
            val maxFillW = (bodyW - inset * 2f).coerceAtLeast(0f)
            if (percent > 0 && maxFillW > 0f) {
                val rawFillW = maxFillW * (percent / 100f)
                val fillW = rawFillW.coerceIn(dpF(1.8f).coerceAtMost(maxFillW), maxFillW)
                fillRect.set(
                    bodyLeft + inset,
                    bodyTop + inset,
                    bodyLeft + inset + fillW,
                    bodyBot - inset
                )
                val fillRadius = dpF(1.35f)
                canvas.drawRoundRect(fillRect, fillRadius, fillRadius, fillPaint)
            }

            if (isCharging) {
                val bx = bodyRect.centerX()
                val by = bodyRect.centerY()
                boltPath.reset()
                boltPath.moveTo(bx + dpF(0.8f), by - dpF(3.9f))
                boltPath.lineTo(bx - dpF(2.3f), by + dpF(0.35f))
                boltPath.lineTo(bx - dpF(0.15f), by + dpF(0.35f))
                boltPath.lineTo(bx - dpF(0.8f), by + dpF(3.9f))
                boltPath.lineTo(bx + dpF(2.3f), by - dpF(0.35f))
                boltPath.lineTo(bx + dpF(0.15f), by - dpF(0.35f))
                boltPath.close()
                canvas.drawPath(boltPath, boltHaloPaint)
                canvas.drawPath(boltPath, boltPaint)
            }
        }

        override fun setAlpha(alpha: Int) {
            shellPaint.alpha = alpha
            capPaint.alpha = alpha
            fillPaint.alpha = alpha
            boltPaint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            shellPaint.colorFilter = colorFilter
            capPaint.colorFilter = colorFilter
            fillPaint.colorFilter = colorFilter
            boltPaint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    companion object {
        const val COLOR_NORMAL_GREEN = "#22C55E"
        const val COLOR_LOW_AMBER = "#F59E0B"
        const val COLOR_CRITICAL_RED = "#EF4444"

        fun resolveBatteryVisualState(
            level: Int,
            scale: Int,
            status: Int,
            plugged: Int
        ): BatteryVisualState {
            val pct = if (level >= 0 && scale > 0) {
                ((level * 100f) / scale.toFloat()).toInt().coerceIn(0, 100)
            } else {
                100
            }
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                (status == BatteryManager.BATTERY_STATUS_FULL && plugged != 0)
            val colorHex = when {
                charging -> COLOR_NORMAL_GREEN
                pct <= 10 -> COLOR_CRITICAL_RED
                pct <= 20 -> COLOR_LOW_AMBER
                else -> COLOR_NORMAL_GREEN
            }
            return BatteryVisualState(
                percent = pct,
                isCharging = charging,
                fillColorHex = colorHex
            )
        }
    }
}
