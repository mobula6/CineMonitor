package com.dsh.cinemonitor.ui

/** Two separate three-finger taps. Never commit while a finger is still down. */
internal class ThreeFingerDoubleTap(
    private val slop: Float,
    private val repeatSlop: Float,
    private val repeatMs: Long,
) {
    private val ids = IntArray(3)
    private val xs = FloatArray(3)
    private val ys = FloatArray(3)
    private var count = 0
    private var lifting = false
    private var started = 0L
    private var firstUp = -1L
    private var firstX = 0f
    private var firstY = 0f

    fun reset() {
        count = 0
        firstUp = -1L
    }

    fun begin(time: Long, id: Int, x: Float, y: Float) {
        if (count != 0 || time - firstUp > repeatMs) reset()
        started = time
        lifting = false
        count = 1
        ids[0] = id
        xs[0] = x
        ys[0] = y
    }

    fun add(id: Int, x: Float, y: Float) {
        if (count == 0 || lifting || count >= 3) return reset()
        ids[count] = id
        xs[count] = x
        ys[count] = y
        count++
    }

    fun sample(id: Int, x: Float, y: Float) {
        for (i in 0 until count) {
            if (ids[i] != id) continue
            val dx = x - xs[i]
            val dy = y - ys[i]
            if (dx*dx + dy*dy > slop*slop) reset()
            return
        }
    }

    fun lift() {
        lifting = true
        if (count != 3) reset()
    }

    fun finish(time: Long): Boolean {
        if (count != 3 || time-started !in 0L..300L) {
            reset()
            return false
        }
        count = 0
        val x = (xs[0]+xs[1]+xs[2])/3
        val y = (ys[0]+ys[1]+ys[2])/3
        val dx = x - firstX
        val dy = y - firstY
        if (firstUp >= 0 && started-firstUp in 0L..repeatMs && dx*dx+dy*dy <= repeatSlop*repeatSlop) {
            reset()
            return true
        }
        firstUp = time
        firstX = x
        firstY = y
        return false
    }
}
