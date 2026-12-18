package com.dsh.cinemonitor.diag

import com.dsh.cinemonitor.settings.AppLanguage

/**
 * 诊断日志契约（实现方：诊断工程师；默认实现 [DiagnosticLoggerImpl]）。
 * 对齐 iPad 版 `CMDiagnosticLogger.h/.m`：
 * - 最多 [MAX_ENTRIES] 条有界环形缓冲，线程安全；
 * - 写入前按 [SANITIZE_REGEX] 自动脱敏（pin/password/passwd/token/secret/challenge_resp）；
 * - 实时摘要快照 + 一键复制/导出格式化报告。
 */
interface DiagnosticLogger {

    /** 追加一条日志（自动脱敏并截断到有界缓冲；不得抛异常）。 */
    fun log(level: DiagLogLevel, category: String, message: String)

    fun info(category: String, message: String) = log(DiagLogLevel.INFO, category, message)
    fun warn(category: String, message: String) = log(DiagLogLevel.WARN, category, message)
    fun error(category: String, message: String) = log(DiagLogLevel.ERROR, category, message)

    fun updateSnapshot(snapshot: DiagnosticSnapshot)
    fun currentSnapshot(): DiagnosticSnapshot
    fun recordRenderAvgMs(avgMs: Double)

    fun allLogEntries(): List<DiagLogEntry>
    fun allLogLines(): List<String>
    fun clearLogs()

    /** 生成完整格式化诊断报告（含运行摘要 + 全部日志 + 系统资源），语言随 [language]。 */
    fun generateFormattedReport(language: AppLanguage): String

    companion object {
        const val MAX_ENTRIES = 500

        /** 与 `CMDiagnosticLogger.m:96` 一致：`(?i)(pin|password|passwd|token|secret|challenge_resp)\s*[:=]\s*[^\s,;}"']+`。 */
        val SANITIZE_REGEX: Regex =
            Regex("(?i)(pin|password|passwd|token|secret|challenge_resp)\\s*[:=]\\s*[^\\s,;}\"']+")

        /** Android 补充脱敏：`Authorization: Basic xxx` / `api_key=...` / `access_token=...` / `private_key=...` 等键值。 */
        val EXTRA_KEY_VALUE_REGEX: Regex =
            Regex("(?i)\\b(authorization|api[_-]?key|access[_-]?token|refresh[_-]?token|private[_-]?key|session[_-]?key)\\s*[:=]\\s*(?:(?:basic|bearer|digest)\\s+)?[^\\s,;}\"']+")

        /** Android 补充脱敏：`Bearer <token>` 形式。 */
        val BEARER_REGEX: Regex =
            Regex("(?i)\\bBearer\\s+[A-Za-z0-9._~+/=-]+")

        /** 先按 [SANITIZE_REGEX]（与 iPad 同模板 `$1=<redacted>`），再套用 Android 补充规则。 */
        fun sanitize(message: String): String {
            var out = SANITIZE_REGEX.replace(message) { m -> "${m.groupValues[1]}=<redacted>" }
            out = EXTRA_KEY_VALUE_REGEX.replace(out) { m -> "${m.groupValues[1]}=<redacted>" }
            out = BEARER_REGEX.replace(out) { _ -> "Bearer <redacted>" }
            return out
        }
    }
}
