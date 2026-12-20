package com.dsh.cinemonitor.ui

import android.animation.ValueAnimator
import android.os.Handler
import android.os.Looper
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator

/**
 * Visual-only 0.35s hold-to-stop protection feedback.
 *
 * The existing record tap/hold handlers remain the sole command source. This component only
 * advances ring progress/core scale and resets on early release, cancellation, or eligibility loss.
 */
internal class RecordProtectionAnimator(
    private val onFrame: () -> Unit,
) {
    private enum class State { IDLE, HOLDING, COMPLETED }

    var eligible: Boolean = false
        private set
    var progress: Float = 0f
        private set
    var coreScale: Float = 1f
        private set
    var ringAlpha: Float = 0f
        private set

    private val handler = Handler(Looper.getMainLooper())
    private var state = State.IDLE
    private var holdAnimator: ValueAnimator? = null
    private var reboundAnimator: ValueAnimator? = null
    private var releaseAnimator: ValueAnimator? = null
    private var reboundRunning = false

    private val holdRunnable = Runnable {
        if (state == State.HOLDING && eligible) complete()
    }

    fun setEligible(value: Boolean) {
        if (eligible == value) return
        eligible = value
        if (value) return
        when (state) {
            State.HOLDING -> cancel()
            State.COMPLETED -> {
                state = State.IDLE
                startRingFade()
            }
            State.IDLE -> if (!reboundRunning && ringAlpha > 0.01f) startRingFade()
        }
    }

    fun begin() {
        if (!eligible) return
        stopAnimations()
        state = State.HOLDING
        progress = 0f
        coreScale = 1f
        ringAlpha = 1f
        onFrame()

        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = HOLD_MS
            interpolator = LinearInterpolator()
            addUpdateListener {
                if (state != State.HOLDING) return@addUpdateListener
                val value = it.animatedValue as Float
                progress = value
                val eased = 1f - (1f - value) * (1f - value)
                coreScale = 1f - 0.26f * eased
                onFrame()
            }
        }
        holdAnimator = animator
        animator.start()
        handler.removeCallbacks(holdRunnable)
        handler.postDelayed(holdRunnable, HOLD_MS)
    }

    private fun complete() {
        if (state != State.HOLDING) return
        state = State.COMPLETED
        handler.removeCallbacks(holdRunnable)
        cancelAnimator(holdAnimator)
        holdAnimator = null
        progress = 1f
        coreScale = 0.74f
        ringAlpha = 1f
        onFrame()

        stopRebound()
        reboundRunning = true
        val animator = ValueAnimator.ofFloat(0.74f, 1.12f, 1f).apply {
            duration = REBOUND_MS
            interpolator = DecelerateInterpolator(1.35f)
            addUpdateListener {
                if (!reboundRunning) return@addUpdateListener
                coreScale = it.animatedValue as Float
                onFrame()
            }
        }
        reboundAnimator = animator
        animator.start()
        handler.postDelayed({
            if (reboundAnimator === animator) {
                reboundRunning = false
                reboundAnimator = null
                coreScale = 1f
                onFrame()
            }
        }, REBOUND_MS)
    }

    fun cancel() {
        handler.removeCallbacks(holdRunnable)
        when (state) {
            State.HOLDING -> {
                state = State.IDLE
                cancelAnimator(holdAnimator)
                holdAnimator = null
                startEarlyReset()
            }
            State.COMPLETED -> {
                state = State.IDLE
                startRingFade()
            }
            State.IDLE -> if (!reboundRunning && ringAlpha > 0.01f) startRingFade()
        }
    }

    fun abort() {
        handler.removeCallbacks(holdRunnable)
        stopAnimations()
        state = State.IDLE
        progress = 0f
        coreScale = 1f
        ringAlpha = 0f
        onFrame()
    }

    private fun startEarlyReset() {
        cancelAnimator(releaseAnimator)
        val fromProgress = progress
        val fromScale = coreScale
        val fromAlpha = ringAlpha
        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = RESET_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                val t = it.animatedValue as Float
                val inv = 1f - t
                progress = fromProgress * inv
                coreScale = fromScale + (1f - fromScale) * t
                ringAlpha = fromAlpha * inv
                onFrame()
            }
        }
        releaseAnimator = animator
        animator.start()
    }

    private fun startRingFade() {
        cancelAnimator(releaseAnimator)
        val fromAlpha = ringAlpha
        val animator = ValueAnimator.ofFloat(fromAlpha, 0f).apply {
            duration = FADE_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                ringAlpha = it.animatedValue as Float
                onFrame()
            }
        }
        releaseAnimator = animator
        animator.start()
    }

    private fun stopAnimations() {
        handler.removeCallbacks(holdRunnable)
        cancelAnimator(holdAnimator)
        holdAnimator = null
        cancelAnimator(releaseAnimator)
        releaseAnimator = null
        stopRebound()
    }

    private fun stopRebound() {
        val animator = reboundAnimator
        reboundAnimator = null
        reboundRunning = false
        cancelAnimator(animator)
    }

    private fun cancelAnimator(animator: ValueAnimator?) {
        if (animator == null) return
        animator.removeAllUpdateListeners()
        animator.cancel()
    }

    companion object {
        const val HOLD_MS = 350L
        private const val REBOUND_MS = 210L
        private const val RESET_MS = 120L
        private const val FADE_MS = 130L
    }
}
