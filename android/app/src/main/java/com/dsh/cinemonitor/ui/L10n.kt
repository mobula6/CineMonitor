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
 * 运行时语言切换（对齐 iPad `CMLocalization`，契约 §1.3 / P1-4）：
 * - 默认 [AppLanguage.ZH_HANS]（与系统语言无关，保证首次启动始终显示简体中文）；
 * - 语言化 Context 缓存按 `(applicationContext, language)` 双键校验，全部读写经 `synchronized(this)`；
 *   [setLanguage] 变化时清空对应语言槽并重置当前语言；资源名缓存 `cache` 与语言无关可复用；
 * - 线程模型：所有调用约定在主线程（Activity/View/Service 主线程）；[bind] 与 [setLanguage] 可安全重复调用。
 */
object L10n {
    @Volatile
    private var current: AppLanguage = AppLanguage.ZH_HANS

    private val cache = ConcurrentHashMap<String, Int>()

    private class LocalizedSlot(val app: Context, val language: AppLanguage, val context: Context)

    private val localized = arrayOfNulls<LocalizedSlot>(2)

    private fun slotIndex(language: AppLanguage): Int = if (language == AppLanguage.EN) 1 else 0

    /** 绑定 Application Context 并按 (appContext, language) 双键校验缓存。 */
    fun bind(context: Context) {
        val app = context.applicationContext ?: context
        synchronized(this) {
            for (i in localized.indices) {
                val slot = localized[i]
                if (slot != null && slot.app !== app) localized[i] = null
            }
        }
    }

    fun currentLanguage(): AppLanguage = current

    /** 设置当前语言；返回是否发生变化。变化时清空该语言槽以按新配置重建本地化 Context。 */
    fun setLanguage(context: Context, language: AppLanguage): Boolean {
        val app = context.applicationContext ?: context
        bind(app)
        val changed: Boolean
        synchronized(this) {
            changed = current != language
            current = language
            val idx = slotIndex(language)
            if (changed) {
                localized[idx] = null
            } else {
                val slot = localized[idx]
                if (slot != null && slot.app !== app) localized[idx] = null
            }
        }
        return changed
    }

    /** 返回使用应用内当前语言 bootstrap 的 Context（供通知/Service/UI 取资源，不跟随系统语言）。 */
    fun localizedContext(context: Context): Context {
        val app = context.applicationContext ?: context
        val language = current
        val idx = slotIndex(language)
        synchronized(this) {
            val slot = localized[idx]
            if (slot != null && slot.app === app && slot.language == language) return slot.context
        }
        val base = app
        val cfg = android.content.res.Configuration(base.resources.configuration)
        cfg.setLocale(if (language == AppLanguage.EN) Locale.ENGLISH else Locale.SIMPLIFIED_CHINESE)
        val created = try {
            base.createConfigurationContext(cfg)
        } catch (_: Throwable) {
            base
        }
        synchronized(this) {
            // 双键校验后写入：仅当缓存仍为空/不属于当前 (app, language) 时覆盖，避免并发覆盖。
            val existing = localized[idx]
            if (existing != null && existing.app === app && existing.language == language) {
                return existing.context
            }
            localized[idx] = LocalizedSlot(app, language, created)
        }
        return created
    }

    fun string(context: Context, key: String, vararg args: Any): String {
        val resName = key.replace('.', '_')
        val resId = cache.getOrPut(resName) {
            context.resources.getIdentifier(resName, "string", context.packageName)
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
