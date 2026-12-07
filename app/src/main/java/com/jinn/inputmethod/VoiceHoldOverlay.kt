package com.jinn.inputmethod

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import android.view.ViewGroup
import java.util.Locale

/**
 * 空格长按录音时叠在候选栏原有宽高内的轻量水柱进度条。
 * 采用偏暗蓝色渐变与柔和流动波纹光带，居中显示精确到 0.1 秒的计时。
 */
internal class VoiceHoldProgressBar(context: Context) : View(context) {

    private val bgPaint = Paint()
    private val barPaint = Paint()
    private val shimmerPaint = Paint()
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }

    private var elapsedSec = 0f
    private var cancelArmed = false
    private var modelLabel = ""
    private var redColor = Color.parseColor("#FF5A5F")
    private var plateColor = Color.argb(235, 24, 28, 36)

    private var cachedWidth = 0
    private var cachedCancel = false
    private var barShader: LinearGradient? = null

    init {
        isClickable = false
        isFocusable = false
        visibility = GONE
    }

    fun attachTo(parent: ViewGroup, heightPx: Int): VoiceHoldProgressBar {
        parent.addView(
            this,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                heightPx,
            ),
        )
        return this
    }

    fun syncHeight(heightPx: Int) {
        if (heightPx <= 0) return
        val lp = layoutParams ?: return
        if (lp.height != heightPx) {
            lp.height = heightPx
            layoutParams = lp
        }
    }

    fun updateState(
        elapsedSec: Float,
        cancelArmed: Boolean,
        modelLabel: String,
        redColor: Int,
        plateColor: Int,
    ) {
        this.elapsedSec = elapsedSec.coerceAtLeast(0f)
        this.cancelArmed = cancelArmed
        this.modelLabel = modelLabel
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

        val progress = (elapsedSec / 24f).coerceIn(0f, 1f)
        val fillW = (w * progress).coerceAtLeast(if (elapsedSec > 0f) 4f * resources.displayMetrics.density else 0f)

        if (cachedWidth != width || cachedCancel != cancelArmed || barShader == null) {
            cachedWidth = width
            cachedCancel = cancelArmed
            val colors = if (cancelArmed) {
                intArrayOf(
                    Color.parseColor("#4D1820"),
                    Color.parseColor("#7E242E"),
                    Color.parseColor("#A8303B"),
                )
            } else {
                intArrayOf(
                    Color.parseColor("#162C46"),
                    Color.parseColor("#21476E"),
                    Color.parseColor("#2D6396"),
                )
            }
            barShader = LinearGradient(0f, 0f, w, 0f, colors, null, Shader.TileMode.CLAMP)
        }

        if (fillW > 0f) {
            barPaint.shader = barShader
            canvas.drawRect(0f, 0f, fillW, h, barPaint)
            barPaint.shader = null

            // 水柱内流动的柔和波纹光带（由 100ms 计时驱动，零额外动画线程）
            val phase = (elapsedSec * 0.65f) % 1f
            val waveW = (fillW * 0.35f).coerceAtLeast(24f * resources.displayMetrics.density)
            val waveX = -waveW + (fillW + waveW) * phase
            shimmerPaint.shader = LinearGradient(
                waveX,
                0f,
                waveX + waveW,
                0f,
                intArrayOf(
                    Color.TRANSPARENT,
                    Color.argb(if (cancelArmed) 48 else 64, 150, 205, 255),
                    Color.TRANSPARENT,
                ),
                null,
                Shader.TileMode.CLAMP,
            )
            canvas.save()
            canvas.clipRect(0f, 0f, fillW, h)
            canvas.drawRect(waveX, 0f, waveX + waveW, h, shimmerPaint)
            canvas.restore()
            shimmerPaint.shader = null

            // 底部 2.5dp 柔亮水线
            val lineH = 2.5f * resources.displayMetrics.density
            barPaint.color = if (cancelArmed) redColor else Color.parseColor("#4A8FD1")
            canvas.drawRect(0f, h - lineH, fillW, h, barPaint)
        }

        val lum = 0.299 * Color.red(plateColor) + 0.587 * Color.green(plateColor) + 0.114 * Color.blue(plateColor)
        val unfillColor = when {
            cancelArmed -> redColor
            lum > 140.0 -> Color.parseColor("#1A1D24")
            else -> Color.WHITE
        }
        val density = resources.displayMetrics.density
        textPaint.textSize = 15f * density
        val maxTextW = (w - 24f * density).coerceAtLeast(1f)
        val label = TextUtils.ellipsize(
            modelLabel.ifBlank { "语音识别" },
            textPaint,
            maxTextW,
            TextUtils.TruncateAt.END,
        ).toString()
        val fm = textPaint.fontMetrics
        val textY = h * 0.5f - (fm.ascent + fm.descent) * 0.5f

        // 双段裁切：水柱已覆盖区恒画高对比白字，未覆盖区按底板亮度 / 取消红绘制
        if (fillW > 0f) {
            canvas.save()
            canvas.clipRect(0f, 0f, fillW, h)
            textPaint.color = Color.WHITE
            canvas.drawText(label, w * 0.5f, textY, textPaint)
            canvas.restore()
        }
        if (fillW < w) {
            canvas.save()
            canvas.clipRect(fillW, 0f, w, h)
            textPaint.color = unfillColor
            canvas.drawText(label, w * 0.5f, textY, textPaint)
            canvas.restore()
        }
    }
}

/**
 * 空格长按录音时叠在原有拼音按键区域内的半透明文字提示遮罩。
 * 严格限定为拼音按键区的精确高度，不绘制多余圆形，不撑大输入法面板。
 */
internal class VoiceHoldRippleOverlay(context: Context) : View(context) {

    private val maskPaint = Paint()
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

    private var elapsedSec = 0f
    private var cancelArmed = false
    private var redColor = Color.parseColor("#FF5A5F")

    init {
        isClickable = false
        isFocusable = false
        visibility = GONE
    }

    fun attachTo(parent: ViewGroup, heightPx: Int): VoiceHoldRippleOverlay {
        parent.addView(
            this,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                heightPx,
            ),
        )
        return this
    }

    fun syncHeight(heightPx: Int) {
        if (heightPx <= 0) return
        val lp = layoutParams ?: return
        if (lp.height != heightPx) {
            lp.height = heightPx
            layoutParams = lp
        }
    }

    fun start(redColor: Int) {
        this.redColor = redColor
        this.elapsedSec = 0f
        this.cancelArmed = false
        visibility = VISIBLE
        invalidate()
    }

    fun update(elapsedSec: Float, cancelArmed: Boolean) {
        this.elapsedSec = elapsedSec.coerceAtLeast(0f)
        this.cancelArmed = cancelArmed
        invalidate()
    }

    fun stop() {
        visibility = GONE
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        maskPaint.color = Color.argb(165, 16, 22, 32)
        canvas.drawRect(0f, 0f, w, h, maskPaint)

        val cx = w * 0.5f
        val cy = h * 0.5f
        val density = resources.displayMetrics.density

        timerPaint.color = if (cancelArmed) redColor else Color.WHITE
        timerPaint.textSize = 26f * density
        val timerText = String.format(Locale.US, "%.1fs", elapsedSec)
        canvas.drawText(timerText, cx, cy - 14f * density, timerPaint)

        titlePaint.color = if (cancelArmed) redColor else Color.WHITE
        titlePaint.textSize = 17f * density
        val titleText = if (cancelArmed) "松开手指 · 取消录音" else "正在录音 · 松开结束"
        canvas.drawText(titleText, cx, cy + 16f * density, titlePaint)

        hintPaint.color = Color.argb(210, 225, 232, 242)
        hintPaint.textSize = 12f * density
        val hintText = if (cancelArmed) "下滑恢复录音" else "上滑取消"
        canvas.drawText(hintText, cx, cy + 38f * density, hintPaint)
    }
}
