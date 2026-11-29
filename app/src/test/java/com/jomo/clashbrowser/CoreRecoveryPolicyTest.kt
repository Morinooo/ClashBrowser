package com.jomo.clashbrowser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 内核恢复策略的纯逻辑测试（v1.16.5）。
 *
 * 覆盖此前故障链上的关键判定：
 * - 只有进程死亡/配置缺失/接口连续失败才允许重启，健康内核必须被复用；
 * - 运行期配置自愈的来源优先级；
 * - 恢复次数上限与有界退避，用户关闭代理后不再恢复；
 * - 错误摘要按"具体失败 > 状态 > 退出码"逐级回退。
 */
class CoreRecoveryPolicyTest {

    @Test
    fun healthEvaluationMatrix() {
        // 配置缺失优先级最高：即使进程活着、接口恰好响应，也需要先修配置
        assertEquals(
            CoreHealth.CONFIG_MISSING,
            CoreRecoveryPolicy.evaluateHealth(processAlive = true, configPresent = false, apiReachable = true)
        )
        assertEquals(
            CoreHealth.NO_PROCESS,
            CoreRecoveryPolicy.evaluateHealth(processAlive = false, configPresent = true, apiReachable = false)
        )
        assertEquals(
            CoreHealth.HEALTHY,
            CoreRecoveryPolicy.evaluateHealth(processAlive = true, configPresent = true, apiReachable = true)
        )
        assertEquals(
            CoreHealth.API_UNREACHABLE,
            CoreRecoveryPolicy.evaluateHealth(processAlive = true, configPresent = true, apiReachable = false)
        )
    }

    @Test
    fun configSourcePriority() {
        assertEquals(
            ConfigSource.EXISTING,
            CoreRecoveryPolicy.configSource(hasRuntimeConfig = true, hasBackup = true, hasEncryptedMaster = true)
        )
        assertEquals(
            ConfigSource.BACKUP,
            CoreRecoveryPolicy.configSource(hasRuntimeConfig = false, hasBackup = true, hasEncryptedMaster = true)
        )
        assertEquals(
            ConfigSource.ENCRYPTED_MASTER,
            CoreRecoveryPolicy.configSource(hasRuntimeConfig = false, hasBackup = false, hasEncryptedMaster = true)
        )
        assertEquals(
            ConfigSource.DEFAULT,
            CoreRecoveryPolicy.configSource(hasRuntimeConfig = false, hasBackup = false, hasEncryptedMaster = false)
        )
    }

    @Test
    fun retryIsBoundedAndRespectsUserSwitch() {
        assertTrue(CoreRecoveryPolicy.canRetry(attemptsDone = 0, proxyEnabled = true))
        assertTrue(CoreRecoveryPolicy.canRetry(attemptsDone = 1, proxyEnabled = true))
        // 到达上限后不再重试，避免无限重启
        assertFalse(CoreRecoveryPolicy.canRetry(attemptsDone = CoreRecoveryPolicy.MAX_RECOVERY_ATTEMPTS, proxyEnabled = true))
        // 用户主动关闭代理后必须停止恢复
        assertFalse(CoreRecoveryPolicy.canRetry(attemptsDone = 0, proxyEnabled = false))
    }

    @Test
    fun backoffIsBounded() {
        assertEquals(1_000L, CoreRecoveryPolicy.backoffMs(0))
        assertEquals(2_000L, CoreRecoveryPolicy.backoffMs(1))
        // 超出数组长度也不能无限增长
        assertEquals(2_000L, CoreRecoveryPolicy.backoffMs(9))
    }

    @Test
    fun failureSummaryPrefersSpecificReason() {
        assertEquals(
            "内核进程已退出（exitCode=137）",
            CoreRecoveryPolicy.failureSummary(CoreState.ERROR, 137, "内核进程已退出（exitCode=137）")
        )
        assertEquals(
            "内核启动失败",
            CoreRecoveryPolicy.failureSummary(CoreState.ERROR, null, null)
        )
        assertEquals(
            "内核进程已退出（exitCode=1）",
            CoreRecoveryPolicy.failureSummary(CoreState.STOPPED, 1, null)
        )
        assertEquals(
            "内核未运行",
            CoreRecoveryPolicy.failureSummary(CoreState.STOPPED, null, null)
        )
        assertEquals(
            "内核状态异常",
            CoreRecoveryPolicy.failureSummary(CoreState.RUNNING, null, null)
        )
    }
}
