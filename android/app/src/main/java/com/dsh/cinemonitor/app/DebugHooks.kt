package com.dsh.cinemonitor.app

import android.os.Handler
import com.dsh.cinemonitor.protocol.PreviewProfile
import com.dsh.cinemonitor.protocol.SessionState
import com.dsh.cinemonitor.protocol.ShutterDisplayMode
import java.util.Locale

/**
 * Debug-only 自动验证/诊断序列（对应 iPad `CMSessionCoordinator.m` 的 `CM_DEBUG_VERIFY_LENS_ZOOM` /
 * `CM_DEBUG_VERIFY_V042` / `CM_DEBUG_RECORD_DIAG`，全部通过 debug-only Intent extra 触发）。
 *
 * 所有日志经 [SessionController.debugLog] 写入诊断日志与 `filesDir/cinemonitor_perf.log`（需 `cm_rec_diag` 或
 * `cm_debug_record_diag` 打开 perf 日志；诊断日志始终记录）。release 构建不触发（[DebugOptions.parse] 返回 null）。
 */
internal class DebugHooks(private val session: SessionController, private val handler: Handler) {

    private var verifyLensZoom = false
    private var verifyV042 = false
    private var recordDiagAuto = false

    private var verifyStarted = false
    private var recordDiagStarted = false
    private var recordDiagGen = 0L
    private var recordDiagWeStartedRecording = false
    private var recordDiagStopped = false

    private val pending = ArrayList<Runnable>()

    fun configure(verifyLensZoom: Boolean, verifyV042: Boolean, recordDiag: Boolean) {
        this.verifyLensZoom = verifyLensZoom
        this.verifyV042 = verifyV042
        this.recordDiagAuto = recordDiag
    }

    private fun log(line: String) = session.debugLog(line)

    private fun at(delayMs: Long, block: () -> Unit) {
        lateinit var r: Runnable
        r = Runnable {
            pending.remove(r)
            try {
                block()
            } catch (t: Throwable) {
                log("[DIAG_ABORT] hook_error ${t.javaClass.simpleName}: ${t.message ?: ""}")
            }
        }
        pending.add(r)
        handler.postDelayed(r, delayMs)
    }

    fun cancelAll() {
        pending.forEach { handler.removeCallbacks(it) }
        pending.clear()
    }

    // =====================================================================
    // CM_DEBUG_VERIFY_LENS_ZOOM=1
    // =====================================================================

    fun onConnected() {
        if (verifyStarted) return
        if (verifyLensZoom) {
            verifyStarted = true
            scheduleLensAndZoomVerification()
        } else if (verifyV042) {
            verifyStarted = true
            scheduleV042Verification()
        }
    }

    private fun scheduleLensAndZoomVerification() {
        at(3000L) {
            val st = session.currentCameraState
            val lensDesc = st.availableLenses.joinToString(", ") { l ->
                String.format(
                    Locale.US, "%s(%s,front=%d,opt=%.1fx,z=%.1f..%.1f)",
                    l.cameraId, l.lensKind.name, if (l.isFront) 1 else 0,
                    l.opticalZoomFactor, l.minZoomFactor, l.maxZoomFactor,
                )
            }
            log(
                String.format(
                    Locale.US,
                    "[LENS_TEST] lenses=%s | stops=%s | active=%s(front=%d) zoom=%.2fx range=%.2f..%.2f",
                    lensDesc, st.rearOpticalZoomStops.joinToString("/"), st.activeCameraId ?: "",
                    if (st.isFrontCameraActive) 1 else 0, st.zoomFactor, st.currentZoomMin, st.currentZoomMax,
                ),
            )

            fun logZoomStep(tag: String, target: Float) {
                val cur = session.currentCameraState
                val zc = session.currentZoomState
                log(
                    String.format(
                        Locale.US,
                        "[%s] target=%.2fx -> actual=%.2fx active=%s front=%d locked=%d eq=%dmm writeFails=%d",
                        tag, target, cur.zoomFactor, cur.activeCameraId ?: "",
                        if (cur.isFrontCameraActive) 1 else 0, if (zc.isLensLocked) 1 else 0,
                        zc.equivalentFocalLengthMm, session.currentWriteFailCount,
                    ),
                )
            }

            var t = 1000L
            // Case 1: up-switch 0.5 -> 0.8 -> 1.0 -> 1.5 -> 2.0
            for (z in floatArrayOf(0.5f, 0.8f, 1.0f, 1.5f, 2.0f)) {
                val zz = z
                at(t) { session.protocol.jumpToGlobalZoom(zz) }
                at(t + 1300L) { logZoomStep("UP_SWITCH", zz) }
                t += 1600L
            }
            // Case 2: down-switch 1.0 -> 0.8 -> 0.55 -> 0.5
            for (z in floatArrayOf(1.0f, 0.8f, 0.55f, 0.5f)) {
                val zz = z
                at(t) { session.protocol.jumpToGlobalZoom(zz) }
                at(t + 1300L) { logZoomStep("DOWN_SWITCH", zz) }
                t += 1600L
            }
            // Case 3: 0.55x -> 1.0x re-up-switch
            at(t) { session.protocol.jumpToGlobalZoom(0.55f) }
            at(t + 1400L) {
                logZoomStep("REUP_PRE", 0.55f)
                session.protocol.jumpToGlobalZoom(1.0f)
            }
            at(t + 2800L) { logZoomStep("REUP_POST", 1.0f) }
            t += 3200L
            // Case 4: rapid bidirectional drag burst
            val burst = floatArrayOf(0.55f, 0.72f, 0.91f, 1.12f, 1.45f, 0.85f, 0.60f, 1.25f)
            at(t) {
                session.protocol.beginZoomInteraction()
                for (i in burst.indices) {
                    val bz = burst[i]
                    val isLast = i == burst.size - 1
                    at(i * 45L) {
                        if (isLast) session.protocol.endZoomInteraction(bz) else session.protocol.updateTargetGlobalZoom(bz)
                    }
                }
            }
            at(t + 1800L) { logZoomStep("RAPID_DRAG", 1.25f) }
            t += 2200L
            // Case 5: quick buttons + front <-> rear toggle
            at(t) { session.protocol.jumpToGlobalZoom(0.5f) }
            at(t + 1400L) {
                logZoomStep("QUICK_0.5X", 0.5f)
                session.protocol.jumpToGlobalZoom(1.0f)
            }
            at(t + 2800L) {
                logZoomStep("QUICK_1.0X", 1.0f)
                session.protocol.toggleFrontRearCamera()
            }
            at(t + 4400L) {
                logZoomStep("FRONT_ON", 1.0f)
                session.protocol.toggleFrontRearCamera()
            }
            at(t + 6000L) {
                logZoomStep("FRONT_OFF", 1.0f)
                log(String.format(Locale.US, "[VERIFY_DONE] totalWriteFails=%d", session.currentWriteFailCount))
            }
        }
    }

    // =====================================================================
    // CM_DEBUG_VERIFY_V042=1
    // =====================================================================

    private fun scheduleV042Verification() {
        at(3000L) {
            val st = session.currentCameraState
            val origFpsNum = if (st.fpsNum != 0) st.fpsNum else 60
            val origFpsDen = if (st.fpsDen != 0) st.fpsDen else 1
            val origShutterAuto = st.shutterAuto
            val origShutterDen = if (st.shutterSpeedDen != 0) st.shutterSpeedDen else 60
            val origShutterMode = st.shutterDisplayMode
            val labels = st.availableShootingFrameRates.joinToString(",") { it.displayLabel }
            log(
                String.format(
                    Locale.US,
                    "[V042_INIT] origFPS=%d/%d availFPS=[%s] origShutter=%s(auto=%d,mode=%s) activeCam=%s zoom=%.2fx",
                    origFpsNum, origFpsDen, labels, st.formattedShutter(),
                    if (origShutterAuto) 1 else 0, origShutterMode.name, st.activeCameraId ?: "", st.zoomFactor,
                ),
            )

            // Phase 1: preview profile 30P -> 60P -> 30P -> 24P -> 30P
            at(1000L) {
                log("[V042_STEP] Switching preview profile -> 60P")
                session.protocol.applyPreviewProfile(PreviewProfile.FPS60)
            }
            at(7000L) {
                val ms = session.media.currentStats()
                log(
                    String.format(
                        Locale.US, "[V042_60P_CHECK] profile=%s stats_fps=%.1f dec_avg=%.2fms",
                        session.protocol.previewProfile.name, ms.videoFps, ms.pipeline.decodeAvgMs,
                    ),
                )
                log("[V042_STEP] Switching preview profile -> 30P")
                session.protocol.applyPreviewProfile(PreviewProfile.AUTO_CAP30)
            }
            at(12000L) {
                val ms = session.media.currentStats()
                log(String.format(Locale.US, "[V042_30P_CHECK] profile=%s stats_fps=%.1f", session.protocol.previewProfile.name, ms.videoFps))
                log("[V042_STEP] Switching preview profile -> 24P")
                session.protocol.applyPreviewProfile(PreviewProfile.FPS24)
            }
            at(17000L) {
                val ms = session.media.currentStats()
                log(String.format(Locale.US, "[V042_24P_CHECK] profile=%s stats_fps=%.1f", session.protocol.previewProfile.name, ms.videoFps))
                log("[V042_STEP] Switching preview profile -> 30P")
                session.protocol.applyPreviewProfile(PreviewProfile.AUTO_CAP30)
            }

            // Phase 2: zoom 0.55x -> 1.0x
            at(22000L) { session.protocol.jumpToGlobalZoom(0.55f) }
            at(24000L) {
                val c = session.currentCameraState
                log(String.format(Locale.US, "[V042_ZOOM_DOWN] target=0.55x -> actual=%.2fx active=%s writeFails=%d", c.zoomFactor, c.activeCameraId ?: "", session.currentWriteFailCount))
                session.protocol.jumpToGlobalZoom(1.0f)
            }
            at(26000L) {
                val c = session.currentCameraState
                log(String.format(Locale.US, "[V042_ZOOM_UP] target=1.00x -> actual=%.2fx active=%s writeFails=%d", c.zoomFactor, c.activeCameraId ?: "", session.currentWriteFailCount))
            }

            // Phase 3: shutter angle <-> speed + restore
            at(27000L) {
                session.protocol.setShutterDisplayMode(ShutterDisplayMode.ANGLE)
                session.protocol.setShutterAngle(180.0f, false)
            }
            at(29000L) {
                val c = session.currentCameraState
                log(
                    String.format(
                        Locale.US, "[V042_SHUTTER_ANGLE] target=180deg -> formatted=%s speedDen=%d angle=%.1f auto=%d",
                        c.formattedShutter(), c.shutterSpeedDen, c.shutterAngle, if (c.shutterAuto) 1 else 0,
                    ),
                )
                session.protocol.setShutterDisplayMode(ShutterDisplayMode.SPEED)
                session.protocol.setShutterSpeedDenominator(120, false)
            }
            at(31000L) {
                val c = session.currentCameraState
                log(
                    String.format(
                        Locale.US, "[V042_SHUTTER_SPEED] target=1/120 -> formatted=%s speedDen=%d angle=%.1f auto=%d",
                        c.formattedShutter(), c.shutterSpeedDen, c.shutterAngle, if (c.shutterAuto) 1 else 0,
                    ),
                )
                session.protocol.setShutterDisplayMode(origShutterMode)
                session.protocol.setShutterSpeedDenominator(origShutterDen, origShutterAuto)
            }

            // Phase 4: shooting FPS switch + restore
            val testFps = if (origFpsNum == 30 && origFpsDen == 1) 24 else 30
            at(32000L) { session.protocol.setFrameRate(testFps, 1) }
            at(34000L) {
                val c = session.currentCameraState
                log(
                    String.format(
                        Locale.US, "[V042_SHOOT_FPS] target=%d -> actual=%d/%d formatted=%s",
                        testFps, c.fpsNum, c.fpsDen, c.formattedShootingFrameRate,
                    ),
                )
                session.protocol.setFrameRate(origFpsNum, origFpsDen)
            }
            at(36000L) {
                val c = session.currentCameraState
                log(
                    String.format(
                        Locale.US, "[V042_RESTORED] fps=%d/%d shutter=%s(auto=%d) active=%s zoom=%.2fx totalWriteFails=%d",
                        c.fpsNum, c.fpsDen, c.formattedShutter(), if (c.shutterAuto) 1 else 0,
                        c.activeCameraId ?: "", c.zoomFactor, session.currentWriteFailCount,
                    ),
                )
            }
        }
    }

    // =====================================================================
    // CM_DEBUG_RECORD_DIAG=1（自动录制诊断序列 + 25s 安全停录）
    // =====================================================================

    fun maybeStartRecordDiagOnPreviewing() {
        if (!recordDiagAuto || recordDiagStarted) return
        recordDiagStarted = true
        recordDiagGen++
        val gen = recordDiagGen
        log("[DIAG_PHASE] previewing_wait gen=$gen")
        at(6000L) { recordDiagBeginIdle(gen) }
    }

    private fun recordDiagBeginIdle(gen: Long) {
        if (gen != recordDiagGen) return
        if (session.currentSessionState != SessionState.PREVIEWING) {
            log("[DIAG_ABORT] not_previewing state=${session.currentSessionState.name}")
            return
        }
        if (session.currentCameraState.isRecording) {
            log("[DIAG_ABORT] camera_already_recording")
            return
        }
        log("[DIAG_PHASE] idle_start")
        at(10000L) { recordDiagBeginRecording(gen) }
    }

    private fun recordDiagBeginRecording(gen: Long) {
        if (gen != recordDiagGen) return
        if (session.currentSessionState != SessionState.PREVIEWING) {
            log("[DIAG_ABORT] not_previewing_before_rec state=${session.currentSessionState.name}")
            return
        }
        if (session.currentCameraState.isRecording) {
            log("[DIAG_ABORT] camera_already_recording_before_rec")
            return
        }
        log("[DIAG_PHASE] rec_start")
        recordDiagWeStartedRecording = true
        recordDiagStopped = false
        session.protocol.startRecording(dimScreen = false)
        // 安全网：确认/停止路径失效时绝不把手机留在录制状态
        at(25000L) {
            if (gen != recordDiagGen) return@at
            if (recordDiagWeStartedRecording && !recordDiagStopped) {
                recordDiagStopped = true
                log("[DIAG_SAFETY_STOP] rec_safety_timeout")
                session.protocol.stopRecording()
            }
        }
        recordDiagWaitRecording(true, 20, gen)
    }

    private fun recordDiagWaitRecording(want: Boolean, retries: Int, gen: Long) {
        if (gen != recordDiagGen) return
        val actual = session.currentCameraState.isRecording
        if (actual == want) {
            if (want) {
                log("[DIAG_PHASE] rec_confirmed")
                at(15000L) { recordDiagEndRecording(gen) }
            } else {
                recordDiagStopped = true
                log("[DIAG_PHASE] stop_confirmed")
                at(5000L) {
                    if (gen != recordDiagGen) return@at
                    log("[DIAG_PHASE] diag_done")
                    at(1000L) { if (gen == recordDiagGen) session.debugDisconnectClean() }
                }
            }
            return
        }
        if (retries <= 0) {
            if (want) {
                log("[DIAG_ABORT] rec_confirm_timeout")
                if (!recordDiagStopped) {
                    recordDiagStopped = true
                    session.protocol.stopRecording()
                }
            } else {
                log("[DIAG_ABORT] stop_confirm_timeout")
                recordDiagStopped = true
            }
            return
        }
        at(250L) { recordDiagWaitRecording(want, retries - 1, gen) }
    }

    private fun recordDiagEndRecording(gen: Long) {
        if (gen != recordDiagGen) return
        if (!recordDiagWeStartedRecording || recordDiagStopped) return
        log("[DIAG_PHASE] rec_end")
        recordDiagStopped = true
        session.protocol.stopRecording()
        recordDiagWaitRecording(false, 20, gen)
    }

    /** 进程优雅退出前：若调试自动录制在录则先停录（对应 iPad shutdownCleanly 的 [DIAG_SAFETY_STOP]）。 */
    fun onShutdown() {
        recordDiagGen++
        cancelAll()
        if (recordDiagWeStartedRecording && !recordDiagStopped) {
            recordDiagStopped = true
            log("[DIAG_SAFETY_STOP] shutdown_before_stop")
            try {
                session.protocol.stopRecording()
            } catch (_: Throwable) {
            }
        }
    }
}
