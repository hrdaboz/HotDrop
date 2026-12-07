package com.hotdrop.android.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator

/**
 * SHAREit-inspired animated concentric cobalt pulse ring + circular progress indicator.
 */
class TransferPulseView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var pulsePhase = 0f
    private var progressPct = 0f
    private var active = false
    private var completed = false

    private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xFF1A73FF.toInt()
    }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xFFE2E8F0.toInt()
    }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = 0xFF1A73FF.toInt()
    }
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFFEBF2FF.toInt()
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        color = 0xFF0F172A.toInt()
        isFakeBoldText = true
    }

    private val arcBounds = RectF()
    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1500L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            pulsePhase = it.animatedValue as Float
            invalidate()
        }
    }

    fun setTransferState(progressPercent: Int, isTransferring: Boolean, isCompleted: Boolean) {
        progressPct = progressPercent.coerceIn(0, 100).toFloat()
        active = isTransferring
        completed = isCompleted
        arcPaint.color = if (isCompleted) 0xFF16A34A.toInt() else 0xFF1A73FF.toInt()
        corePaint.color = if (isCompleted) 0xFFECFDF5.toInt() else 0xFFEBF2FF.toInt()
        if (isTransferring && !animator.isRunning) {
            animator.start()
        } else if (!isTransferring && animator.isRunning) {
            animator.cancel()
        }
        invalidate()
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w / 2f
        val cy = h / 2f
        val maxR = minOf(w, h) * 0.46f
        val ringR = maxR * 0.66f
        val density = resources.displayMetrics.density

        if (active) {
            for (i in 0..1) {
                val p = (pulsePhase + i * 0.5f) % 1f
                val r = ringR + (maxR - ringR) * p
                ripplePaint.strokeWidth = (2.5f * density) * (1f - p * 0.6f)
                ripplePaint.alpha = ((1f - p) * 140).toInt().coerceIn(0, 255)
                canvas.drawCircle(cx, cy, r, ripplePaint)
            }
        }

        canvas.drawCircle(cx, cy, ringR - 4f * density, corePaint)

        val strokeW = 7f * density
        trackPaint.strokeWidth = strokeW
        arcPaint.strokeWidth = strokeW
        arcBounds.set(cx - ringR, cy - ringR, cx + ringR, cy + ringR)
        canvas.drawOval(arcBounds, trackPaint)

        val sweep = (progressPct / 100f) * 360f
        if (sweep > 0f) {
            canvas.drawArc(arcBounds, -90f, sweep, false, arcPaint)
        }

        textPaint.textSize = 20f * density
        val label = if (completed) "100%" else "${progressPct.toInt()}%"
        val textY = cy - (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText(label, cx, textY, textPaint)
    }
}
