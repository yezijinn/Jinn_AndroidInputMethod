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
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import java.util.Locale

/** 候选栏录音条与右侧停止/取消控件的统一尺寸（dp） */
private object VoiceHoldBarSpec {
    const val STOP_WIDTH_DP = 64f
    const val STOP_GAP_DP = 6f
    const val CANCEL_SLOT_WIDTH_DP = 50f
    const val CANCEL_END_MARGIN_DP = 4f
    const val CANCEL_PILL_WIDTH_DP = 40f
    const val CANCEL_PILL_HEIGHT_DP = 26f
}

/**
 * 语音录音时叠在候选栏原有宽高内的轻量水柱进度条。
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
    private val stopPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stopTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }

    private var elapsedSec = 0f
    private var cancelArmed = false
    private var modelLabel = ""
    private var tapMode = false
    private var redColor = Color.parseColor("#FF5A5F")
    private var plateColor = Color.argb(235, 24, 28, 36)

    private var cachedWidth = 0
    private var cachedCancel = false
    private var cachedTap = false
    private var barShader: LinearGradient? = null

    init {
        isClickable = false
        isFocusable = false
        visibility = GONE
    }

    /**
     * 连续录音态（finger 已抬起、speakTapMode）切为可点击的录音条：
     * 右侧显示高对比「停止」按钮，整条可点击并消费触摸；按住态保持不可点击、不抢手势。
     * 计时每 100ms 刷新时只 invalidate，不更新 contentDescription，避免读屏反复播报。
     */
    fun setTapMode(tapMode: Boolean) {
        if (this.tapMode != tapMode) {
            this.tapMode = tapMode
            invalidate()
        }
        if (isClickable != tapMode) isClickable = tapMode
        val desc = if (tapMode) "停止录音" else null
        if (contentDescription != desc) contentDescription = desc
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
        tapMode: Boolean = false,
    ) {
        this.elapsedSec = elapsedSec.coerceAtLeast(0f)
        this.cancelArmed = cancelArmed
        this.modelLabel = modelLabel
        this.redColor = redColor
        this.plateColor = plateColor
        setTapMode(tapMode)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val density = resources.displayMetrics.density
        bgPaint.color = plateColor
        canvas.drawRect(0f, 0f, w, h, bgPaint)

        val controlsW = if (tapMode) {
            (VoiceHoldBarSpec.STOP_WIDTH_DP + VoiceHoldBarSpec.STOP_GAP_DP +
                VoiceHoldBarSpec.CANCEL_SLOT_WIDTH_DP + VoiceHoldBarSpec.CANCEL_END_MARGIN_DP) * density
        } else {
            0f
        }
        val leftW = if (tapMode) (w - controlsW).coerceAtLeast(1f) else w

        val progress = (elapsedSec / 24f).coerceIn(0f, 1f)
        val fillW = (leftW * progress).coerceAtLeast(
            if (elapsedSec > 0f) 4f * density else 0f,
        ).coerceAtMost(leftW)

        if (cachedWidth != width || cachedCancel != cancelArmed || cachedTap != tapMode || barShader == null) {
            cachedWidth = width
            cachedCancel = cancelArmed
            cachedTap = tapMode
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
            barShader = LinearGradient(0f, 0f, leftW, 0f, colors, null, Shader.TileMode.CLAMP)
        }

        if (fillW > 0f) {
            barPaint.shader = barShader
            canvas.drawRect(0f, 0f, fillW, h, barPaint)
            barPaint.shader = null

            // 水柱内流动的柔和波纹光带（由 100ms 计时驱动，零额外动画线程）
            val phase = (elapsedSec * 0.65f) % 1f
            val waveW = (fillW * 0.35f).coerceAtLeast(24f * density)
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
            val lineH = 2.5f * density
            barPaint.color = if (cancelArmed) redColor else Color.parseColor("#4A8FD1")
            canvas.drawRect(0f, h - lineH, fillW, h, barPaint)
        }

        val lum = 0.299 * Color.red(plateColor) + 0.587 * Color.green(plateColor) + 0.114 * Color.blue(plateColor)
        val unfillColor = when {
            cancelArmed -> redColor
            lum > 140.0 -> Color.parseColor("#1A1D24")
            else -> Color.WHITE
        }
        textPaint.textSize = 15f * density
        val maxTextW = (leftW - 24f * density).coerceAtLeast(1f)
        val rawLabel = if (tapMode) {
            String.format(Locale.US, "%.1fs · %s", elapsedSec, modelLabel.ifBlank { "语音识别" })
        } else {
            modelLabel.ifBlank { "语音识别" }
        }
        val label = TextUtils.ellipsize(
            rawLabel,
            textPaint,
            maxTextW,
            TextUtils.TruncateAt.END,
        ).toString()
        val fm = textPaint.fontMetrics
        val textY = h * 0.5f - (fm.ascent + fm.descent) * 0.5f
        val centerTextX = leftW * 0.5f

        // 双段裁切：水柱已覆盖区恒画高对比白字，未覆盖区按底板亮度 / 取消红绘制
        if (fillW > 0f) {
            canvas.save()
            canvas.clipRect(0f, 0f, fillW, h)
            textPaint.color = Color.WHITE
            canvas.drawText(label, centerTextX, textY, textPaint)
            canvas.restore()
        }
        if (fillW < leftW) {
            canvas.save()
            canvas.clipRect(fillW, 0f, leftW, h)
            textPaint.color = unfillColor
            canvas.drawText(label, centerTextX, textY, textPaint)
            canvas.restore()
        }

        if (tapMode) {
            val stopRight = w - (VoiceHoldBarSpec.CANCEL_END_MARGIN_DP + VoiceHoldBarSpec.CANCEL_SLOT_WIDTH_DP +
                VoiceHoldBarSpec.STOP_GAP_DP) * density
            val stopLeft = stopRight - VoiceHoldBarSpec.STOP_WIDTH_DP * density
            val stopTop = 8f * density
            val stopBottom = h - 8f * density
            val stopRadius = 12f * density
            stopPaint.color = redColor
            canvas.drawRoundRect(stopLeft, stopTop, stopRight, stopBottom, stopRadius, stopRadius, stopPaint)
            stopTextPaint.color = Color.WHITE
            stopTextPaint.textSize = 15f * density
            val stopFm = stopTextPaint.fontMetrics
            val stopTextY = (stopTop + stopBottom) * 0.5f - (stopFm.ascent + stopFm.descent) * 0.5f
            canvas.drawText("停止", (stopLeft + stopRight) * 0.5f, stopTextY, stopTextPaint)
        }
    }
}

/**
 * 连续录音态候选栏右侧的独立「取消」按钮。
 *
 * 仅占据停止键右侧的 50dp 槽位（整槽可点，满足触控面积），视觉上只画一枚 40×26dp 的小圆角描边胶囊；
 * 画在独立视图里而不是画进录音条，触摸与读屏才会与「停止」分离成两个动作。
 * 按住态保持 GONE 且不可点；抬手切连续态后才显现。
 */
internal class VoiceHoldCancelButton(context: Context) : View(context) {

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }

    private var tapMode = false
    private var plateColor = Color.argb(235, 24, 28, 36)

    init {
        isClickable = false
        isFocusable = false
        visibility = GONE
    }

    fun attachTo(parent: ViewGroup, heightPx: Int): VoiceHoldCancelButton {
        val density = resources.displayMetrics.density
        val lp = FrameLayout.LayoutParams(
            (VoiceHoldBarSpec.CANCEL_SLOT_WIDTH_DP * density).toInt(),
            heightPx,
            Gravity.END or Gravity.CENTER_VERTICAL,
        )
        lp.marginEnd = (VoiceHoldBarSpec.CANCEL_END_MARGIN_DP * density).toInt()
        parent.addView(this, lp)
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

    fun update(tapMode: Boolean, plateColor: Int) {
        var dirty = false
        if (this.plateColor != plateColor) {
            this.plateColor = plateColor
            dirty = true
        }
        if (this.tapMode != tapMode) {
            this.tapMode = tapMode
            visibility = if (tapMode) VISIBLE else GONE
            dirty = true
        }
        if (isClickable != tapMode) isClickable = tapMode
        val desc = if (tapMode) "取消录音" else null
        if (contentDescription != desc) contentDescription = desc
        if (dirty) invalidate()
    }

    fun hide() {
        update(false, plateColor)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!tapMode) return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val density = resources.displayMetrics.density
        val lum = 0.299 * Color.red(plateColor) + 0.587 * Color.green(plateColor) + 0.114 * Color.blue(plateColor)
        val darkPlate = lum <= 140.0
        val pillW = minOf(VoiceHoldBarSpec.CANCEL_PILL_WIDTH_DP * density, (w - 4f * density).coerceAtLeast(1f))
        val pillH = minOf(VoiceHoldBarSpec.CANCEL_PILL_HEIGHT_DP * density, (h - 8f * density).coerceAtLeast(1f))
        val left = (w - pillW) * 0.5f
        val top = (h - pillH) * 0.5f
        val right = left + pillW
        val bottom = top + pillH
        val radius = pillH * 0.5f

        fillPaint.color = if (isPressed) {
            Color.argb(120, 128, 128, 128)
        } else {
            Color.argb(52, 128, 128, 128)
        }
        canvas.drawRoundRect(left, top, right, bottom, radius, radius, fillPaint)

        outlinePaint.strokeWidth = 1.2f * density
        outlinePaint.color = if (darkPlate) {
            Color.argb(205, 255, 255, 255)
        } else {
            Color.argb(160, 26, 29, 36)
        }
        canvas.drawRoundRect(left, top, right, bottom, radius, radius, outlinePaint)

        textPaint.color = if (darkPlate) Color.WHITE else Color.parseColor("#1A1D24")
        textPaint.textSize = 13f * density
        val fm = textPaint.fontMetrics
        val textY = (top + bottom) * 0.5f - (fm.ascent + fm.descent) * 0.5f
        canvas.drawText("取消", (left + right) * 0.5f, textY, textPaint)
    }
}

/**
 * 语音录音时叠在原有拼音按键区域内的半透明文字提示遮罩。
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
    private var tapMode = false

    init {
        isClickable = false
        isFocusable = false
        visibility = GONE
    }

    fun setTapMode(tapMode: Boolean) {
        if (this.tapMode != tapMode) {
            this.tapMode = tapMode
            invalidate()
        }
        if (isClickable != tapMode) isClickable = tapMode
        val desc = if (tapMode) "停止录音" else null
        if (contentDescription != desc) contentDescription = desc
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
        setTapMode(false)
        visibility = VISIBLE
        invalidate()
    }

    fun update(elapsedSec: Float, cancelArmed: Boolean, tapMode: Boolean = false) {
        this.elapsedSec = elapsedSec.coerceAtLeast(0f)
        this.cancelArmed = cancelArmed
        setTapMode(tapMode)
        invalidate()
    }

    fun stop() {
        setTapMode(false)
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
        val titleText = when {
            cancelArmed -> "松开手指 · 取消录音"
            tapMode -> "正在录音 · 点按停止"
            else -> "正在录音 · 松开结束"
        }
        canvas.drawText(titleText, cx, cy + 16f * density, titlePaint)

        hintPaint.color = Color.argb(210, 225, 232, 242)
        hintPaint.textSize = 12f * density
        val hintText = when {
            cancelArmed -> "下滑恢复录音"
            tapMode -> "轻点此处或上方停止键结束"
            else -> "上滑取消"
        }
        canvas.drawText(hintText, cx, cy + 38f * density, hintPaint)
    }
}
