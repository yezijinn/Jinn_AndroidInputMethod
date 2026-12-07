package com.jinn.inputmethod

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import java.util.Locale
import kotlin.math.min

/**
 * 空格长按录音时叠在候选栏上的轻量进度水柱。
 * 从左往右随录音时长增长，右侧显示精确到 0.1 秒的计时与状态。
 */
internal class VoiceHoldProgressBar(context: Context) : View(context) {

    private val bgPaint = Paint()
    private val barPaint = Paint()
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }

    private var elapsedSec = 0f
    private var cancelArmed = false
    private var accentColor = Color.parseColor("#5B8FF9")
    private var redColor = Color.parseColor("#FF5A5F")
    private var plateColor = Color.argb(235, 24, 28, 36)

    init {
        isClickable = false
        isFocusable = false
        visibility = GONE
    }

    fun updateState(
        elapsedSec: Float,
        cancelArmed: Boolean,
        accentColor: Int,
        redColor: Int,
        plateColor: Int,
    ) {
        this.elapsedSec = elapsedSec.coerceAtLeast(0f)
        this.cancelArmed = cancelArmed
        this.accentColor = accentColor
        this.redColor = redColor
        this.plateColor = plateColor
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        bgPaint.color = plateColor
        canvas.drawRect(0f, 0f, w, h, bgPaint)

        val progress = (elapsedSec / 60f).coerceIn(0f, 1f)
        val activeColor = if (cancelArmed) redColor else accentColor
        barPaint.color = Color.argb(
            if (cancelArmed) 115 else 95,
            Color.red(activeColor),
            Color.green(activeColor),
            Color.blue(activeColor),
        )
        canvas.drawRect(0f, 0f, w * progress, h, barPaint)

        // 顶部 3dp 高亮进度线，让水柱增长边缘清晰可见
        val lineH = 3f * resources.displayMetrics.density
        barPaint.color = activeColor
        canvas.drawRect(0f, h - lineH, w * progress, h, barPaint)

        val label = if (cancelArmed) {
            String.format(Locale.US, "松开手指，取消录音  %.1fs", elapsedSec)
        } else {
            String.format(Locale.US, "正在录音  %.1fs  ·  松开结束", elapsedSec)
        }
        val lum = 0.299 * Color.red(plateColor) + 0.587 * Color.green(plateColor) + 0.114 * Color.blue(plateColor)
        textPaint.color = when {
            cancelArmed -> redColor
            lum > 140.0 -> Color.parseColor("#1A1D24")
            else -> Color.WHITE
        }
        textPaint.textSize = 15f * resources.displayMetrics.density
        val fm = textPaint.fontMetrics
        val textY = h * 0.5f - (fm.ascent + fm.descent) * 0.5f
        canvas.drawText(label, w * 0.5f, textY, textPaint)
    }
}

/**
 * 空格长按录音时叠在整个拼音按键区域上的轻量水波纹与状态提示遮罩。
 * 只用单个 ValueAnimator 驱动两圈同心圆形扩散，无 Bitmap/Blur/对象分配。
 */
internal class VoiceHoldRippleOverlay(context: Context) : View(context) {

    private val maskPaint = Paint()
    private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val timerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
        color = Color.WHITE
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
        color = Color.WHITE
    }
    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
    }

    private var animator: ValueAnimator? = null
    private var phase = 0f
    private var elapsedSec = 0f
    private var cancelArmed = false
    private var accentColor = Color.parseColor("#5B8FF9")
    private var redColor = Color.parseColor("#FF5A5F")

    init {
        isClickable = false
        isFocusable = false
        visibility = GONE
    }

    fun attachTo(parent: ViewGroup): VoiceHoldRippleOverlay {
        parent.addView(
            this,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        return this
    }

    fun start(accentColor: Int, redColor: Int) {
        this.accentColor = accentColor
        this.redColor = redColor
        this.elapsedSec = 0f
        this.cancelArmed = false
        visibility = VISIBLE
        if (animator == null) {
            animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 1800L
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                addUpdateListener {
                    phase = it.animatedValue as Float
                    invalidate()
                }
            }
        }
        if (animator?.isRunning != true) {
            animator?.start()
        }
        invalidate()
    }

    fun update(elapsedSec: Float, cancelArmed: Boolean) {
        this.elapsedSec = elapsedSec.coerceAtLeast(0f)
        this.cancelArmed = cancelArmed
        invalidate()
    }

    fun stop() {
        animator?.cancel()
        visibility = GONE
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility != VISIBLE) animator?.cancel()
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        maskPaint.color = Color.argb(180, 16, 20, 28)
        canvas.drawRect(0f, 0f, w, h, maskPaint)

        val cx = w * 0.5f
        val cy = h * 0.5f
        val density = resources.displayMetrics.density
        val minRadius = 24f * density
        val maxRadius = min(w, h) * 0.62f
        val ringColor = if (cancelArmed) redColor else accentColor

        ripplePaint.strokeWidth = 2.5f * density
        for (i in 0..1) {
            val t = (phase + i * 0.5f) % 1f
            val r = minRadius + (maxRadius - minRadius) * t
            val alpha = ((1f - t) * 145f).toInt().coerceIn(0, 255)
            ripplePaint.color = Color.argb(
                alpha,
                Color.red(ringColor),
                Color.green(ringColor),
                Color.blue(ringColor),
            )
            canvas.drawCircle(cx, cy, r, ripplePaint)
        }

        timerPaint.color = if (cancelArmed) redColor else Color.WHITE
        timerPaint.textSize = 28f * density
        val timerText = String.format(Locale.US, "%.1fs", elapsedSec)
        canvas.drawText(timerText, cx, cy - 16f * density, timerPaint)

        titlePaint.color = if (cancelArmed) redColor else Color.WHITE
        titlePaint.textSize = 17f * density
        val titleText = if (cancelArmed) "松开手指 · 取消录音" else "正在录音 · 松开结束"
        canvas.drawText(titleText, cx, cy + 16f * density, titlePaint)

        hintPaint.color = Color.argb(200, 225, 230, 240)
        hintPaint.textSize = 12f * density
        val hintText = if (cancelArmed) "下滑恢复录音" else "上滑取消"
        canvas.drawText(hintText, cx, cy + 38f * density, hintPaint)
    }
}
