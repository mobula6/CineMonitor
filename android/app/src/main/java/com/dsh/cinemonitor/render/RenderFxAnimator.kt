package com.dsh.cinemonitor.render

/**
 * 渲染侧特效动效时基（P2-2 / 契约 §2.5，纯 Kotlin，可 JVM 单测；不依赖 Android 类型）。
 *
 * 由 `GlesMonitorRenderer` 在渲染线程每帧调用 [update] 推进；[State.animating] 为 true 时渲染器
 * 以 ~16ms 间隔自调度重绘，动画结束后自动停止（无帧冻结时不再空转）。
 *
 * 时间轴（默认值与 `ui/CmMotion` 冻结 token 一致，渲染器显式传入 `CmMotion.MOTION_*`）：
 * - 峰值混合 uPeakingMix：开 180ms（0 → `RenderConfig.peakingMix`），关 120ms（→ 0）；
 * - 径向揭示 uReveal：任一特效由关到开 220ms（0 → 1，中心 dist=0 向四角扩散），全关 120ms（→ 0）；
 * - 伪色/斑马混合 uFalseColorMix / uZebraMix：开 160ms（0 → 1），关 120ms（→ 0）。
 *
 * 关闭时先动画 mix → 0，再在下一帧撤销 shader 特性 flag（`peakingActive/falseColorActive/
 * zebraActive/zebraMidActive` 在淡出完成前保持 true），避免关闭瞬间硬切。
 * uReveal 为非持久化瞬态动效；[RenderConfig.peakingMix] 是用户选择的强度目标值。
 */
class RenderFxAnimator(
    private val timing: Timing = Timing(),
) {
    data class Timing(
        val peakMixInMs: Long = 180L,
        val peakMixOutMs: Long = 120L,
        val revealInMs: Long = 220L,
        val revealOutMs: Long = 120L,
        val fxFadeInMs: Long = 160L,
        val fxFadeOutMs: Long = 120L,
    )

    /** 一帧的动效状态快照：uniform 值 + 有效特性开关。 */
    data class State(
        val peakingMix: Float,
        val reveal: Float,
        val falseColorMix: Float,
        val zebraMix: Float,
        /** 峰值特性是否仍需保留（开启中或淡出未完成）。 */
        val peakingActive: Boolean,
        /** 伪色特性是否仍需保留（开启中或淡出未完成）。 */
        val falseColorActive: Boolean,
        /** 斑马特性是否仍需保留（开启中或淡出未完成）。 */
        val zebraActive: Boolean,
        /** 斑马中阈值（肤色）特性是否仍需保留。 */
        val zebraMidActive: Boolean,
        /** 是否仍处于动画中（渲染器据此决定是否继续自调度下一帧）。 */
        val animating: Boolean,
    )

    private class Ramp {
        var value: Float = 0f
        private var from: Float = 0f
        private var target: Float = 0f
        private var startNs: Long = 0L
        private var durationMs: Long = 0L
        private var started: Boolean = false

        val animating: Boolean get() = started && durationMs > 0L

        fun reset() {
            value = 0f
            from = 0f
            target = 0f
            startNs = 0L
            durationMs = 0L
            started = false
        }

        /** 设定新目标；目标变化时从当前值重新开始 `durMs` 线性动画（可中断，不跳回 0/1）。 */
        fun setTarget(newTarget: Float, nowNs: Long, durMs: Long) {
            if (started && newTarget == target) return
            started = true
            from = value
            target = newTarget
            startNs = nowNs
            if (newTarget == value) {
                durationMs = 0L
                value = newTarget
            } else {
                durationMs = if (durMs > 0L) durMs else 0L
                if (durationMs == 0L) value = newTarget
            }
        }

        /** 推进到 nowNs；返回是否仍在动画中。 */
        fun update(nowNs: Long): Boolean {
            if (!started || durationMs <= 0L) return false
            val elapsedMs = (nowNs - startNs) / 1_000_000.0
            if (elapsedMs <= 0.0) {
                value = from
                return from != target
            }
            val t = (elapsedMs / durationMs.toDouble()).coerceIn(0.0, 1.0).toFloat()
            value = from + (target - from) * t
            if (t >= 1f) {
                value = target
                durationMs = 0L
                return false
            }
            return true
        }
    }

    private val peaking = Ramp()
    private val reveal = Ramp()
    private val falseColor = Ramp()
    private val zebra = Ramp()
    private val zebraMid = Ramp()

    private var peakingActive = false
    private var falseColorActive = false
    private var zebraActive = false
    private var zebraMidActive = false
    private var prevAnyOn = false

    private var lastState = State(
        peakingMix = 0f,
        reveal = 0f,
        falseColorMix = 0f,
        zebraMix = 0f,
        peakingActive = false,
        falseColorActive = false,
        zebraActive = false,
        zebraMidActive = false,
        animating = false,
    )

    val state: State get() = lastState

    fun reset() {
        peaking.reset()
        reveal.reset()
        falseColor.reset()
        zebra.reset()
        zebraMid.reset()
        peakingActive = false
        falseColorActive = false
        zebraActive = false
        zebraMidActive = false
        prevAnyOn = false
        lastState = State(0f, 0f, 0f, 0f, false, false, false, false, false)
    }

    /**
     * 以 [nowNs]（单调纳秒时钟，通常为 `System.nanoTime()`）推进一帧并返回最新状态。
     * 相同目标重复调用不会重启动画；可在任意时刻用新配置打断（从当前值继续）。
     */
    fun update(cfg: RenderConfig, nowNs: Long): State {
        val peakingOn = cfg.peakingEnabled
        val falseColorOn = cfg.falseColorEnabled
        val zebraOn = cfg.zebraEnabled
        val zebraMidOn = zebraOn && cfg.zebraMidEnabled
        val anyOn = peakingOn || falseColorOn || zebraOn

        // 径向揭示：任一特效由关到开时 0→1；全部关闭时 1→0
        if (anyOn && !prevAnyOn) {
            reveal.setTarget(1f, nowNs, timing.revealInMs)
        } else if (!anyOn && prevAnyOn) {
            reveal.setTarget(0f, nowNs, timing.revealOutMs)
        }
        prevAnyOn = anyOn

        if (peakingOn) {
            peakingActive = true
            val target = if (cfg.peakingMix.isNaN()) 1f else cfg.peakingMix.coerceIn(0f, 1f)
            peaking.setTarget(target, nowNs, timing.peakMixInMs)
        } else if (peakingActive) {
            peaking.setTarget(0f, nowNs, timing.peakMixOutMs)
        }

        if (falseColorOn) {
            falseColorActive = true
            falseColor.setTarget(1f, nowNs, timing.fxFadeInMs)
        } else if (falseColorActive) {
            falseColor.setTarget(0f, nowNs, timing.fxFadeOutMs)
        }

        if (zebraOn) {
            zebraActive = true
            zebra.setTarget(1f, nowNs, timing.fxFadeInMs)
        } else if (zebraActive) {
            zebra.setTarget(0f, nowNs, timing.fxFadeOutMs)
        }

        if (zebraMidOn) {
            zebraMidActive = true
            zebraMid.setTarget(1f, nowNs, timing.fxFadeInMs)
        } else if (zebraMidActive) {
            zebraMid.setTarget(0f, nowNs, timing.fxFadeOutMs)
        }

        val pAnim = peaking.update(nowNs)
        val rAnim = reveal.update(nowNs)
        val fAnim = falseColor.update(nowNs)
        val zAnim = zebra.update(nowNs)
        val zmAnim = zebraMid.update(nowNs)

        // 淡出完成 → 撤销特性 flag（先动画 mix→0，再关 flag）
        if (!peakingOn && peakingActive && !peaking.animating && peaking.value <= 0f) {
            peaking.value = 0f
            peakingActive = false
        }
        if (!falseColorOn && falseColorActive && !falseColor.animating && falseColor.value <= 0f) {
            falseColor.value = 0f
            falseColorActive = false
        }
        if (!zebraOn && zebraActive && !zebra.animating && zebra.value <= 0f) {
            zebra.value = 0f
            zebraActive = false
        }
        if (!zebraMidOn && zebraMidActive && !zebraMid.animating && zebraMid.value <= 0f) {
            zebraMid.value = 0f
            zebraMidActive = false
        }

        val st = State(
            peakingMix = peaking.value.coerceIn(0f, 1f),
            reveal = reveal.value.coerceIn(0f, 1f),
            falseColorMix = falseColor.value.coerceIn(0f, 1f),
            zebraMix = zebra.value.coerceIn(0f, 1f),
            peakingActive = peakingActive,
            falseColorActive = falseColorActive,
            zebraActive = zebraActive,
            zebraMidActive = zebraMidActive,
            animating = pAnim || rAnim || fAnim || zAnim || zmAnim,
        )
        lastState = st
        return st
    }
}
