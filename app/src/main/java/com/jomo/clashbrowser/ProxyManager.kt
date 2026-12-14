package com.jomo.clashbrowser

import android.content.Context
import android.net.Uri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.yaml.snakeyaml.Yaml
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock

enum class CoreState { STOPPED, STARTING, RUNNING, ERROR }

data class ProxyGroup(
    val name: String,
    val type: String,
    val now: String,
    val all: List<String>
)

data class ProxySnapshot(
    val groups: List<ProxyGroup>,
    val delays: Map<String, Int>,
    val types: Map<String, String>
)

/** 订阅配置档案：名称 / 流量 / 到期 / 更新时间 / 是否当前生效。 */
data class ProfileInfo(
    val url: String,
    val name: String,
    val upload: Long,
    val download: Long,
    val total: Long,
    val expire: Long,
    val updated: Long,
    val active: Boolean
)

/**
 * mihomo 内核单例管理器：
 * - 子进程启动 / destroyForcibly 销毁
 * - assets 数据库落盘到 filesDir/mihomo
 * - Clash RESTful API（127.0.0.1:19090）：热重载、策略组查询、节点切换、延迟测速
 * - 订阅拉取 + SnakeYAML 合法性校验 + 多订阅保存
 */
object ProxyManager {

    // ------------------------------------------------------------------ 端口策略
    // 故意避开 Clash 系客户端的默认端口（mixed 7890 / controller 9090 / dns 1053），
    // 否则本应用挂后台时仍持有这些端口，别的代理软件启动会绑定失败（用户反馈的"抢占"）。
    // 若专用端口被占用，再向后扫描若干个空闲端口兜底。
    private const val DEFAULT_MIXED_PORT = 17890
    private const val DEFAULT_API_PORT = 19090
    private const val DNS_LISTEN_PORT = 11053
    private const val PORT_SCAN_RANGE = 10

    /** 本次运行实际使用的混合代理端口 / REST 控制端口（init 时确定）。 */
    var mixedPort: Int = DEFAULT_MIXED_PORT
        private set
    var apiPort: Int = DEFAULT_API_PORT
        private set

    private val apiBase: String get() = "http://127.0.0.1:$apiPort"
    private const val DELAY_TEST_URL = "http://www.gstatic.com/generate_204"
    private const val MAX_LOG_LINES = 400
    private const val KEY_LAST_EXIT_CODE = "core_last_exit_code"
    private const val KEY_LAST_FAILURE = "core_last_failure"

    /** 每次启动动态生成的随机 API secret：写入配置 secret 字段，全部 REST 调用带 Bearer 鉴权。 */
    private var apiSecret: String = newSecret()
    private fun newSecret(): String = java.util.UUID.randomUUID().toString().replace("-", "")

    private lateinit var appContext: Context

    lateinit var coreDir: File
        private set
    private val configFile: File get() = File(coreDir, "config.yaml")

    private var process: Process? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 启动/停止/配置写入共用的操作锁：消除多入口（启动、前台恢复、面板、订阅）并发竞争。 */
    private val opLock = ReentrantLock()

    /** 前台恢复的单飞标记：同一时间最多一个恢复任务。 */
    private val recoveryInFlight = AtomicBoolean(false)

    private val _state = MutableStateFlow(CoreState.STOPPED)
    val state: StateFlow<CoreState> = _state

    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs
    private val logBuffer = ArrayDeque<String>()

    var lastError: String? = null
        private set

    /** 最近一次内核退出码 / 退出时间 / 结构化失败原因（用于精确报错与跨进程诊断）。 */
    @Volatile
    var lastExitCode: Int? = null
        private set

    @Volatile
    var lastFailure: String? = null
        private set

    /** 本地控制接口专用客户端：显式 NO_PROXY，避免系统代理/外部 VPN 代理配置影响本机回环通信。 */
    private val localClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(1500, TimeUnit.MILLISECONDS)
            .readTimeout(3000, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .connectionPool(ConnectionPool(1, 10, TimeUnit.SECONDS))
            .build()
    }

    /** 健康探测专用客户端：更短超时，避免单次探测拖慢前台恢复。 */
    private val probeClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(800, TimeUnit.MILLISECONDS)
            .readTimeout(1200, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .connectionPool(ConnectionPool(1, 5, TimeUnit.SECONDS))
            .build()
    }

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            // 收紧空闲连接池，减少后台空闲线程与 socket 占用
            .connectionPool(ConnectionPool(2, 30, TimeUnit.SECONDS))
            .build()
    }
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    // ------------------------------------------------------------------ 初始化

    fun init(context: Context) {
        if (::appContext.isInitialized) return
        appContext = context.applicationContext
        coreDir = File(appContext.filesDir, "mihomo").apply { mkdirs() }

        val mmdb = File(coreDir, "Country.mmdb")
        if (!mmdb.exists()) {
            appContext.assets.open("Country.mmdb").use { input ->
                mmdb.outputStream().use { input.copyTo(it) }
            }
        }
        val geosite = File(coreDir, "geosite.dat")
        if (!geosite.exists()) {
            runCatching {
                appContext.assets.open("geosite.dat").use { input ->
                    geosite.outputStream().use { input.copyTo(it) }
                }
            }
        }
        if (!configFile.exists()) {
            appContext.assets.open("default_config.yaml").use { input ->
                configFile.outputStream().use { input.copyTo(it) }
            }
        }
        ensureConfigHealthy()
        // 选端口要放在 ensureBasics 之前：配置里的 mixed-port / external-controller 由它写入
        mixedPort = findFreePort(DEFAULT_MIXED_PORT)
        apiPort = findFreePort(DEFAULT_API_PORT)
        // 静置加密：启动时把加密主副本解密到运行目录（内核只读运行明文）
        val master = File(appContext.filesDir, "config.enc")
        if (master.exists()) {
            SecretStore.decrypt(master.readText())?.let { plain ->
                if (plain.length > 10) runCatching { configFile.writeText(plain) }
            }
        }
        // 本次会话随机 secret 写入运行配置，并同步加密主副本；
        // 站点分流规则在这里统一置顶注入（SiteRoutingStore 必须先初始化）。
        apiSecret = newSecret()
        SiteRoutingStore.init(appContext)
        runCatching {
            val patched = buildRuntimeConfig(configFile.readText())
            configFile.writeText(patched)
            master.writeText(SecretStore.encrypt(patched))
        }
        // 恢复上次进程留下的退出码/失败原因：冷启动后也能给出精确错误（而不是笼统的"未运行"）
        runCatching {
            val exit = prefs().getInt(KEY_LAST_EXIT_CODE, Int.MIN_VALUE)
            lastExitCode = if (exit == Int.MIN_VALUE) null else exit
            lastFailure = prefs().getString(KEY_LAST_FAILURE, null)?.takeIf { it.isNotBlank() }
        }
        CoreEventLog.append(appContext, "app-init"
            + " ports=$mixedPort/$apiPort"
            + " lastExit=$lastExitCode"
            + " lastFailure=$lastFailure")
    }

    /** 从 start 开始找一个能被本机绑定的空闲端口（找不到则退回 start）。 */
    private fun findFreePort(start: Int): Int {
        for (port in start until start + PORT_SCAN_RANGE) {
            val free = runCatching {
                ServerSocket().use { socket ->
                    socket.reuseAddress = true
                    socket.bind(InetSocketAddress("127.0.0.1", port))
                }
                true
            }.getOrDefault(false)
            if (free) return port
        }
        return start
    }

    /**
     * 配置自愈：仅在 config.yaml 丢失/为空时才从备份恢复。
     * 绝不基于 YAML 解析结果覆盖已有配置——避免对订阅内容的误判导致配置被重置。
     */
    private fun ensureConfigHealthy() {
        val bak = File(coreDir, "config.yaml.bak")
        val configOk = configFile.exists() && configFile.length() >= 10
        val bakOk = bak.exists() && bak.length() >= 10
        when {
            configOk -> Unit
            bakOk -> {
                runCatching { bak.copyTo(configFile, overwrite = true) }
                appendLog("[ProxyManager] config.yaml 丢失，已从备份恢复 (${bak.length()} B)")
            }
            else -> runCatching {
                appContext.assets.open("default_config.yaml").use { input ->
                    configFile.outputStream().use { input.copyTo(it) }
                }
            }
        }
    }

    /** 清理上次会话残留的孤儿内核进程（进程被系统直接杀死时 destroyForcibly 来不及执行）。 */
    private fun killStaleCores() {
        val myPid = android.os.Process.myPid()
        val marker = File(appContext.applicationInfo.nativeLibraryDir, "libmihomo.so").absolutePath
        runCatching {
            File("/proc").listFiles()?.forEach { dir ->
                val pid = dir.name.toIntOrNull() ?: return@forEach
                if (pid == myPid) return@forEach
                val cmd = runCatching { File(dir, "cmdline").readText() }.getOrNull() ?: return@forEach
                if (cmd.contains(marker)) {
                    runCatching { android.os.Process.killProcess(pid) }
                    appendLog("[ProxyManager] 已清理残留内核进程 pid=$pid")
                }
            }
        }
    }

    // ------------------------------------------------------------------ 进程管理

    /** 启动内核（公共入口，串行化）。运行中先健康检查，健康则直接复用，不误杀正常内核。 */
    suspend fun start(): Boolean = withContext(Dispatchers.IO) {
        // 注意：不能把挂起调用放进 withLock 的临界区（Kotlin 1.9 会报 suspension point in critical section），
        // 这里用显式 lock/unlock；start 全程跑在 IO 线程，不会阻塞主线程。
        opLock.lock()
        try {
            startInternal(maxAttempts = 2)
        } finally {
            opLock.unlock()
        }
    }

    /** 内核健康检查：综合"进程存活 + 运行配置存在 + 控制接口可响应"三类证据。 */
    suspend fun healthCheck(): CoreHealth = withContext(Dispatchers.IO) { healthCheckInternal() }

    /**
     * 前台恢复：单飞、有限次数、尊重用户开关；健康时不重启，只做强制状态确认。
     * 返回 true 表示恢复后内核健康且处于 RUNNING。
     */
    suspend fun recoverIfNeeded(trigger: String): Boolean {
        if (!isProxyEnabled()) {
            CoreEventLog.append(appContext, "recovery-abort trigger=$trigger reason=proxy-disabled")
            return false
        }
        if (!recoveryInFlight.compareAndSet(false, true)) {
            CoreEventLog.append(appContext, "recovery-skip trigger=$trigger reason=already-running")
            return _state.value == CoreState.RUNNING
        }
        return try {
            withContext(Dispatchers.IO) { recoverInternal(trigger) }
        } finally {
            recoveryInFlight.set(false)
        }
    }

    /** 面向用户的错误摘要（具体原因优先；完整诊断见内核日志与事件日志）。 */
    fun errorSummary(): String = CoreRecoveryPolicy.failureSummary(_state.value, lastExitCode, lastFailure)

    /** 是否有启动/恢复操作正在进行（前台恢复据此去重，避免把"正在恢复"误报成失败）。 */
    fun isBusy(): Boolean = recoveryInFlight.get() || _state.value == CoreState.STARTING

    private suspend fun healthCheckInternal(): CoreHealth {
        val configPresent = configFile.exists() && configFile.length() > 10
        val p = process
        val alive = p != null && runCatching { p.isAlive }.getOrDefault(false)
        var apiOk = false
        if (alive && configPresent) {
            var attempt = 0
            while (attempt < CoreRecoveryPolicy.API_PROBE_ATTEMPTS && !apiOk) {
                apiOk = probeVersion()
                attempt++
                if (!apiOk && attempt < CoreRecoveryPolicy.API_PROBE_ATTEMPTS) delay(250)
            }
        }
        return CoreRecoveryPolicy.evaluateHealth(alive, configPresent, apiOk)
    }

    private suspend fun recoverInternal(trigger: String): Boolean {
        CoreEventLog.append(
            appContext,
            "recovery-start trigger=$trigger state=${_state.value} lastExit=$lastExitCode lastFailure=$lastFailure"
        )
        if (healthCheckInternal() == CoreHealth.HEALTHY) {
            lastFailure = null
            persistFailure()
            CoreEventLog.append(appContext, "recovery-healthy trigger=$trigger")
            return true
        }
        var attempts = 0
        while (CoreRecoveryPolicy.canRetry(attempts, isProxyEnabled())) {
            attempts++
            CoreEventLog.append(appContext, "recovery-attempt trigger=$trigger attempt=$attempts")
            val started = startInternal(maxAttempts = 1)
            if (started && healthCheckInternal() == CoreHealth.HEALTHY) {
                lastFailure = null
                persistFailure()
                CoreEventLog.append(appContext, "recovery-ok trigger=$trigger attempts=$attempts")
                return true
            }
            if (CoreRecoveryPolicy.canRetry(attempts, isProxyEnabled())) {
                delay(CoreRecoveryPolicy.backoffMs(attempts - 1))
            }
        }
        if (!isProxyEnabled()) {
            CoreEventLog.append(appContext, "recovery-abort trigger=$trigger reason=proxy-disabled-during-recovery")
            return false
        }
        lastFailure = CoreRecoveryPolicy.failureSummary(_state.value, lastExitCode, lastFailure)
        lastError = lastFailure
        _state.value = CoreState.ERROR
        persistFailure()
        appendLog("[ProxyManager] 自动恢复失败: $lastFailure")
        CoreEventLog.append(appContext, "recovery-fail trigger=$trigger attempts=$attempts reason=$lastFailure")
        return false
    }

    private suspend fun startInternal(maxAttempts: Int): Boolean {
        // 运行中以健康检查为准：健康直接复用，绝不因单次探测失败杀掉正常内核
        if (_state.value == CoreState.RUNNING && healthCheckInternal() == CoreHealth.HEALTHY) {
            return true
        }
        shutdownInternal()
        killStaleCores()
        // 运行期配置可能因服务被系统回收、崩溃或外部清理而丢失：启动前自愈
        ensureRuntimeConfig()
        if (!configFile.exists() || configFile.length() <= 10) {
            lastFailure = "运行配置缺失且无法恢复"
            lastError = lastFailure
            _state.value = CoreState.ERROR
            persistFailure()
            appendLog("[ProxyManager] $lastFailure")
            CoreEventLog.append(appContext, "start-fail reason=config-missing")
            return false
        }
        _state.value = CoreState.STARTING
        appendLog("[ProxyManager] 启动内核… 配置: ${configFile.absolutePath} (${configFile.length()} B)")
        val bin = File(appContext.applicationInfo.nativeLibraryDir, "libmihomo.so")
        if (!bin.exists()) {
            lastFailure = "未找到内核文件: ${bin.absolutePath}"
            lastError = lastFailure
            _state.value = CoreState.ERROR
            persistFailure()
            CoreEventLog.append(appContext, "start-fail reason=binary-missing")
            return false
        }
        runCatching { bin.setExecutable(true) }

        repeat(maxAttempts) { attempt ->
            try {
                val pb = ProcessBuilder(bin.absolutePath, "-d", coreDir.absolutePath)
                    .directory(coreDir)
                    .redirectErrorStream(true)
                val p = pb.start()
                process = p
                CoreEventLog.append(
                    appContext,
                    "core-spawn attempt=${attempt + 1}"
                )
                scope.launch { readLogs(p) }

                val deadline = System.currentTimeMillis() + 20_000
                while (System.currentTimeMillis() < deadline) {
                    if (!p.isAlive) {
                        appendLog("[ProxyManager] 内核进程提前退出（第 ${attempt + 1} 次尝试）")
                        break
                    }
                    if (probeVersion()) {
                        lastError = null
                        lastFailure = null
                        persistFailure()
                        _state.value = CoreState.RUNNING
                        appendLog("[ProxyManager] 内核 API 已就绪，已加载保存的配置")
                        CoreEventLog.append(appContext, "core-ready attempt=${attempt + 1}")
                        runCatching { configFile.copyTo(File(coreDir, "config.yaml.bak"), overwrite = true) }
                        return true
                    }
                    delay(300)
                }
                runCatching { p.destroyForcibly() }
                if (attempt < maxAttempts - 1) {
                    appendLog("[ProxyManager] 第 ${attempt + 1} 次启动失败，清理后 1 秒重试")
                    killStaleCores()
                    delay(1000)
                }
            } catch (e: Exception) {
                appendLog("[ProxyManager] 启动异常: ${e.message}")
                if (attempt < maxAttempts - 1) delay(1000)
            }
        }
        val tail = synchronized(logBuffer) { logBuffer.takeLast(1).firstOrNull() }
        lastFailure = "内核启动失败（已尝试 $maxAttempts 次）" + (tail?.let { ": $it" } ?: "")
        lastError = lastFailure
        _state.value = CoreState.ERROR
        persistFailure()
        CoreEventLog.append(appContext, "start-fail reason=startup attempts=$maxAttempts tail=$tail")
        return false
    }

    /** 控制接口探测：本地回环直连（NO_PROXY）+ 短超时，避免系统代理/瞬时抖动影响判定。 */
    private fun probeVersion(): Boolean = runCatching {
        val req = apiBuilder("/version").get().build()
        probeClient.newCall(req).execute().use { it.isSuccessful }
    }.getOrDefault(false)

    /** 同步销毁内核进程（代理开关关闭 / 启动失败回滚 / 用户明确退出时调用）。
     *  wipeRuntime=true 仅用于"用户明确退出"路径：清除运行期明文配置（静置只留加密主副本）。 */
    fun shutdown(wipeRuntime: Boolean = false) {
        // 可能从主线程调用（服务 onTaskRemoved），因此不无限等待操作锁：
        // 最多等 2 秒，拿不到锁也继续执行（此时以"清空引用 + 杀已知进程"为准，
        // 极端并发下的残留进程由下次启动的 killStaleCores 清理），避免主线程被长时间阻塞。
        val acquired = runCatching { opLock.tryLock(2, TimeUnit.SECONDS) }.getOrDefault(false)
        try {
            shutdownInternal(wipeRuntime)
        } finally {
            if (acquired) runCatching { opLock.unlock() }
        }
    }

    private fun shutdownInternal(wipeRuntime: Boolean = false) {
        val p = process
        process = null
        if (p != null) {
            runCatching { p.destroyForcibly() }
            runCatching { p.waitFor(2, TimeUnit.SECONDS) }
            appendLog("[ProxyManager] 内核进程已销毁")
            CoreEventLog.append(appContext, "core-shutdown-by-app")
        }
        if (wipeRuntime) {
            runCatching { configFile.delete() }
            runCatching { File(coreDir, "config.yaml.bak").delete() }
            runCatching { File(coreDir, "config.yaml.tmp").delete() }
            runCatching {
                prefs().edit().remove(KEY_LAST_EXIT_CODE).remove(KEY_LAST_FAILURE).apply()
            }
            lastExitCode = null
            lastFailure = null
            CoreEventLog.append(appContext, "runtime-config-wiped")
        }
        _state.value = CoreState.STOPPED
    }

    /**
     * 运行期配置自愈：运行副本缺失时按 备份 → 加密主副本 → 内置默认 恢复，
     * 再用本次会话的端口/secret 归一化并同步加密主副本。
     * 这样即使配置在运行中被删（旧版本曾被服务销毁路径误删），前台恢复也能成功，不再依赖冷启动。
     */
    private fun ensureRuntimeConfig() {
        val hasRuntime = configFile.exists() && configFile.length() > 10
        val bak = File(coreDir, "config.yaml.bak")
        val master = File(appContext.filesDir, "config.enc")
        val hasBackup = bak.exists() && bak.length() > 10
        val hasMaster = master.exists() && master.length() > 10
        val source = CoreRecoveryPolicy.configSource(hasRuntime, hasBackup, hasMaster)
        if (source == ConfigSource.EXISTING) return
        runCatching {
            when (source) {
                ConfigSource.BACKUP -> bak.copyTo(configFile, overwrite = true)
                ConfigSource.ENCRYPTED_MASTER -> {
                    val plain = SecretStore.decrypt(master.readText())
                    if (plain != null && plain.length > 10) {
                        configFile.writeText(plain)
                    } else {
                        appContext.assets.open("default_config.yaml").use { it.copyTo(configFile.outputStream()) }
                    }
                }
                else -> appContext.assets.open("default_config.yaml").use { it.copyTo(configFile.outputStream()) }
            }
            val patched = buildRuntimeConfig(configFile.readText())
            writeRuntimeConfigFile(patched)?.let { throw it }
            appendLog("[ProxyManager] 运行配置缺失，已从 $source 恢复")
            CoreEventLog.append(appContext, "runtime-config-restored source=$source")
        }.onFailure {
            CoreEventLog.append(appContext, "runtime-config-restore-fail ${it.message}")
        }
    }

    private fun persistFailure() {
        runCatching {
            val edit = prefs().edit()
            val exit = lastExitCode
            if (exit != null) edit.putInt(KEY_LAST_EXIT_CODE, exit)
            if (lastFailure != null) edit.putString(KEY_LAST_FAILURE, lastFailure) else edit.remove(KEY_LAST_FAILURE)
            edit.apply()
        }
    }

    private var lastReviveAt = 0L

    private fun readLogs(p: Process) {
        try {
            p.inputStream.bufferedReader().forEachLine { appendLog(it) }
        } catch (_: Exception) {
        }
        val exit = runCatching { p.exitValue() }.getOrNull()
        val stillAlive = runCatching { p.isAlive }.getOrDefault(false)
        // shutdownInternal() 会先把 process 置空再销毁进程：此时 EOF 是我们主动关闭导致的，
        // 不应记为"异常退出"，也不应持久化成错误信息。
        val intentional = process !== p
        if (!intentional) {
            lastExitCode = exit
            persistFailure()
        }
        appendLog("[ProxyManager] 内核输出流结束 exitCode=$exit aliveAfterEof=$stillAlive intentional=$intentional")
        CoreEventLog.append(appContext, "core-exit exitCode=$exit intentional=$intentional")
        if (process === p) {
            process = null
            val wasRunning = _state.value == CoreState.RUNNING
            if (wasRunning || _state.value == CoreState.STARTING) {
                _state.value = CoreState.STOPPED
            }
            if (wasRunning) {
                lastFailure = "内核进程已退出（exitCode=${exit ?: "未知"}）"
                persistFailure()
                val foreground = ProcessLifecycleOwner.get().lifecycle.currentState
                    .isAtLeast(Lifecycle.State.STARTED)
                val now = System.currentTimeMillis()
                if (isProxyEnabled() && foreground &&
                    now - lastReviveAt > CoreRecoveryPolicy.REVIVE_COOLDOWN_MS
                ) {
                    lastReviveAt = now
                    appendLog("[ProxyManager] 检测到内核退出，1.5 秒后自动恢复")
                    CoreEventLog.append(appContext, "core-auto-revive-scheduled")
                    scope.launch {
                        delay(1500)
                        if (isProxyEnabled() && _state.value != CoreState.RUNNING) {
                            recoverIfNeeded("auto-revive")
                        }
                    }
                } else {
                    CoreEventLog.append(
                        appContext,
                        "core-exit-no-revive foreground=$foreground enabled=${isProxyEnabled()}"
                    )
                }
            }
        }
    }

    private fun appendLog(line: String) {
        synchronized(logBuffer) {
            logBuffer.addLast(maskText(line))
            while (logBuffer.size > MAX_LOG_LINES) logBuffer.removeFirst()
            _logs.value = logBuffer.toList()
        }
    }

    // ------------------------------------------------------------------ Clash API

    /** 所有 Clash REST 调用统一带本次会话的 Bearer secret。 */
    private fun apiBuilder(path: String): Request.Builder =
        Request.Builder().url(apiBase + path).header("Authorization", "Bearer $apiSecret")

    /** 本机控制接口请求：固定走 localClient（NO_PROXY），不受系统代理/外部 VPN 代理配置影响。 */
    private fun apiGet(path: String): String? {
        val req = apiBuilder(path).get().build()
        return runCatching {
            localClient.newCall(req).execute().use { if (it.isSuccessful) it.body?.string() else null }
        }.getOrNull()
    }

    suspend fun version(): String? = withContext(Dispatchers.IO) {
        apiGet("/version")?.let { runCatching { JSONObject(it).optString("version") }.getOrNull() }
    }

    /** 返回策略组列表 + 各节点最近一次历史延迟 + 节点协议类型。 */
    suspend fun fetchProxies(): ProxySnapshot = withContext(Dispatchers.IO) {
        val raw = apiGet("/proxies")
            ?: return@withContext ProxySnapshot(emptyList(), emptyMap(), emptyMap())
        val groups = mutableListOf<ProxyGroup>()
        val delays = mutableMapOf<String, Int>()
        val types = mutableMapOf<String, String>()
        runCatching {
            val obj = JSONObject(raw).getJSONObject("proxies")
            for (key in obj.keys()) {
                val item = obj.getJSONObject(key)
                val type = item.optString("type")
                types[key] = type
                val history = item.optJSONArray("history")
                if (history != null && history.length() > 0) {
                    val d = history.getJSONObject(history.length() - 1).optInt("delay", 0)
                    if (d > 0) delays[key] = d
                }
                if (type == "Selector" || type == "URLTest" || type == "Fallback" || type == "LoadBalance") {
                    val allArr = item.optJSONArray("all") ?: JSONArray()
                    val all = (0 until allArr.length()).map { allArr.getString(it) }
                    groups += ProxyGroup(key, type, item.optString("now"), all)
                }
            }
        }
        ProxySnapshot(groups, delays, types)
    }

    /** PUT /proxies/{group} 切换节点。 */
    suspend fun selectNode(group: String, node: String): Boolean = withContext(Dispatchers.IO) {
        val body = JSONObject().put("name", node).toString().toRequestBody(jsonType)
        val req = apiBuilder("/proxies/${Uri.encode(group)}").put(body).build()
        runCatching { localClient.newCall(req).execute().use { it.isSuccessful } }.getOrDefault(false)
    }

    /** GET /proxies/{name}/delay 单节点测速，超时/失败返回 null。 */
    suspend fun testDelay(name: String): Int? = withContext(Dispatchers.IO) {
        val path = "/proxies/${Uri.encode(name)}/delay?timeout=5000&url=${Uri.encode(DELAY_TEST_URL)}"
        val raw = apiGet(path) ?: return@withContext null
        runCatching { JSONObject(raw).optInt("delay", 0).takeIf { it > 0 } }.getOrNull()
    }

    /** PUT /configs?force=true 热重载当前 config.yaml。 */
    suspend fun reloadConfig(): Boolean = withContext(Dispatchers.IO) {
        val body = JSONObject().put("path", configFile.absolutePath).toString().toRequestBody(jsonType)
        val req = apiBuilder("/configs?force=true").put(body).build()
        runCatching { localClient.newCall(req).execute().use { it.isSuccessful } }.getOrDefault(false)
    }

    // ------------------------------------------------------------------ 配置与订阅

    fun currentConfigText(): String = runCatching { configFile.readText() }.getOrDefault("")

    /**
     * 校验 + 落盘 + 热重载。返回 null 表示成功，否则为错误信息。
     * [restartIfStopped] 为 false 时，内核未运行就只写盘不拉起（删除档案等后台整理场景用，
     * 避免用户关着代理时被意外启动内核）。
     */
    suspend fun saveConfigAndApply(
        text: String,
        restartIfStopped: Boolean = true
    ): String? = withContext(Dispatchers.IO) {
        validateYaml(text)?.let { return@withContext it }
        // 基础归一化 + 站点分流规则置顶注入（订阅更新/切换档案/编辑器保存都走这里）
        val patched = buildRuntimeConfig(text)
        writeRuntimeConfigFile(patched)?.let { return@withContext "写入配置失败: ${it.message}" }
        val ok = when {
            _state.value == CoreState.RUNNING -> reloadConfig()
            restartIfStopped -> start()
            else -> true
        }
        if (ok && _state.value == CoreState.RUNNING) setMode(preferredMode())
        if (ok) null else "配置已保存，但内核重载失败: ${lastError ?: "请查看内核日志"}"
    }

    /**
     * 统一构造运行配置：基础端口/secret 归一化 + 站点分流规则置顶注入。
     * 所有写运行配置的路径（初始化、运行期自愈、订阅/档案/编辑器保存）都必须经过这里，
     * 保证"更新订阅后自定义分流规则仍然生效"。
     */
    private fun buildRuntimeConfig(raw: String): String {
        val withBasics = ensureBasics(raw)
        val result = SiteRoutingRules.inject(withBasics, SiteRoutingStore.rules(), SiteRoutingStore.defaultGroup())
        if (!result.supported) {
            appendLog("[ProxyManager] 站点分流规则未注入：当前配置的 rules 不是块状列表")
        } else if (result.applied > 0 || result.skipped > 0) {
            appendLog(
                "[ProxyManager] 站点分流：已置顶 ${result.applied} 条，跳过 ${result.skipped} 条" +
                    "（组: ${result.group ?: "无"}）"
            )
        }
        return result.text
    }

    /** 原子写入运行配置并同步加密主副本；返回异常（成功为 null）。 */
    private fun writeRuntimeConfigFile(patched: String): Throwable? = runCatching {
        val tmp = File(coreDir, "config.yaml.tmp")
        tmp.writeText(patched)
        if (configFile.exists() && configFile.length() > 10) {
            configFile.copyTo(File(coreDir, "config.yaml.bak"), overwrite = true)
        }
        if (!tmp.renameTo(configFile)) configFile.writeText(patched)
        File(appContext.filesDir, "config.enc").writeText(SecretStore.encrypt(patched))
    }.exceptionOrNull()

    /** 重新应用站点分流规则（写盘；内核运行中则热重载）。返回错误信息，成功为 null。 */
    suspend fun applySiteRules(): String? = withContext(Dispatchers.IO) {
        val error = runCatching {
            writeRuntimeConfigFile(buildRuntimeConfig(configFile.readText()))
        }.getOrElse { return@withContext "应用分流规则失败: ${it.message}" }
        if (error != null) return@withContext "写入配置失败: ${error.message}"
        if (_state.value == CoreState.RUNNING && !reloadConfig()) {
            return@withContext "分流规则已保存，但内核热重载失败: ${lastError ?: "请查看内核日志"}"
        }
        null
    }

    /** 设置当前站点的分流动作并立即生效；返回面向用户的提示文案。 */
    suspend fun applySiteRule(host: String, action: SiteAction): String = withContext(Dispatchers.IO) {
        val normalized = SiteRoutingRules.normalizeHost(host) ?: return@withContext "无法识别当前站点域名"
        if (!SiteRoutingStore.setRule(normalized, action)) {
            return@withContext if (SiteRoutingStore.rules().size >= SiteRoutingStore.MAX_RULES) {
                "规则数量已达上限（${SiteRoutingStore.MAX_RULES} 条），请先删除旧规则"
            } else {
                "无法保存该站点的分流规则"
            }
        }
        val error = applySiteRules()
        if (error != null) return@withContext error
        val groups = SiteRoutingRules.parseGroups(currentConfigText())
        val group = SiteRoutingRules.resolveGroup(groups, SiteRoutingStore.defaultGroup())
        when (action) {
            SiteAction.PROXY ->
                if (group == null) "已设置为走代理，但当前配置没有可用的 Selector 组，规则暂不生效"
                else "已设置为走代理（组：$group）"
            SiteAction.DIRECT -> "已设置为直连"
            SiteAction.BLOCK -> "已设置为屏蔽"
        }
    }

    /** 清除当前站点的分流规则；返回面向用户的提示文案。 */
    suspend fun clearSiteRule(host: String): String = withContext(Dispatchers.IO) {
        val normalized = SiteRoutingRules.normalizeHost(host) ?: return@withContext "无法识别当前站点域名"
        SiteRoutingStore.removeRule(normalized)
        applySiteRules() ?: "已清除该站点的分流规则"
    }

    /** 拉取订阅 -> 校验 -> 保存 -> 热重载。返回 null 表示成功。 */
    suspend fun updateSubscription(url: String): String? = withContext(Dispatchers.IO) {
        val trimmed = url.trim()
        if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
            return@withContext "订阅链接必须以 http(s):// 开头"
        }
        val req = Request.Builder()
            .url(trimmed)
            .header("User-Agent", "clash-verge/v1.7.7")
            .build()
        var userinfo: String?
        var disposition: String?
        val text = try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext "订阅拉取失败: HTTP ${resp.code}"
                userinfo = resp.header("subscription-userinfo")
                disposition = resp.header("content-disposition")
                val body = resp.body ?: return@withContext "订阅内容为空"
                if (body.contentLength() > 2_000_000) return@withContext "订阅内容过大（超过 2MB），已拒绝"
                body.string()
            }
        } catch (e: Exception) {
            return@withContext "订阅拉取失败: ${maskText(e.message ?: "未知错误")}"
        }
        if (text.length > 2_000_000) return@withContext "订阅内容过大（超过 2MB），已拒绝"
        val err = saveConfigAndApply(text)
        if (err != null) return@withContext err
        // 保存配置档案（YAML 副本 + 流量/到期/更新时间元数据），供配置卡片展示与离线切换
        runCatching {
            writeProfile(trimmed, text)
            val meta = metaObj()
            val o = meta.optJSONObject(trimmed) ?: JSONObject()
            o.put("name", deriveName(trimmed, disposition))
            parseUserinfo(userinfo)?.let {
                o.put("up", it[0]); o.put("down", it[1])
                o.put("total", it[2]); o.put("expire", it[3])
            }
            o.put("updated", System.currentTimeMillis())
            meta.put(trimmed, o)
            saveMeta(meta)
            setActiveSub(trimmed)
        }
        null
    }

    /** 应用已保存的配置档案；本地无副本时自动重新拉取。返回 null 表示成功。 */
    suspend fun applyProfile(url: String): String? = withContext(Dispatchers.IO) {
        val text = readProfile(url) ?: return@withContext updateSubscription(url)
        val err = saveConfigAndApply(text)
        if (err == null) setActiveSub(url)
        err
    }

    fun listProfiles(): List<ProfileInfo> {
        val meta = metaObj()
        val active = activeSub()
        return listSubscriptions().map { url ->
            val o = meta.optJSONObject(url)
            ProfileInfo(
                url = url,
                name = o?.optString("name")?.takeIf { it.isNotBlank() } ?: deriveName(url, null),
                upload = o?.optLong("up") ?: 0L,
                download = o?.optLong("down") ?: 0L,
                total = o?.optLong("total") ?: 0L,
                expire = o?.optLong("expire") ?: 0L,
                updated = o?.optLong("updated") ?: 0L,
                active = url == active
            )
        }
    }

    fun activeSub(): String {
        val raw = prefs().getString("active_sub", null) ?: return listSubscriptions().firstOrNull() ?: ""
        if (raw.isEmpty()) return ""
        if (raw.startsWith("http://") || raw.startsWith("https://")) {
            runCatching { setActiveSub(raw) } // 旧版明文指针，读取时升级加密
            return raw
        }
        return SecretStore.decrypt(raw) ?: ""
    }

    private fun setActiveSub(url: String) {
        prefs().edit().putString("active_sub", if (url.isEmpty()) "" else SecretStore.encrypt(url)).apply()
    }

    /** 手动编辑 YAML 后调用：当前配置不再对应任何订阅档案。 */
    fun markCustomConfig() {
        setActiveSub("")
    }

    private fun profileFile(url: String): File =
        File(coreDir, "profiles/" + java.lang.Integer.toHexString(url.hashCode()) + ".yaml")

    /** 档案静置加密写入。 */
    private fun writeProfile(url: String, text: String) {
        profileFile(url).apply { parentFile?.mkdirs() }.writeText(SecretStore.encrypt(text))
    }

    /** 档案解密读取；兼容旧版明文档案（直接使用并升级加密）。 */
    private fun readProfile(url: String): String? {
        val f = profileFile(url)
        if (!f.exists() || f.length() <= 10) return null
        val raw = f.readText()
        SecretStore.decrypt(raw)?.let { return it }
        if (raw.contains("proxies") || raw.contains("proxy-providers")) {
            runCatching { writeProfile(url, raw) }
            return raw
        }
        return null
    }

    private fun metaObj(): JSONObject =
        runCatching { JSONObject(prefs().getString("sub_meta", "{}") ?: "{}") }.getOrDefault(JSONObject())

    private fun saveMeta(o: JSONObject) {
        prefs().edit().putString("sub_meta", o.toString()).apply()
    }

    /** 解析 subscription-userinfo 响应头：upload/download/total/expire（秒）。
     *  容错：键大小写、首尾空格、值引号、缺失字段、非法数值、毫秒时间戳；负值归零。 */
    internal fun parseUserinfo(h: String?): LongArray? {
        if (h.isNullOrBlank()) return null
        val m = HashMap<String, Long>()
        h.split(";").forEach { part ->
            val kv = part.trim().split("=", limit = 2)
            if (kv.size == 2) {
                val k = kv[0].trim().lowercase()
                if (k != "upload" && k != "download" && k != "total" && k != "expire") return@forEach
                val v = kv[1].trim().trim('"', '\'').toLongOrNull() ?: return@forEach
                m[k] = v.coerceAtLeast(0L)
            }
        }
        if (m.isEmpty()) return null
        var expire = m["expire"] ?: 0L
        if (expire > 100_000_000_000L) expire /= 1000
        return longArrayOf(m["upload"] ?: 0L, m["download"] ?: 0L, m["total"] ?: 0L, expire)
    }

    /** 档案名称：优先订阅响应头文件名，其次 URL 路径文件名，最后域名。 */
    private fun deriveName(url: String, disposition: String?): String {
        disposition?.let { d ->
            Regex("filename\\*=(?:UTF-8''|utf-8'')([^;]+)", RegexOption.IGNORE_CASE)
                .find(d)?.groupValues?.get(1)?.let {
                    return runCatching { Uri.decode(it.trim().trim('"')) }.getOrDefault(it)
                }
            Regex("filename=\"?([^\";]+)\"?", RegexOption.IGNORE_CASE)
                .find(d)?.groupValues?.get(1)?.let { return Uri.decode(it.trim()) }
        }
        val seg = runCatching { Uri.parse(url).lastPathSegment }.getOrNull()
        if (!seg.isNullOrBlank() && seg.contains('.') && seg.length <= 32) return Uri.decode(seg)
        return runCatching { Uri.parse(url).host }.getOrNull() ?: maskUrl(url)
    }

    /** 订阅链接掩码：保留协议/域名/路径，隐藏 query 与 fragment（token 参数）。 */
    internal fun maskUrl(url: String): String {
        val q = url.indexOf('?')
        val h = url.indexOf('#')
        val cut = listOf(q, h).filter { it >= 0 }.minOrNull() ?: return url
        val base = url.substring(0, cut)
        return if (q >= 0 && (h < 0 || q < h)) "$base?***" else base
    }

    /** 文本中所有 http(s) 链接统一掩码，供日志与报错脱敏。 */
    internal fun maskText(s: String): String =
        Regex("https?://[^\\s\"'<>）)]+").replace(s) { maskUrl(it.value) }

    internal fun validateYaml(text: String): String? {
        if (text.length > 2_000_000) return "配置过大（超过 2MB），已拒绝"
        return try {
            val opts = org.yaml.snakeyaml.LoaderOptions()
            opts.codePointLimit = 2_000_000
            val root = Yaml(opts).load<Any?>(text)
            when {
                root !is Map<*, *> -> "配置不是合法的 YAML 映射"
                !root.containsKey("proxies") && !root.containsKey("proxy-providers") ->
                    "配置缺少 proxies 或 proxy-providers 字段，请确认是 Clash 订阅"
                else -> loopbackError(root)
            }
        } catch (e: Exception) {
            "YAML 解析失败: ${e.message?.take(200)}"
        }
    }

    /** 拒绝指向本机混合端口的代理节点，避免导入后形成代理自环。 */
    private fun loopbackError(root: Map<*, *>): String? {
        val proxies = root["proxies"] as? List<*> ?: return null
        for (p in proxies) {
            val m = p as? Map<*, *> ?: continue
            val server = m["server"]?.toString()?.lowercase() ?: continue
            val port = (m["port"] as? Number)?.toInt() ?: continue
            if (port == mixedPort && server in setOf("127.0.0.1", "localhost", "::1", "0.0.0.0")) {
                return "含回环代理节点 ${m["name"] ?: server}（指向本机 $mixedPort，会自环），已拒绝"
            }
        }
        return null
    }

    /** 强制覆盖本地运行必需的基础字段，避免订阅配置破坏 WebView 代理与 API 通道。 */
    internal fun ensureBasics(yamlText: String): String {
        var text = yamlText
        val required = linkedMapOf(
            "mixed-port" to mixedPort.toString(),
            "port" to "0",
            "socks-port" to "0",
            "allow-lan" to "false",
            "bind-address" to "127.0.0.1",
            "external-controller" to "127.0.0.1:$apiPort",
            "secret" to "\"$apiSecret\""
        )
        val header = StringBuilder()
        for ((k, v) in required) {
            val re = Regex("(?m)^$k:.*$")
            if (re.containsMatchIn(text)) {
                text = re.replace(text, "$k: $v")
            } else {
                header.append("$k: $v\n")
            }
        }
        // dns.listen 若由订阅配置提供，同样挪到专用端口：与其它 Clash 客户端的
        // 默认 1053 冲突时内核会因绑定失败而启动不起来。只改 dns 下的二级键。
        val dnsListen = Regex("(?m)^(  )listen:\\s*.*$")
        if (dnsListen.containsMatchIn(text)) {
            text = dnsListen.replace(text, "$1listen: 127.0.0.1:$DNS_LISTEN_PORT")
        }
        return header.toString() + text
    }

    // ------------------------------------------------------------------ 运行模式与应用设置

    /** GET /configs 读取当前运行模式（global/rule/direct）。 */
    suspend fun fetchMode(): String? = withContext(Dispatchers.IO) {
        apiGet("/configs")?.let { runCatching { JSONObject(it).optString("mode") }.getOrNull() }
    }

    /** PATCH /configs 切换运行模式，成功后持久化为用户偏好。 */
    suspend fun setMode(mode: String): Boolean = withContext(Dispatchers.IO) {
        val body = JSONObject().put("mode", mode).toString().toRequestBody(jsonType)
        val req = apiBuilder("/configs").patch(body).build()
        val ok = runCatching { localClient.newCall(req).execute().use { it.isSuccessful } }.getOrDefault(false)
        if (ok) {
            setPreferredMode(mode)
            // 全局模式语义：所有流量必须经代理转发。若 GLOBAL 组当前选中 DIRECT，
            // 自动改选第一个真实节点，避免"全局"名不副实
            if (mode == "global") ensureGlobalRoute()
        }
        ok
    }

    /** 全局模式下确保 GLOBAL 组选中真实代理节点（而非 DIRECT/策略组）。 */
    private suspend fun ensureGlobalRoute() {
        val snap = fetchProxies()
        val global = snap.groups.firstOrNull { it.name == "GLOBAL" } ?: return
        if (global.now != "DIRECT") return
        val skip = setOf("DIRECT", "REJECT", "PASS")
        val groupTypes = setOf("Selector", "URLTest", "Fallback", "LoadBalance", "Relay")
        val candidate = global.all.firstOrNull { name ->
            name !in skip && (snap.types[name] ?: "") !in groupTypes
        } ?: return
        if (selectNode("GLOBAL", candidate)) {
            appendLog("[ProxyManager] 全局模式：GLOBAL 已自动选择节点 $candidate")
        }
    }

    fun isProxyEnabled(): Boolean = prefs().getBoolean("proxy_enabled", true)
    fun setProxyEnabled(v: Boolean) = prefs().edit().putBoolean("proxy_enabled", v).apply()

    fun preferredMode(): String = prefs().getString("core_mode", "rule") ?: "rule"
    fun setPreferredMode(m: String) = prefs().edit().putString("core_mode", m).apply()

    fun isDesktopUa(): Boolean = prefs().getBoolean("ua_desktop", false)
    fun setDesktopUa(v: Boolean) = prefs().edit().putBoolean("ua_desktop", v).apply()

    /** 搜索引擎偏好：google / bing / baidu / duckduckgo。 */
    fun searchEngine(): String = prefs().getString("search_engine", "google") ?: "google"
    fun setSearchEngine(v: String) = prefs().edit().putString("search_engine", v).apply()

    /** 地址栏搜索建议开关（本地历史/收藏 + 引擎 suggest 下拉）。 */
    fun isSuggestEnabled(): Boolean = prefs().getBoolean("suggest_enabled", true)
    fun setSuggestEnabled(v: Boolean) = prefs().edit().putBoolean("suggest_enabled", v).apply()

    /** WebRTC 防泄露：普通标签禁用 RTCPeerConnection（无痕标签强制禁用，不受开关影响）。 */
    fun isWebRtcBlock(): Boolean = prefs().getBoolean("webrtc_block", false)
    fun setWebRtcBlock(v: Boolean) = prefs().edit().putBoolean("webrtc_block", v).apply()

    /** 轻量 GET（与订阅拉取同通道），供搜索建议等使用；须在 IO 线程调用。 */
    fun httpGet(url: String): String? = runCatching {
        client.newCall(okhttp3.Request.Builder().url(url).build()).execute()
            .use { if (it.isSuccessful) it.body?.string() else null }
    }.getOrNull()

    /** 网页内打开新页面（target=_blank / window.open）是否默认新建标签。 */
    fun isOpenNewTab(): Boolean = prefs().getBoolean("open_new_tab", true)
    fun setOpenNewTab(v: Boolean) = prefs().edit().putBoolean("open_new_tab", v).apply()

    /** 外观模式：light / dark / system */
    fun themeMode(): String = prefs().getString("theme_mode", "system") ?: "system"
    fun setThemeMode(m: String) = prefs().edit().putString("theme_mode", m).apply()

    // ------------------------------------------------------------------ 多订阅保存

    private fun prefs() = appContext.getSharedPreferences("proxy_prefs", Context.MODE_PRIVATE)

    fun listSubscriptions(): List<String> {
        val raw = prefs().getString("sub_urls", "[]") ?: "[]"
        // 旧版明文列表兼容：读取后升级加密静置
        val json = if (raw.startsWith("[")) {
            runCatching { prefs().edit().putString("sub_urls", SecretStore.encrypt(raw)).apply() }
            raw
        } else {
            SecretStore.decrypt(raw) ?: "[]"
        }
        val arr = runCatching { JSONArray(json) }.getOrDefault(JSONArray())
        return (0 until arr.length()).map { arr.getString(it) }
    }

    fun addSubscription(url: String) {
        val list = listSubscriptions().toMutableList()
        list.remove(url)
        list.add(0, url)
        prefs().edit()
            .putString("sub_urls", SecretStore.encrypt(JSONArray(list.take(10)).toString()))
            .apply()
    }

    fun removeSubscription(url: String) {
        val list = listSubscriptions().toMutableList()
        list.remove(url)
        prefs().edit().putString("sub_urls", SecretStore.encrypt(JSONArray(list).toString())).apply()
        val meta = metaObj()
        meta.remove(url)
        saveMeta(meta)
        runCatching { profileFile(url).delete() }
        if (activeSub() == url) {
            setActiveSub(list.firstOrNull() ?: "")
        }
    }

    /**
     * 删除订阅档案并同步运行态（面板删除入口用）。
     * - 删的不是当前生效档案：只删档案，不动运行配置。
     * - 删的是当前生效档案且还有其它档案：自动切换到剩余第一个档案并热重载。
     * - 删的是最后一个档案：恢复默认空配置（proxies 为空、MATCH,DIRECT），让旧的
     *   策略组/节点真正消失；内核未运行时只写盘，不擅自拉起内核。
     * 返回 null 表示成功，否则为错误信息。
     */
    suspend fun removeSubscriptionAndApply(url: String): String? = withContext(Dispatchers.IO) {
        val wasActive = activeSub() == url
        removeSubscription(url)
        if (!wasActive) return@withContext null
        val remaining = listSubscriptions()
        if (remaining.isNotEmpty()) {
            val next = remaining.first()
            val text = readProfile(next) ?: return@withContext updateSubscription(next)
            val err = saveConfigAndApply(text, restartIfStopped = false)
            if (err == null) setActiveSub(next)
            return@withContext err
        }
        val fallback = runCatching {
            appContext.assets.open("default_config.yaml").use { it.readBytes().toString(Charsets.UTF_8) }
        }.getOrNull() ?: return@withContext null
        val err = saveConfigAndApply(fallback, restartIfStopped = false)
        if (err == null) setActiveSub("")
        err
    }
}
