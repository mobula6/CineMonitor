package com.dsh.cinemonitor.ui

/**
 * 单一主浮层协调器（契约 §2.3 / P0-1）。
 *
 * 可见性/标志由 [current] 派生：任一时刻至多一个顶层浮层状态；PIN 是 [OverlayState.ConnectionSheet]
 * 的子状态（`pinVisible`），连接页关闭时一并结束。
 *
 * [onTransition] 由 UI 层实现：关闭 `prev` 视图、打开 `next` 视图（同一帧内先关后开），
 * 更新 `topBar.activeSlot` 等。`reset()` 不触发该回调（release/语言刷新场景）。
 *
 * 纯 Kotlin 逻辑，无 Android 依赖，可 JVM 单测。
 */
enum class OverlayKind { NONE, PARAM_EDITOR, MINI_CONFIG, GUIDE_CONFIG, CAMERA_EXTRAS, QUICK_SETTINGS, CONNECTION_SHEET, DIAGNOSTICS }

sealed interface OverlayState {
    data object None : OverlayState
    data class ParamEditor(val slot: TopParamSlot) : OverlayState
    data class MiniConfig(val tool: MonitorTool) : OverlayState
    data object GuideConfig : OverlayState
    data object CameraExtras : OverlayState
    data object QuickSettings : OverlayState
    data object Diagnostics : OverlayState
    data class ConnectionSheet(val pinVisible: Boolean = false) : OverlayState

    /** 该状态对应的顶层浮层类型（NONE/PARAM_EDITOR/…）。 */
    val kind: OverlayKind
        get() = when (this) {
            None -> OverlayKind.NONE
            is ParamEditor -> OverlayKind.PARAM_EDITOR
            is MiniConfig -> OverlayKind.MINI_CONFIG
            GuideConfig -> OverlayKind.GUIDE_CONFIG
            CameraExtras -> OverlayKind.CAMERA_EXTRAS
            QuickSettings -> OverlayKind.QUICK_SETTINGS
            Diagnostics -> OverlayKind.DIAGNOSTICS
            is ConnectionSheet -> OverlayKind.CONNECTION_SHEET
        }
}

class OverlayCoordinator(private val onTransition: (prev: OverlayState, next: OverlayState) -> Unit) {

    var current: OverlayState = OverlayState.None
        private set

    val isAnyOpen: Boolean get() = current != OverlayState.None

    /** 当前顶层浮层类型（派生只读视图）。 */
    val currentKind: OverlayKind get() = current.kind

    /** PIN 模态是否可见（仅当连接页打开且 pinVisible=true）。 */
    val isPinVisible: Boolean get() = (current as? OverlayState.ConnectionSheet)?.pinVisible == true

    /** 当前打开的参数编辑器槽位（非参数编辑器时为 null）。 */
    val activeParamSlot: TopParamSlot? get() = (current as? OverlayState.ParamEditor)?.slot

    /** 当前打开的迷你配置工具（非迷你配置时为 null）。 */
    val activeMiniConfigTool: MonitorTool? get() = (current as? OverlayState.MiniConfig)?.tool

    /**
     * 打开 [next]：打开前先关闭当前（一次 transition prev→next，保证同帧先关后开）；
     * 与当前状态完全相同则 no-op（toggle 由调用方决定）。返回是否发生变化。
     */
    fun open(next: OverlayState): Boolean {
        if (next == current) return false
        val prev = current
        current = next
        onTransition(prev, next)
        return true
    }

    /** 仅当当前浮层类型匹配 [kind] 时关闭；返回是否发生变化。 */
    fun dismiss(kind: OverlayKind): Boolean {
        if (kind == OverlayKind.NONE) return false
        if (current.kind != kind) return false
        val prev = current
        current = OverlayState.None
        onTransition(prev, OverlayState.None)
        return true
    }

    /**
     * 返回键/空白点击：关闭最上层一层，返回是否有变化。
     * 顺序：PIN（先隐藏 PIN，保留连接页）→ ConnectionSheet → Diagnostics → CameraExtras →
     * GuideConfig → QuickSettings → ParamEditor → MiniConfig；由于单主浮层互斥，实际至多关闭当前层。
     */
    fun dismissTop(): Boolean {
        val prev = current
        val next: OverlayState = when (prev) {
            OverlayState.None -> return false
            is OverlayState.ConnectionSheet ->
                if (prev.pinVisible) prev.copy(pinVisible = false) else OverlayState.None
            is OverlayState.ParamEditor,
            is OverlayState.MiniConfig,
            OverlayState.GuideConfig,
            OverlayState.CameraExtras,
            OverlayState.QuickSettings,
            OverlayState.Diagnostics -> OverlayState.None
        }
        if (next == prev) return false
        current = next
        onTransition(prev, next)
        return true
    }

    /** 进入纯净模式/切换连接等场景一次清空（不触碰 toast）。 */
    fun dismissAll() {
        if (current == OverlayState.None) return
        val prev = current
        current = OverlayState.None
        onTransition(prev, OverlayState.None)
    }

    /** 不触发动画/回调的同步重置（release/语言刷新）。 */
    fun reset() {
        current = OverlayState.None
    }
}
