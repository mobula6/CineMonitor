package com.dsh.cinemonitor.diag

import android.content.Context

/**
 * 诊断模块工厂（唯一装配点）。诊断工程师只需维护本文件返回值。
 */
object DiagModule {
    fun create(context: Context): DiagnosticLogger =
        DiagnosticLoggerImpl(context.applicationContext)
}
