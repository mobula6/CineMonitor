package com.dsh.cinemonitor.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 单一主浮层协调器单测（契约 §2.3 / P0-1）：
 * 8 类状态两两切换互斥、open 关闭前一层、dismiss(kind) 仅匹配关闭、dismissTop PIN→ConnectionSheet 顺序、
 * dismissAll/reset。
 */
class OverlayCoordinatorTest {

    private class Recorder {
        val transitions = mutableListOf<Pair<OverlayState, OverlayState>>()
        /** 模拟 UI 层可见集合：任一时刻至多一个浮层活跃。 */
        var active: OverlayState = OverlayState.None
        var maxActive = 0
        fun onTransition(prev: OverlayState, next: OverlayState) {
            transitions.add(prev to next)
            // 同一帧内先关后开：先关闭 prev，再打开 next
            if (prev != OverlayState.None && active == prev) active = OverlayState.None
            if (next != OverlayState.None) active = next
            if (active != OverlayState.None) maxActive = maxOf(maxActive, 1)
        }
    }

    private val states: List<OverlayState> = buildList {
        add(OverlayState.None)
        add(OverlayState.ParamEditor(TopParamSlot.FPS))
        add(OverlayState.ParamEditor(TopParamSlot.SHUTTER))
        add(OverlayState.ParamEditor(TopParamSlot.LENS))
        add(OverlayState.ParamEditor(TopParamSlot.ISO))
        add(OverlayState.ParamEditor(TopParamSlot.WB))
        for (t in MonitorTool.values()) add(OverlayState.MiniConfig(t))
        add(OverlayState.GuideConfig)
        add(OverlayState.CameraExtras)
        add(OverlayState.QuickSettings)
        add(OverlayState.Diagnostics)
        add(OverlayState.ConnectionSheet(pinVisible = false))
        add(OverlayState.ConnectionSheet(pinVisible = true))
    }

    @Test
    fun initialStateIsNone() {
        val c = OverlayCoordinator { _, _ -> }
        assertEquals(OverlayState.None, c.current)
        assertFalse(c.isAnyOpen)
        assertEquals(OverlayKind.NONE, c.currentKind)
        assertFalse(c.isPinVisible)
        assertNull(c.activeParamSlot)
        assertNull(c.activeMiniConfigTool)
        assertFalse(c.dismissTop())
        assertEquals(OverlayKind.NONE, OverlayState.None.kind)
    }

    @Test
    fun openClosesCurrentFirstAndKeepsSingleActiveOverlay() {
        // 关键状态 8 类（None + 7 种浮层类型）两两组合
        val kinds = listOf(
            OverlayState.None,
            OverlayState.ParamEditor(TopParamSlot.ISO),
            OverlayState.MiniConfig(MonitorTool.PEAKING),
            OverlayState.GuideConfig,
            OverlayState.CameraExtras,
            OverlayState.QuickSettings,
            OverlayState.ConnectionSheet(pinVisible = false),
            OverlayState.Diagnostics,
        )
        for (a in kinds) {
            for (b in kinds) {
                val rec = Recorder()
                val c = OverlayCoordinator(rec::onTransition)
                if (a != OverlayState.None) assertTrue(c.open(a))
                rec.transitions.clear()
                rec.active = c.current

                val changed = c.open(b)
                if (a == b) {
                    assertFalse("open same state must be no-op: $a", changed)
                    assertEquals(a, c.current)
                    assertTrue(rec.transitions.isEmpty())
                } else {
                    assertTrue("open $a -> $b must change", changed)
                    assertEquals(b, c.current)
                    // 恰好一次 transition，prev→next（同帧先关后开）
                    assertEquals(listOf(a to b), rec.transitions)
                    // 任一时刻只有一个活跃浮层
                    assertTrue(rec.active == OverlayState.None || rec.active == b)
                    assertTrue(rec.maxActive <= 1)
                }
                assertEquals(b == OverlayState.None, !c.isAnyOpen)
            }
        }
    }

    @Test
    fun allStatesExposeCorrectKindAndDerivedFlags() {
        for (slot in TopParamSlot.values()) {
            val s = OverlayState.ParamEditor(slot)
            assertEquals(OverlayKind.PARAM_EDITOR, s.kind)
            val c = OverlayCoordinator { _, _ -> }
            assertTrue(c.open(s))
            assertEquals(slot, c.activeParamSlot)
            assertNull(c.activeMiniConfigTool)
            assertEquals(OverlayKind.PARAM_EDITOR, c.currentKind)
        }
        for (tool in MonitorTool.values()) {
            val s = OverlayState.MiniConfig(tool)
            assertEquals(OverlayKind.MINI_CONFIG, s.kind)
            val c = OverlayCoordinator { _, _ -> }
            assertTrue(c.open(s))
            assertEquals(tool, c.activeMiniConfigTool)
            assertNull(c.activeParamSlot)
        }
        assertEquals(OverlayKind.GUIDE_CONFIG, OverlayState.GuideConfig.kind)
        assertEquals(OverlayKind.CAMERA_EXTRAS, OverlayState.CameraExtras.kind)
        assertEquals(OverlayKind.QUICK_SETTINGS, OverlayState.QuickSettings.kind)
        assertEquals(OverlayKind.DIAGNOSTICS, OverlayState.Diagnostics.kind)
        assertEquals(OverlayKind.CONNECTION_SHEET, OverlayState.ConnectionSheet().kind)
        assertEquals(OverlayKind.CONNECTION_SHEET, OverlayState.ConnectionSheet(true).kind)

        val c = OverlayCoordinator { _, _ -> }
        assertTrue(c.open(OverlayState.ConnectionSheet(pinVisible = true)))
        assertTrue(c.isPinVisible)
        assertTrue(c.isAnyOpen)
    }

    @Test
    fun dismissOnlyMatchesCurrentKind() {
        val rec = Recorder()
        val c = OverlayCoordinator(rec::onTransition)
        assertFalse(c.dismiss(OverlayKind.QUICK_SETTINGS))

        assertTrue(c.open(OverlayState.QuickSettings))
        assertFalse(c.dismiss(OverlayKind.PARAM_EDITOR))
        assertFalse(c.dismiss(OverlayKind.DIAGNOSTICS))
        assertFalse(c.dismiss(OverlayKind.NONE))
        assertEquals(OverlayState.QuickSettings, c.current)

        rec.transitions.clear()
        assertTrue(c.dismiss(OverlayKind.QUICK_SETTINGS))
        assertEquals(OverlayState.None, c.current)
        assertEquals(listOf(OverlayState.QuickSettings to OverlayState.None), rec.transitions)
        // 再次关闭返回 false
        assertFalse(c.dismiss(OverlayKind.QUICK_SETTINGS))

        // 连接页（含 PIN）按 CONNECTION_SHEET 关闭且 pin 一并清空
        assertTrue(c.open(OverlayState.ConnectionSheet(pinVisible = true)))
        assertTrue(c.dismiss(OverlayKind.CONNECTION_SHEET))
        assertEquals(OverlayState.None, c.current)
    }

    @Test
    fun dismissTopHidesPinThenSheetThenOtherOverlays() {
        val rec = Recorder()
        val c = OverlayCoordinator(rec::onTransition)

        assertTrue(c.open(OverlayState.ConnectionSheet(pinVisible = true)))
        rec.transitions.clear()
        // 1) 先隐藏 PIN，保留连接页
        assertTrue(c.dismissTop())
        assertEquals(OverlayState.ConnectionSheet(pinVisible = false), c.current)
        assertEquals(
            listOf(OverlayState.ConnectionSheet(pinVisible = true) to OverlayState.ConnectionSheet(pinVisible = false)),
            rec.transitions,
        )
        assertFalse(c.isPinVisible)
        // 2) 再关闭连接页
        rec.transitions.clear()
        assertTrue(c.dismissTop())
        assertEquals(OverlayState.None, c.current)
        assertEquals(
            listOf(OverlayState.ConnectionSheet(pinVisible = false) to OverlayState.None),
            rec.transitions,
        )
        // 3) 无浮层 → false
        assertFalse(c.dismissTop())

        // 其余浮层各自 dismissTop 回到 None
        val others = listOf(
            OverlayState.ParamEditor(TopParamSlot.WB),
            OverlayState.MiniConfig(MonitorTool.ZEBRA),
            OverlayState.GuideConfig,
            OverlayState.CameraExtras,
            OverlayState.QuickSettings,
            OverlayState.Diagnostics,
        )
        for (s in others) {
            assertTrue(c.open(s))
            assertTrue(c.dismissTop())
            assertEquals(OverlayState.None, c.current)
            assertFalse(c.dismissTop())
        }
    }

    @Test
    fun dismissAllClearsOnceAndHandlesNestedPin() {
        val rec = Recorder()
        val c = OverlayCoordinator(rec::onTransition)
        // 已为空时无 transition
        c.dismissAll()
        assertTrue(rec.transitions.isEmpty())

        assertTrue(c.open(OverlayState.ConnectionSheet(pinVisible = true)))
        rec.transitions.clear()
        c.dismissAll()
        assertEquals(OverlayState.None, c.current)
        assertFalse(c.isAnyOpen)
        assertEquals(listOf(OverlayState.ConnectionSheet(pinVisible = true) to OverlayState.None), rec.transitions)
        // 再次调用无变化
        rec.transitions.clear()
        c.dismissAll()
        assertTrue(rec.transitions.isEmpty())
    }

    @Test
    fun resetClearsWithoutTransition() {
        val rec = Recorder()
        val c = OverlayCoordinator(rec::onTransition)
        assertTrue(c.open(OverlayState.GuideConfig))
        rec.transitions.clear()
        c.reset()
        assertEquals(OverlayState.None, c.current)
        assertFalse(c.isAnyOpen)
        assertTrue(rec.transitions.isEmpty())
    }

    @Test
    fun openDifferentPinSheetIsNotNoOp() {
        val c = OverlayCoordinator { _, _ -> }
        assertTrue(c.open(OverlayState.ConnectionSheet(pinVisible = false)))
        assertTrue(c.open(OverlayState.ConnectionSheet(pinVisible = true)))
        assertTrue(c.isPinVisible)
        assertFalse(c.open(OverlayState.ConnectionSheet(pinVisible = true)))
        assertTrue(c.dismissTop())
        assertFalse(c.isPinVisible)
        assertEquals(OverlayState.ConnectionSheet(pinVisible = false), c.current)
    }

    @Test
    fun motionTokensMatchContract() {
        assertEquals(70L, CmMotion.MOTION_PRESS_IN_MS)
        assertEquals(0.955f, CmMotion.PRESS_IN_SCALE, 0f)
        assertEquals(0.88f, CmMotion.PRESS_IN_ALPHA, 0f)
        assertEquals(180L, CmMotion.MOTION_PRESS_OUT_MS)
        assertEquals(0.75f, CmMotion.PRESS_OUT_OVERSHOOT, 0f)
        assertEquals(0.97f, CmMotion.PRESS_GRAB_SCALE, 0f)
        assertEquals(220L, CmMotion.MOTION_OVERLAY_IN_MS)
        assertEquals(160L, CmMotion.MOTION_OVERLAY_OUT_MS)
        assertEquals(240L, CmMotion.MOTION_EDITOR_OPEN_MS)
        assertEquals(180L, CmMotion.MOTION_EDITOR_CLOSE_MS)
        assertEquals(240L, CmMotion.MOTION_CLEAN_VIEWPORT_MS)
        assertEquals(200L, CmMotion.MOTION_CLEAN_FADE_MS)
        assertEquals(220L, CmMotion.MOTION_WB_SWEEP_MS)
        assertEquals(180L, CmMotion.MOTION_PEAK_MIX_IN_MS)
        assertEquals(120L, CmMotion.MOTION_PEAK_MIX_OUT_MS)
        assertEquals(220L, CmMotion.MOTION_REVEAL_IN_MS)
        assertEquals(120L, CmMotion.MOTION_REVEAL_OUT_MS)
        assertEquals(160L, CmMotion.MOTION_FX_FADE_IN_MS)
        assertEquals(120L, CmMotion.MOTION_FX_FADE_OUT_MS)
        assertEquals(70L, CmMotion.METER_ATTACK_MS)
        assertEquals(150L, CmMotion.METER_RELEASE_MS)
        assertEquals(900L, CmMotion.METER_PEAK_HOLD_MS)
        assertEquals(18f, CmMotion.METER_PEAK_DECAY_DB_PER_SEC, 0f)
        assertEquals(1000L, CmMotion.METER_CLIP_HOLD_MS)
        assertEquals(15, CmMotion.METER_REFRESH_HZ)
        assertEquals(66.7f, CmMotion.METER_REFRESH_PERIOD_MS, 0.01f)
        assertEquals(5000L, CmMotion.CONNECT_SLOW_HINT_MS)
        assertEquals(20000L, CmMotion.CONNECT_TIMEOUT_MS)
    }
}
