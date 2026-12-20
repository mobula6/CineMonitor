package com.dsh.cinemonitor.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.TextView
import com.dsh.cinemonitor.protocol.CameraState
import com.dsh.cinemonitor.protocol.SessionState
import kotlin.math.roundToInt

/** Only camera feedback drives the tally. The hold animation never changes it. */
internal class CleanRecordingHud(context: Context, attrs: AttributeSet? = null) : FrameLayout(context, attrs) {
    private val density = resources.displayMetrics.density
    private fun px(v: Int) = (v*density).roundToInt()
    private val border = Paint().apply {
        color = CmTheme.RECORD_RED
        style = Paint.Style.STROKE
        strokeWidth = px(4).toFloat()
    }
    private val indicator = RecordButtonView(context).apply {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = INVISIBLE
    }
    private val duration = TextView(context).apply {
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        typeface = CmTheme.sansBold
        CmTheme.tabular(this)
        textSize = 17f
        setSingleLine()
        background = roundedBox(0xd9000000.toInt(), radiusPx = px(4).toFloat())
        visibility = INVISIBLE
    }
    private val tutorial = TextView(context).apply {
        gravity = Gravity.CENTER
        setTextColor(CmTheme.TEXT_PRIMARY)
        typeface = CmTheme.sansMedium
        textSize = 14f
        setPadding(px(14),px(9),px(14),px(9))
        background = roundedBox(0xe6181818.toInt(), radiusPx = px(5).toFloat())
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        visibility = INVISIBLE
    }
    init {
        setWillNotDraw(false)
        addView(duration, LayoutParams(px(112),px(30),Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin=px(9) })
        addView(indicator, LayoutParams(px(72),px(72),Gravity.CENTER))
        addView(tutorial, LayoutParams(LayoutParams.WRAP_CONTENT,LayoutParams.WRAP_CONTENT,Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            setMargins(px(12),0,px(12),px(28))
        })
    }

    private var camera: CameraState? = null
    private var tally = false
    val showsClock: Boolean get() = tally
    private var paused = false
    private val hideHint = Runnable { tutorial.visibility = INVISIBLE }
    private val tick = Runnable { updateClock() }
    private val hideRing = Runnable { indicator.visibility = INVISIBLE }
    private val ids = IntArray(3)
    private val xs = FloatArray(3)
    private val ys = FloatArray(3)
    private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var holding = false
    private var stop = false
    var onCommand: ((stop: Boolean) -> Unit)? = null

    // Non-interactive even over the hint or timer. ViewportGestureView owns the complete pointer stream.
    override fun dispatchTouchEvent(ev: MotionEvent) = false

    fun showFirstHint() {
        val prefs = context.getSharedPreferences("monitor.ui", Context.MODE_PRIVATE)
        if (prefs.getBoolean("cleanRecordHintSeen",false)) return
        tutorial.text = L10n.string(context,"clean.record_hint")
        tutorial.visibility = VISIBLE
        prefs.edit().putBoolean("cleanRecordHintSeen",true).apply()
        postDelayed(hideHint,5000L)
    }

    fun bind(state: MonitorUiState) {
        val connected = state.sessionState == SessionState.PREVIEWING || state.sessionState == SessionState.CONNECTED
        val cam = state.cameraState.takeIf { connected }
        val live = cam?.isRecording == true
        val isPaused = live && cam?.isRecordingPaused == true
        val old = camera
        camera = cam
        if (cam == null || old == null || old.isRecording != live || isPaused != paused ||
            old.localRecordStartedMonotonicMs != cam.localRecordStartedMonotonicMs) cancelHold()
        val changed = live != tally || paused != isPaused ||
            (isPaused && old?.lastRecordedDurationSeconds != cam?.lastRecordedDurationSeconds) ||
            old?.recordingStartSystemSeconds != cam?.recordingStartSystemSeconds ||
            old?.localRecordStartedMonotonicMs != cam?.localRecordStartedMonotonicMs
        tally = live
        paused = isPaused
        if (!changed) return
        removeCallbacks(tick)
        duration.visibility = if (live) VISIBLE else INVISIBLE
        if (live) updateClock()
        invalidate()
    }

    private fun updateClock() {
        val cam = camera ?: return
        if (!tally) return
        val ms = if (paused) cam.lastRecordedDurationSeconds * 1000L else cam.recordingElapsedMs()
        duration.setTextIfChanged(recordingClockText(ms,paused))
        if (!paused) postDelayed(tick, 1000L-ms%1000L)
    }

    override fun onDraw(canvas: Canvas) {
        if (!tally) return
        val inset = border.strokeWidth/2f
        canvas.drawRect(inset,inset,width-inset,height-inset,border)
    }

    private val fire = Runnable {
        if (!holding) return@Runnable
        if (camera?.isRecording != stop || !isShown || !hasWindowFocus()) {
            cancelHold()
            return@Runnable
        }
        holding = false
        // Let the existing record ring finish its rebound before hiding it.
        postDelayed(hideRing,220L)
        onCommand?.invoke(stop)
    }

    fun beginHold(ev: MotionEvent) {
        val cam = camera ?: return
        if (holding || ev.pointerCount != 3 || !isShown || !hasWindowFocus()) return
        for (i in 0..2) {
            ids[i] = ev.getPointerId(i)
            xs[i] = ev.getX(i)
            ys[i] = ev.getY(i)
        }
        stop = cam.isRecording
        holding = true
        removeCallbacks(hideRing)
        indicator.visibility = VISIBLE
        // Position feedback clear of the user's fingers.
        val cy = (ys[0]+ys[1]+ys[2])/3
        val y = if (cy >= height*.5f) height*.28f else height*.72f
        indicator.translationY = y.coerceIn(px(80).toFloat(), (height-px(80)).coerceAtLeast(px(80)).toFloat()) - height*.5f
        indicator.beginGestureFeedback(stop)
        postDelayed(fire, RecordProtectionAnimator.HOLD_MS)
    }

    fun checkMovement(ev: MotionEvent) {
        if (!holding) return
        if (ev.pointerCount != 3) return cancelHold()
        for (i in 0..2) {
            val p = ev.findPointerIndex(ids[i])
            if (p < 0) return cancelHold()
            for (sample in 0..ev.historySize) {
                val dx = (if(sample==ev.historySize) ev.getX(p) else ev.getHistoricalX(p,sample)) - xs[i]
                val dy = (if(sample==ev.historySize) ev.getY(p) else ev.getHistoricalY(p,sample)) - ys[i]
                if (dx*dx+dy*dy > slop*slop) return cancelHold()
            }
        }
    }

    fun cancelHold() {
        if (!holding) return
        holding = false
        removeCallbacks(fire)
        indicator.cancelGestureFeedback()
        postDelayed(hideRing,140L)
    }

    fun reset() {
        cancelHold()
        removeCallbacks(tick)
        removeCallbacks(hideHint)
        removeCallbacks(hideRing)
        camera = null
        tally = false
        paused = false
        duration.visibility = INVISIBLE
        indicator.visibility = INVISIBLE
        tutorial.visibility = INVISIBLE
        invalidate()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) cancelHold()
    }

    override fun onDetachedFromWindow() {
        reset()
        super.onDetachedFromWindow()
    }
}

internal fun recordingClockText(ms: Long, paused: Boolean): String {
    val seconds = ms.coerceAtLeast(0L) / 1000L
    return (if (paused) "Ⅱ " else "") + String.format(java.util.Locale.US,"%02d:%02d:%02d",
        seconds/3600, seconds/60%60, seconds%60)
}
