package io.legado.app.service

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.MainThread
import androidx.annotation.StringRes
import io.legado.app.R
import io.legado.app.constant.AppLog
import io.legado.app.constant.PreferKey
import io.legado.app.help.config.LocalConfig

internal class ServiceAutoStart {
    companion object {
        val process = ServiceAutoStart()

        // 仅保存在本机，不从应用备份、系统备份或设备迁移中获取授权。
        fun preferences(context: Context): SharedPreferences =
            context.getSharedPreferences("service_auto_start", Context.MODE_PRIVATE)
    }

    val web = ServiceStartupGate()
    val mcp = ServiceStartupGate()

    @MainThread
    fun onForeground(context: Context) {
        if (!web.pending && !mcp.pending) return
        val prefs = preferences(context)
        val consent = LocalConfig.privacyPolicyOk

        fun failed(@StringRes title: Int, error: RuntimeException) {
            val message = context.getString(
                R.string.service_auto_start_failed, context.getString(title)
            )
            AppLog.put(message, error, toast = true)
        }

        web.attempt(
            enabled = consent && prefs.getBoolean(PreferKey.webServiceAutoStart, false),
            running = WebService.isRun,
            start = { WebService.start(context) },
            onFailure = { failed(R.string.web_service, it) }
        )
        mcp.attempt(
            enabled = consent && prefs.getBoolean(PreferKey.mcpServiceAutoStart, false),
            running = McpService.isRun,
            start = { McpService.start(context) },
            onFailure = { failed(R.string.mcp_service, it) }
        )
    }
}

internal class ServiceStartupGate {
    var pending = true
        private set

    @MainThread
    fun skip() {
        pending = false
    }

    @MainThread
    fun attempt(
        enabled: Boolean,
        running: Boolean,
        start: () -> Unit,
        onFailure: (RuntimeException) -> Unit
    ) {
        if (!pending) return
        // 在发出异步启动指令前消费机会，避免重入、失败或本次手动关闭后重试。
        pending = false
        if (!enabled || running) return
        try {
            start()
        } catch (error: IllegalStateException) {
            onFailure(error)
        } catch (error: SecurityException) {
            onFailure(error)
        }
    }
}
