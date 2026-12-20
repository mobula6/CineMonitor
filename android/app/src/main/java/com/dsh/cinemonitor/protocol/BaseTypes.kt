package com.dsh.cinemonitor.protocol

/**
 * 基础层冻结的协议/UI 共享类型（契约 §4.3 A / §5 P1-1 / P1-14）。
 *
 * 本文件由基础层拥有；A2/A3/A4 只读引用，不得各自重复定义同名枚举/数据类。
 */

/** 连接阶段（对齐 iPad `CMConnectionPhase`）。 */
enum class ConnectionPhase { IDLE, SCANNING, CONNECTING, AUTHENTICATING, NEGOTIATING, ERROR }

/** 连接步骤（对齐 iPad `CMConnectionStep`）；UI 用 `conn.step.*` 本地化键展示。 */
enum class ConnectionStep { NONE, WS, HELLO, PIN, SDP, ICE, DTLS, DATA_CHANNEL, PROTO_HELLO, PREVIEW }

/** 参数写入失败错误码（对齐 iPad `CMWriteErrorCode`）。 */
enum class WriteErrorCode { UNKNOWN, INVALID_VALUE, OUT_OF_RANGE, READ_ONLY, TIMEOUT, DISCONNECTED, SEND_FAILED }

/**
 * 参数写入失败信息（对齐 iPad `CMWriteFailureInfo`）。
 *
 * [paramKey] 取值：`"iso"`、`"wb"`、`"tint"`、`"shutter"`、`"focus"`、`"ev"`、`"stabilization"`、
 * `"aperture"`、`"light"`、`"ae_pref"`。
 * [statusCode] 为协议 status；超时/发送失败为 -1。
 */
data class WriteFailureInfo(
    val propertyId: Int,
    val paramKey: String,
    val targetValue: Double? = null,
    val rangeMin: Double? = null,
    val rangeMax: Double? = null,
    val isAuto: Boolean = false,
    val errorCode: WriteErrorCode = WriteErrorCode.UNKNOWN,
    val statusCode: Int = -1,
    val reason: String = "",
)
