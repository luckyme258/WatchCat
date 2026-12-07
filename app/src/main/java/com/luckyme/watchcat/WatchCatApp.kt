package com.luckyme.watchcat

import android.app.Application
import android.util.Log
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper

/**
 * 只做一件事：注册框架服务监听，让诊断页能读到 Vector 的 API/版本/作用域。
 * 不在这里读策略、不初始化 UI、不做任何 hook。
 */
class WatchCatApp : Application(), XposedServiceHelper.OnServiceListener {
    private companion object {
        const val TAG = "WatchCat"
    }

    override fun onCreate() {
        super.onCreate()
        XposedServiceHelper.registerListener(this)
        // 框架已连上时这里会直接成功；没连上就等 onServiceBind 再试（迁移是幂等的）
        migrateIfNeeded()
    }

    override fun onServiceBind(service: XposedService) {
        FrameworkState.bind(service)
        Log.i(TAG, "p1: framework service bound: ${service.frameworkName} API ${service.apiVersion}")
        migrateIfNeeded()
    }

    /**
     * 0.5.x → 0.6.x 的一次性迁移（幂等）。
     *
     * 为什么放在这里而不是等用户点开某个页面：0.6.1 去掉了"开机失效"闸门，
     * 旧 `policy.*` 会立刻恢复生效；迁移要在最早的可用时机把它们并成一份带保护集的名单，
     * 并把旧名单里混进的当前桌面/输入法剥掉。晚一步就让危险窗口多存在一会儿。
     */
    private fun migrateIfNeeded() {
        Thread {
            runCatching { P2Store.migrateLegacy(this) }.getOrNull()?.let { m ->
                if (m.done) {
                    Log.i(TAG, "p2: migrated hide=${m.merged} paused=${m.paused.size} dropped=${m.dropped}")
                }
            }
        }.apply {
            isDaemon = true
            name = "watchcat-migrate"
        }.start()
    }

    override fun onServiceDied(service: XposedService) {
        FrameworkState.unbind(service)
        Log.w(TAG, "p1: framework service died")
    }
}
