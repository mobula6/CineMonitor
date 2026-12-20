package com.dsh.cinemonitor.ui

import android.view.animation.DecelerateInterpolator
import android.view.animation.Interpolator
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator

/**
 * 双端统一动效 token（契约 §2.5；对齐 iPad `UI/CMAnimation.h/.m`）。
 *
 * 全部常量集中定义于此，A1/A2/A4 不得各自硬编码时长/曲线。
 * 本 object 仅含常量与插值器工厂；所有 API 均为 Android API 21+（minSdk 29 安全）。
 */
object CmMotion {
    // ---------- 按压反馈（所有按钮/芯片/图标按钮） ----------
    const val MOTION_PRESS_IN_MS = 70L
    const val PRESS_IN_SCALE = 0.955f
    const val PRESS_IN_ALPHA = 0.88f
    const val MOTION_PRESS_OUT_MS = 180L
    const val PRESS_OUT_OVERSHOOT = 0.75f

    /** 拖动面抓取（ZoomRuler/TickRuler/FocusWheel/ViewportGesture/ScopeOverlay 拖示波器）：同 70/180ms，仅缩放差异。 */
    const val PRESS_GRAB_SCALE = 0.97f

    // ---------- 浮层入场/退场（QS、迷你配置、引导面板、连接页/诊断页内面板、PIN 框） ----------
    const val MOTION_OVERLAY_IN_MS = 220L
    const val OVERLAY_IN_SCALE_FROM = 0.97f
    const val OVERLAY_IN_TRANSLATE_Y_DP = 8f
    const val MOTION_OVERLAY_OUT_MS = 160L
    const val OVERLAY_OUT_SCALE_TO = 0.98f
    const val OVERLAY_OUT_TRANSLATE_Y_DP = 4f

    // ---------- 参数编辑器（§2.4 / P1-5 / P1-6） ----------
    const val MOTION_EDITOR_OPEN_MS = 240L
    const val MOTION_EDITOR_CLOSE_MS = 180L
    const val EDITOR_OTHER_SLOTS_FADE_MS = 160L
    const val EDITOR_TIMECODE_HIDE_MS = 140L

    // ---------- 纯净模式（P1-9） ----------
    const val MOTION_RAIL_MS = 200L
    const val MOTION_CLEAN_VIEWPORT_MS = 240L
    const val MOTION_CLEAN_FADE_MS = 200L

    // ---------- WB 色条 ----------
    const val MOTION_WB_SWEEP_MS = 220L

    // ---------- shader 动效（P2-2） ----------
    const val MOTION_PEAK_MIX_IN_MS = 180L
    const val MOTION_PEAK_MIX_OUT_MS = 120L
    const val MOTION_REVEAL_IN_MS = 220L
    const val MOTION_REVEAL_OUT_MS = 120L
    const val MOTION_FX_FADE_IN_MS = 160L
    const val MOTION_FX_FADE_OUT_MS = 120L

    // ---------- 音频电平表（P2-3） ----------
    const val METER_ATTACK_MS = 70L
    const val METER_RELEASE_MS = 150L
    const val METER_PEAK_HOLD_MS = 900L
    const val METER_PEAK_DECAY_DB_PER_SEC = 18f
    const val METER_CLIP_HOLD_MS = 1000L
    const val METER_REFRESH_HZ = 15
    const val METER_REFRESH_PERIOD_MS = 66.7f
    const val METER_SILENCE_TIMEOUT_MS = 300L
    const val METER_FLOOR_DB = -60f

    // ---------- 连接步骤（P1-1） ----------
    const val CONNECT_SLOW_HINT_MS = 5000L
    const val CONNECT_TIMEOUT_MS = 20000L

    // ---------- 参数轮盘 / 写入节流（P1-7 / P1-14） ----------
    const val SHUTTER_EMIT_INTERVAL_MS = 33L
    const val PARAM_WRITE_THROTTLE_MS = 66L
    const val PARAM_WRITE_TTL_MS = 2000L
    const val PARAM_SETTLE_WINDOW_MS = 300L
    const val SHUTTER_SETTLE_WINDOW_MS = 250L

    // ---------- 插值器工厂 ----------
    /** 按压进入：ease-out（DecelerateInterpolator）。 */
    fun pressInInterpolator(): Interpolator = DecelerateInterpolator()

    /** 按压松开：过冲回弹 1.1f（OvershootInterpolator(1.1f)）。 */
    fun pressOutInterpolator(): Interpolator = OvershootInterpolator(PRESS_OUT_OVERSHOOT)

    /** 浮层入场：ease-out cubic-bezier(0.2, 0.8, 0.2, 1)。 */
    fun overlayInInterpolator(): Interpolator = PathInterpolator(0.2f, 0.8f, 0.2f, 1f)

    /** 浮层退场：ease-out（标准 Decelerate）。 */
    fun overlayOutInterpolator(): Interpolator = DecelerateInterpolator()

    /** Match the iPad cubic opening and quadratic closing. */
    fun editorInterpolator(open: Boolean = true): Interpolator =
        DecelerateInterpolator(if (open) 1.5f else 1f)

    // Avoid a large first step on devices using a shortened animator scale.
    fun cleanViewportInterpolator(): Interpolator = PathInterpolator(.30f, .12f, .24f, 1f)
}
