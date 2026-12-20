package com.dsh.cinemonitor.ui

import com.dsh.cinemonitor.media.AudioLevels
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max

/**
 * 音频电平表平滑器（P2-3 / 契约 §2.5 / §7 P2-3；纯 JVM 可单测，不依赖 Android 类型）。
 *
 * 语义（与 iPad `CMMeterSmoother` 对齐）：
 * - 电平（RMS）一阶指数平滑：`target = (clipped ? 0 : db).coerceIn(-60, 0)`；
 *   `alpha = 1 - exp(-dt / tau)`，`tau = attack 70ms`（target > cur）/ `release 150ms`（target <= cur）；
 *   `dt` 取 `(sampleTs - lastSampleTs).coerceIn(1, 200)`（ms）。
 * - 峰值保持：新包峰值 >= 当前峰值 → 更新并设 `holdUntil = now + 900ms`；否则超过 hold 后按 18 dB/s 衰减
 *   （下限 -60），衰减时间以调用方传入的 `nowMs` 为准（单调时钟）。
 * - clipped：任一通道置位后保持到 `now + 1000ms`；同时该通道电平/峰值目标按 0 dBFS 处理。
 * - 静默超时：[tick] 时若距上次样本 `> 300ms`，目标按 -60 继续平滑（release），峰值仍按 900ms 保持后衰减。
 * - 输出去抖：[feed]/[tick] 仅在输出相对上次发生有意义变化（> 0.01 dB 或 clipped 翻转）时返回非 null，
 *   其余返回 null（调用方据此避免无效 invalidate）。
 */
class AudioMeterSmoother {

    data class Output(
        val leftDb: Float,
        val rightDb: Float,
        val peakLeftDb: Float,
        val peakRightDb: Float,
        val clippedLeft: Boolean,
        val clippedRight: Boolean,
    )

    private var leftDb = FLOOR
    private var rightDb = FLOOR
    private var peakLeftDb = FLOOR
    private var peakRightDb = FLOOR

    private var clippedLeftUntilMs = NO_TS
    private var clippedRightUntilMs = NO_TS
    private var peakLeftHoldUntilMs = 0L
    private var peakRightHoldUntilMs = 0L

    private var lastPeakAdvanceMs = NO_TS
    private var lastSampleTsMs = NO_TS
    /** 最近一次新包的到达时刻（nowMs 时钟），用于 >300ms 静默超时判定（与 sampleTs 时钟解耦）。 */
    private var lastSampleWallMs = NO_TS
    private var lastTickMs = NO_TS
    private var lastNowMs = 0L
    private var hasSample = false

    private var lastEmitted = Output(FLOOR, FLOOR, FLOOR, FLOOR, false, false)

    fun reset() {
        leftDb = FLOOR
        rightDb = FLOOR
        peakLeftDb = FLOOR
        peakRightDb = FLOOR
        clippedLeftUntilMs = NO_TS
        clippedRightUntilMs = NO_TS
        peakLeftHoldUntilMs = 0L
        peakRightHoldUntilMs = 0L
        lastPeakAdvanceMs = NO_TS
        lastSampleTsMs = NO_TS
        lastSampleWallMs = NO_TS
        lastTickMs = NO_TS
        lastNowMs = 0L
        hasSample = false
        lastEmitted = Output(FLOOR, FLOOR, FLOOR, FLOOR, false, false)
    }

    /** 当前快照（不推进时间）。 */
    fun snapshot(): Output = Output(
        leftDb = leftDb,
        rightDb = rightDb,
        peakLeftDb = peakLeftDb,
        peakRightDb = peakRightDb,
        clippedLeft = lastNowMs < clippedLeftUntilMs,
        clippedRight = lastNowMs < clippedRightUntilMs,
    )

    /**
     * 输入一个新样本。
     * @param levels 最新电平（`timestampMs > 0` 时作为平滑 dt 的 sampleTs；否则以 `nowMs` 代替）
     * @param nowMs 单调时钟（ms），用于峰值保持/衰减与 clipped 保持判定
     * @return 输出发生变化时返回新快照，否则 null
     */
    fun feed(levels: AudioLevels, nowMs: Long): Output? {
        advancePeaks(nowMs)
        val sampleTs = if (levels.timestampMs > 0L) levels.timestampMs else nowMs
        val dtMs: Float = if (lastSampleTsMs == NO_TS) {
            1f
        } else {
            (sampleTs - lastSampleTsMs).coerceIn(1L, MAX_DT_MS).toFloat()
        }
        lastSampleTsMs = sampleTs
        lastSampleWallMs = nowMs
        lastTickMs = nowMs
        hasSample = true

        val clippedL = levels.leftClipped
        val clippedR = levels.rightClipped
        val lTarget = if (clippedL) 0f else sanitizeDb(levels.leftRmsDb)
        val rTarget = if (clippedR) 0f else sanitizeDb(levels.rightRmsDb)
        leftDb = approach(leftDb, lTarget, dtMs)
        rightDb = approach(rightDb, rTarget, dtMs)

        if (clippedL) clippedLeftUntilMs = nowMs + CLIP_HOLD_MS
        if (clippedR) clippedRightUntilMs = nowMs + CLIP_HOLD_MS

        val lPeak = if (clippedL) 0f else sanitizeDb(levels.leftPeakDb)
        val rPeak = if (clippedR) 0f else sanitizeDb(levels.rightPeakDb)
        if (lPeak >= peakLeftDb) {
            peakLeftDb = lPeak
            peakLeftHoldUntilMs = nowMs + PEAK_HOLD_MS
        }
        if (rPeak >= peakRightDb) {
            peakRightDb = rPeak
            peakRightHoldUntilMs = nowMs + PEAK_HOLD_MS
        }
        return emitIfChanged(nowMs)
    }

    /**
     * 无新样本时推进时间：峰值 900ms 保持后按 18 dB/s 衰减；距上次样本 > 300ms 后电平平滑回 -60；
     * clipped 保持到期后清除。@return 输出发生变化时返回新快照，否则 null
     */
    fun tick(nowMs: Long): Output? {
        advancePeaks(nowMs)
        if (hasSample) {
            if (nowMs - lastSampleWallMs > SILENCE_TIMEOUT_MS) {
                val prev = if (lastTickMs == NO_TS) nowMs else lastTickMs
                val dtMs = if (nowMs > prev) (nowMs - prev).coerceIn(1L, MAX_DT_MS).toFloat() else 1f
                leftDb = approach(leftDb, FLOOR, dtMs)
                rightDb = approach(rightDb, FLOOR, dtMs)
            }
        }
        lastTickMs = if (lastTickMs == NO_TS) nowMs else max(lastTickMs, nowMs)
        return emitIfChanged(nowMs)
    }

    private fun advancePeaks(nowMs: Long) {
        if (lastPeakAdvanceMs == NO_TS) {
            lastPeakAdvanceMs = nowMs
            return
        }
        val prev = lastPeakAdvanceMs
        if (nowMs > prev) {
            val refL = max(prev, peakLeftHoldUntilMs)
            if (nowMs > refL) {
                val decay = CmMotion.METER_PEAK_DECAY_DB_PER_SEC * ((nowMs - refL).toFloat() / 1000f)
                peakLeftDb = max(FLOOR, peakLeftDb - decay)
            }
            val refR = max(prev, peakRightHoldUntilMs)
            if (nowMs > refR) {
                val decay = CmMotion.METER_PEAK_DECAY_DB_PER_SEC * ((nowMs - refR).toFloat() / 1000f)
                peakRightDb = max(FLOOR, peakRightDb - decay)
            }
            lastPeakAdvanceMs = nowMs
        }
    }

    private fun approach(cur: Float, target: Float, dtMs: Float): Float {
        if (target == cur) return cur
        val tau = if (target > cur) CmMotion.METER_ATTACK_MS.toFloat() else CmMotion.METER_RELEASE_MS.toFloat()
        val alpha = 1f - exp((-dtMs / tau).toDouble()).toFloat()
        return (cur + (target - cur) * alpha).coerceIn(FLOOR, 0f)
    }

    private fun sanitizeDb(db: Float): Float =
        if (db.isNaN()) FLOOR else db.coerceIn(FLOOR, 0f)

    private fun emitIfChanged(nowMs: Long): Output? {
        val clippedL = nowMs < clippedLeftUntilMs
        val clippedR = nowMs < clippedRightUntilMs
        lastNowMs = nowMs
        val changed = abs(leftDb - lastEmitted.leftDb) > EPS_DB ||
            abs(rightDb - lastEmitted.rightDb) > EPS_DB ||
            abs(peakLeftDb - lastEmitted.peakLeftDb) > EPS_DB ||
            abs(peakRightDb - lastEmitted.peakRightDb) > EPS_DB ||
            clippedL != lastEmitted.clippedLeft ||
            clippedR != lastEmitted.clippedRight
        if (!changed) return null
        val out = Output(leftDb, rightDb, peakLeftDb, peakRightDb, clippedL, clippedR)
        lastEmitted = out
        return out
    }

    companion object {
        private const val NO_TS = Long.MIN_VALUE
        private const val MAX_DT_MS = 200L
        private const val FLOOR = -60f // CmMotion.METER_FLOOR_DB
        private const val EPS_DB = 0.01f
        private val PEAK_HOLD_MS = CmMotion.METER_PEAK_HOLD_MS
        private val CLIP_HOLD_MS = CmMotion.METER_CLIP_HOLD_MS
        private val SILENCE_TIMEOUT_MS = CmMotion.METER_SILENCE_TIMEOUT_MS
    }
}
