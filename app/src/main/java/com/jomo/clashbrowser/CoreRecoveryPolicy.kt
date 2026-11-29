package com.jomo.clashbrowser

/** 内核健康判定的结论（综合进程、配置、控制接口三类证据）。 */
enum class CoreHealth {
    /** 进程存活、配置存在、控制接口可响应。 */
    HEALTHY,

    /** 进程不存在或已退出。 */
    NO_PROCESS,

    /** 进程存活但控制接口连续探测失败（可能卡死/被冻结/端口被占）。 */
    API_UNREACHABLE,

    /** 运行期配置缺失或不可用（需要先自愈配置）。 */
    CONFIG_MISSING
}

/** 运行期配置的恢复来源。 */
enum class ConfigSource { EXISTING, BACKUP, ENCRYPTED_MASTER, DEFAULT }

/**
 * 内核恢复策略（纯逻辑，便于 JVM 单测）。
 *
 * 设计目标：
 * - 只有"进程不存在"或"连续探测失败"才允许重启，避免误杀健康内核；
 * - 配置来源有明确优先级（运行副本 → 备份 → 加密主副本 → 内置默认）；
 * - 恢复次数有上限、退避有界，用户关闭代理后不再恢复；
 * - 失败原因按优先级归纳成可读摘要，不把堆栈直接丢给用户。
 */
internal object CoreRecoveryPolicy {

    /** 每次恢复最多尝试几次启动（不是无限重试）。 */
    const val MAX_RECOVERY_ATTEMPTS = 2

    /** 两次"自动复活"之间的最小冷却，防止内核退出后反复重启。 */
    const val REVIVE_COOLDOWN_MS = 5_000L

    /** 控制接口连续探测失败多少次才判定为 API_UNREACHABLE。 */
    const val API_PROBE_ATTEMPTS = 2

    private val backoff = longArrayOf(1_000L, 2_000L)

    fun evaluateHealth(processAlive: Boolean, configPresent: Boolean, apiReachable: Boolean): CoreHealth = when {
        !configPresent -> CoreHealth.CONFIG_MISSING
        !processAlive -> CoreHealth.NO_PROCESS
        apiReachable -> CoreHealth.HEALTHY
        else -> CoreHealth.API_UNREACHABLE
    }

    fun configSource(hasRuntimeConfig: Boolean, hasBackup: Boolean, hasEncryptedMaster: Boolean): ConfigSource = when {
        hasRuntimeConfig -> ConfigSource.EXISTING
        hasBackup -> ConfigSource.BACKUP
        hasEncryptedMaster -> ConfigSource.ENCRYPTED_MASTER
        else -> ConfigSource.DEFAULT
    }

    fun backoffMs(attemptIndex: Int): Long = backoff.getOrElse(attemptIndex) { backoff.last() }

    fun canRetry(attemptsDone: Int, proxyEnabled: Boolean): Boolean =
        proxyEnabled && attemptsDone < MAX_RECOVERY_ATTEMPTS

    /** 逐级回退的错误摘要：具体失败 > ERROR > 退出码 > 未运行。 */
    fun failureSummary(state: CoreState, lastExitCode: Int?, lastFailure: String?): String = when {
        lastFailure != null -> lastFailure
        state == CoreState.ERROR -> "内核启动失败"
        lastExitCode != null -> "内核进程已退出（exitCode=$lastExitCode）"
        state == CoreState.STOPPED -> "内核未运行"
        else -> "内核状态异常"
    }
}
