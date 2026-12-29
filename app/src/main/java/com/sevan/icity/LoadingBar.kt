package com.sevan.icity

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.animation.DecelerateInterpolator

/**
 * Top loading hairline in the style of mobile Safari / SFSafariViewController:
 * a slim capsule pinned under the status bar, a soft gray track and a brand-blue fill
 * that eases towards the real WebView progress instead of jumping in 10% steps.
 *
 * Browser-like rules:
 *  - never flashes for navigations shorter than [SHOW_DELAY_MS];
 *  - once visible it only fills monotonically, then eases to full and fades out;
 *  - [cancel] hides instantly (used when an error panel replaces the page).
 */
internal class LoadingBar(context: Context) : View(context) {
    private val trackPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(32, 28, 28, 30) }
    private val fillPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#3D7FD3") }
    private val rect = RectF()
    private val handler = Handler(Looper.getMainLooper())

    private var fraction = 0f
    private var latest = 0f
    private var active = false
    private var shown = false
    private var fillAnim: ValueAnimator? = null
    private var fadeAnim: ValueAnimator? = null

    /** True between [begin] and [complete] / [cancel]. */
    val isActive: Boolean
        get() = active

    private val showNow = Runnable {
        if (!active || shown) return@Runnable
        shown = true
        visibility = View.VISIBLE
        fraction = latest.coerceAtLeast(MIN_FRACTION)
        alpha = 0f
        invalidate()
        animateAlpha(0f, 1f, FADE_IN_MS, DecelerateInterpolator())
        handler.postDelayed(creep, CREEP_TICK_MS)
    }

    // Safari-like creep: while the page is stalled waiting on the network the bar keeps
    // inching forward (never past MAX_CREEP_FRACTION) instead of freezing at the last jump.
    private val creep = object : Runnable {
        override fun run() {
            if (!active || !shown) return
            val next = (fraction + CREEP_STEP).coerceAtMost(MAX_CREEP_FRACTION)
            if (next > latest) {
                latest = next
                animateFraction(next, CREEP_MS)
            }
            handler.postDelayed(this, CREEP_TICK_MS)
        }
    }

    init {
        visibility = View.GONE
        alpha = 0f
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /** A main-frame navigation started. */
    fun begin() {
        if (active) return
        active = true
        shown = false
        fraction = 0f
        latest = 0f
        alpha = 0f
        handler.removeCallbacks(showNow)
        handler.postDelayed(showNow, SHOW_DELAY_MS)
    }

    /** WebView progress update, 0..100. */
    fun advance(percent: Int) {
        if (!active) return
        if (percent >= 100) {
            complete()
            return
        }
        val target = (percent / 100f).coerceIn(MIN_FRACTION, MAX_RUNNING_FRACTION)
        if (target <= latest) return
        latest = target
        if (!shown) return
        animateFraction(target, PROGRESS_MS)
    }

    /** Navigation finished: ease to full, fade out, reset. */
    fun complete() {
        if (!active) return
        active = false
        handler.removeCallbacks(showNow)
        if (!shown) {
            reset()
            return
        }
        animateFraction(1f, FINISH_MS) {
            animateAlpha(alpha, 0f, FADE_OUT_MS, DecelerateInterpolator()) { reset() }
        }
    }

    /** Abort without finishing (error panel, page swap, detach). */
    fun cancel() {
        active = false
        handler.removeCallbacks(showNow)
        reset()
    }

    private fun reset() {
        handler.removeCallbacks(showNow)
        handler.removeCallbacks(creep)
        val f = fillAnim
        fillAnim = null
        f?.cancel()
        val a = fadeAnim
        fadeAnim = null
        a?.cancel()
        shown = false
        fraction = 0f
        latest = 0f
        alpha = 0f
        visibility = View.GONE
        invalidate()
    }

    private fun animateFraction(target: Float, duration: Long, onEnd: (() -> Unit)? = null) {
        val prev = fillAnim
        fillAnim = null
        prev?.cancel()
        val from = fraction
        if (target <= from) {
            onEnd?.invoke()
            return
        }
        val anim =
            ValueAnimator.ofFloat(from, target).apply {
                this.duration = duration
                interpolator = DecelerateInterpolator(1.6f)
                addUpdateListener {
                    fraction = it.animatedValue as Float
                    invalidate()
                }
                addListener(
                    object : AnimatorListenerAdapter() {
                        override fun onAnimationEnd(a: Animator) {
                            if (fillAnim !== a) return
                            fillAnim = null
                            onEnd?.invoke()
                        }
                    }
                )
            }
        fillAnim = anim
        anim.start()
    }

    private fun animateAlpha(
        from: Float,
        to: Float,
        duration: Long,
        interpolator: TimeInterpolator,
        onEnd: (() -> Unit)? = null,
    ) {
        val prev = fadeAnim
        fadeAnim = null
        prev?.cancel()
        alpha = from
        val anim =
            ValueAnimator.ofFloat(from, to).apply {
                this.duration = duration
                this.interpolator = interpolator
                addUpdateListener { alpha = it.animatedValue as Float }
                addListener(
                    object : AnimatorListenerAdapter() {
                        override fun onAnimationEnd(a: Animator) {
                            if (fadeAnim !== a) return
                            fadeAnim = null
                            onEnd?.invoke()
                        }
                    }
                )
            }
        fadeAnim = anim
        anim.start()
    }

    override fun onDraw(canvas: Canvas) {
        if (!shown) return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val r = h / 2f
        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, r, r, trackPaint)
        val fillW = (w * fraction).coerceAtLeast(h).coerceAtMost(w)
        if (fillW > 0f) {
            rect.set(0f, 0f, fillW, h)
            canvas.drawRoundRect(rect, r, r, fillPaint)
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        cancel()
    }

    private companion object {
        const val SHOW_DELAY_MS = 140L
        const val FADE_IN_MS = 140L
        const val PROGRESS_MS = 300L
        const val FINISH_MS = 170L
        const val FADE_OUT_MS = 180L
        const val MIN_FRACTION = 0.05f
        const val MAX_RUNNING_FRACTION = 0.96f
        const val CREEP_TICK_MS = 450L
        const val CREEP_MS = 450L
        const val CREEP_STEP = 0.012f
        const val MAX_CREEP_FRACTION = 0.86f
    }
}
