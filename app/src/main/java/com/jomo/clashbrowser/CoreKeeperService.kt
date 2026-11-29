package com.jomo.clashbrowser

import android.app.Service
import android.content.Intent
import android.os.IBinder

/**
 * 生命周期哨兵。
 *
 * 重要（v1.16.5 修复）：
 * 这是一个普通 started service，Android 8+ 的后台执行限制会在应用退到后台数分钟后
 * **停止**它并回调 [onDestroy]。这属于系统正常的资源回收，**不代表用户退出**。
 * 旧实现在 onDestroy 里执行 `shutdown(wipeRuntime = true)`，会误杀健康的内核进程、
 * 并删除运行期配置，导致"切回前台后内核无法启动、必须冷启动"（详见 v1.16.5 发布说明）。
 * 现在只有 [onTaskRemoved]（用户主动划掉任务卡片）才做破坏性清理。
 */
class CoreKeeperService : Service() {

    /** 哨兵是否存活；供前台恢复时判断是否需要重新武装（被系统停掉后 onTaskRemoved 不再触发）。 */
    @Volatile
    private var runTaskRemovedHandled = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        setAlive(true)
        CoreEventLog.append(this, "keeper-service-onCreate")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    override fun onTaskRemoved(rootIntent: Intent?) {
        // 用户主动划掉应用 = 正常退出，下次启动不弹恢复弹窗，并清理运行期明文配置
        runTaskRemovedHandled = true
        SessionStore.init(this)
        SessionStore.markCleanExit()
        // 正常退出时清掉"网页视图会话进行中"标记，避免下次被误判为崩溃而进安全模式
        Diagnostics.webViewSessionEnded()
        CoreEventLog.append(this, "keeper-service-onTaskRemoved（用户划掉任务，执行清理）")
        ProxyManager.shutdown(wipeRuntime = true)
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        setAlive(false)
        // 这里可能来自两种路径：
        // 1) 用户划掉任务后 stopSelf()（onTaskRemoved 已处理，见上）；
        // 2) 系统因后台执行限制/内存回收而停止该服务——绝对不能当成用户退出。
        // 无论哪种路径，都不在本回调里杀内核或删配置：内核的存续由 ProxyManager 管理，
        // 丢失的运行期配置由 ProxyManager.ensureRuntimeConfig() 在下次启动前自愈。
        CoreEventLog.append(
            this,
            if (runTaskRemovedHandled) "keeper-service-onDestroy after-task-removed"
            else "keeper-service-onDestroy by-system（保留内核与配置）"
        )
        super.onDestroy()
    }

    companion object {
        /** 服务是否处于存活状态（进程级）。 */
        @Volatile
        var isAlive: Boolean = false
            private set

        private fun setAlive(alive: Boolean) {
            isAlive = alive
        }
    }
}
