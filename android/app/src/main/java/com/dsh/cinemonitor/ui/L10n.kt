package com.dsh.cinemonitor.ui

import android.content.Context
import com.dsh.cinemonitor.settings.AppLanguage
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * 本地化辅助：以 iPad 版 `Localizable.strings` 的 key（如 `"hud.param.fps"`）直接取 Android 字符串资源
 * （资源名 = key 中的 `.` 替换为 `_`）。138 条 iPad key + Android 侧 `x_` 补充 key 位于
 * `res/values/strings.xml`（默认简体中文）与 `res/values-en/strings.xml`（English）。
 *
 * 运行时语言切换（对齐 iPad `CMLocalization`）：
 * - 默认 [AppLanguage.ZH_HANS]（与系统语言无关，保证首次启动始终显示简体中文）；
 * - [setLanguage] 由 UI 层在每次 `MonitorUi.render(state)` 时按 `state.settings.language` 调用，
 *   随后所有 View 通过 [string] 取到的文案立即切换到对应语言，无需重建 Activity。
 */
object L10n {
    @Volatile
    private var current: AppLanguage = AppLanguage.ZH_HANS

    private val cache = ConcurrentHashMap<String, Int>()
    private val localized = arrayOfNulls<Context>(2)
    @Volatile
    private var boundApp: Context? = null

    /** 绑定 Application Context 并按需重置语言化 Context 缓存。 */
    fun bind(context: Context) {
        val app = context.applicationContext ?: context
        if (boundApp !== app) {
            synchronized(this) {
                if (boundApp !== app) {
                    boundApp = app
                    localized[0] = null
                    localized[1] = null
                }
            }
        }
    }

    fun currentLanguage(): AppLanguage = current

    /** 设置当前语言；返回是否发生变化。 */
    fun setLanguage(context: Context, language: AppLanguage): Boolean {
        bind(context)
        val changed = current != language
        current = language
        return changed
    }

    private fun localizedContext(context: Context): Context {
        val idx = if (current == AppLanguage.EN) 1 else 0
        localized[idx]?.let { return it }
        val base = boundApp ?: (context.applicationContext ?: context)
        val cfg = android.content.res.Configuration(base.resources.configuration)
        cfg.setLocale(if (current == AppLanguage.EN) Locale.ENGLISH else Locale.SIMPLIFIED_CHINESE)
        val created = base.createConfigurationContext(cfg)
        localized[idx] = created
        return created
    }

    fun string(context: Context, key: String, vararg args: Any): String {
        val resId = cache.getOrPut(key) {
            context.resources.getIdentifier(key.replace('.', '_'), "string", context.packageName)
        }
        if (resId == 0) return key
        val ctx = try {
            localizedContext(context)
        } catch (_: Throwable) {
            context
        }
        return try {
            if (args.isEmpty()) ctx.getString(resId) else ctx.getString(resId, *args)
        } catch (_: Throwable) {
            key
        }
    }
}
