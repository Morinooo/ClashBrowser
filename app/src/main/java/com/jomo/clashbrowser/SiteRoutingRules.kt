package com.jomo.clashbrowser

import java.net.IDN
import java.net.URI

/** 站点分流动作（v2.0.0-alpha.1）。 */
enum class SiteAction { PROXY, DIRECT, BLOCK }

/** 单条站点分流规则；[host] 为归一化后的域名。 */
data class SiteRule(
    val host: String,
    val action: SiteAction,
    val time: Long = System.currentTimeMillis()
)

/** 运行配置 `proxy-groups` 中的一个策略组。 */
data class PolicyGroup(val name: String, val type: String)

/** [SiteRoutingRules.inject] 的结果（纯数据，便于单测与 UI 提示）。 */
data class SiteRoutingResult(
    val text: String,
    val applied: Int,
    val skipped: Int,
    val group: String?,
    val supported: Boolean
)

/**
 * 站点分流的纯逻辑（v2.0.0-alpha.1）：
 * - host 归一化；
 * - 从配置文本解析 `proxy-groups`（不依赖内核运行，内核未启动也能正确注入）；
 * - 生成 mihomo 规则并"置顶"注入到 `rules` 块；
 * - 带标记注释，重复注入幂等，清空规则可移除注入块。
 *
 * 纯 JVM 逻辑，由 SiteRoutingRulesTest 直接测试；不读写磁盘/不做网络。
 */
internal object SiteRoutingRules {

    const val MARK_BEGIN = "# cb-site-routing begin"
    const val MARK_END = "# cb-site-routing end"

    private val EXCLUDED_GROUPS = setOf("DIRECT", "REJECT", "GLOBAL", "PASS", "REJECT-DROP")

    /** 归一化 host：小写、去端口/尾点、IDN 转 punycode；非法返回 null。 */
    fun normalizeHost(raw: String?): String? {
        val input = raw?.trim().orEmpty()
        if (input.isEmpty()) return null
        val host = runCatching { URI(input) }.getOrNull()?.host
            ?: input.substringBefore('/').substringBefore('?').substringBefore('#')
                .substringBefore(':')
        val h = host.trim().trimEnd('.').lowercase()
        if (h.isEmpty()) return null
        val ascii = runCatching { IDN.toASCII(h) }.getOrNull() ?: return null
        if (ascii.length > 253) return null
        if (!ascii.contains('.')) return null
        if (!ascii.all { it.isLetterOrDigit() || it == '.' || it == '-' }) return null
        return ascii
    }

    /** 从配置文本解析 proxy-groups 的 name/type（块状列表；flow 风格返回空）。 */
    fun parseGroups(yaml: String): List<PolicyGroup> {
        val out = mutableListOf<PolicyGroup>()
        var inGroups = false
        var lastName: String? = null
        var lastType: String? = null

        fun flush() {
            val name = lastName
            val type = lastType
            if (name != null && type != null && !name.contains(',')) out.add(PolicyGroup(name, type))
            lastName = null
            lastType = null
        }

        fun readKv(text: String) {
            val idx = text.indexOf(':')
            if (idx <= 0) return
            val key = text.substring(0, idx).trim()
            val value = text.substring(idx + 1).trim()
                .substringBefore(" #").trim()
                .trim('"', '\'')
            when (key) {
                "name" -> lastName = value
                "type" -> lastType = value
            }
        }

        for (rawLine in yaml.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val topLevel = rawLine.isNotEmpty() && rawLine[0] != ' ' && rawLine[0] != '\t' && rawLine[0] != '-'
            if (topLevel) {
                if (line == "proxy-groups:") {
                    inGroups = true
                    continue
                }
                if (inGroups) {
                    flush()
                    inGroups = false
                }
                continue
            }
            if (!inGroups) continue
            if (line.startsWith("- ")) {
                flush()
                readKv(line.removePrefix("- ").trim())
            } else {
                readKv(line)
            }
        }
        flush()
        return out
    }

    /** 自动候选组：第一个 Selector（排除 DIRECT/REJECT/GLOBAL/PASS）。 */
    fun autoGroup(groups: List<PolicyGroup>): String? = groups.firstOrNull { g ->
        g.type.contains("select", ignoreCase = true) &&
            g.name.uppercase() !in EXCLUDED_GROUPS &&
            !g.name.contains(',')
    }?.name

    /** 目标组：用户指定优先（必须存在于配置），否则自动选第一个 Selector。 */
    fun resolveGroup(groups: List<PolicyGroup>, preferred: String?): String? {
        val preferredName = preferred?.trim().orEmpty()
        if (preferredName.isNotEmpty()) {
            groups.firstOrNull { it.name == preferredName }?.let { return it.name }
        }
        return autoGroup(groups)
    }

    /** 生成单条 mihomo 规则（不含 "- " 前缀）；PROXY 无可用组返回 null。 */
    fun ruleLine(host: String, action: SiteAction, group: String?): String? = when (action) {
        SiteAction.DIRECT -> "DOMAIN-SUFFIX,$host,DIRECT"
        SiteAction.BLOCK -> "DOMAIN-SUFFIX,$host,REJECT"
        SiteAction.PROXY -> group?.takeIf { it.isNotBlank() && !it.contains(',') }
            ?.let { "DOMAIN-SUFFIX,$host,$it" }
    }

    /**
     * 将站点规则置顶注入运行配置：
     * 1. 先移除旧的注入块（保证幂等）；
     * 2. `rules:` 缺失时在文件末尾追加；
     * 3. flow 风格 `rules: [...]` 不支持（原样返回并标记 supported=false）；
     * 4. 规则目标组按配置内 proxy-groups 解析，避免注入不存在的组导致配置加载失败。
     */
    fun inject(runtimeYaml: String, rules: List<SiteRule>, preferredGroup: String?): SiteRoutingResult {
        val nl = if (runtimeYaml.contains("\r\n")) "\r\n" else "\n"
        val lines = runtimeYaml.split(nl)

        val cleaned = mutableListOf<String>()
        var inside = false
        for (line in lines) {
            val t = line.trim()
            if (t == MARK_BEGIN) {
                inside = true
                continue
            }
            if (inside && t == MARK_END) {
                inside = false
                continue
            }
            if (!inside) cleaned.add(line)
        }

        var rulesIdx = -1
        for ((i, line) in cleaned.withIndex()) {
            if (line.isEmpty() || line[0] == ' ' || line[0] == '\t') continue
            if (line.trimStart().startsWith("rules:")) {
                rulesIdx = i
                break
            }
        }

        val groups = parseGroups(cleaned.joinToString("\n"))
        val group = resolveGroup(groups, preferredGroup)

        if (rulesIdx >= 0) {
            val afterColon = cleaned[rulesIdx].substringAfter(':', "").trim()
            if (afterColon.isNotEmpty() && !afterColon.startsWith("#")) {
                return SiteRoutingResult(runtimeYaml, 0, rules.size, group, false)
            }
        }

        val ruleLines = mutableListOf<String>()
        var applied = 0
        var skipped = 0
        for (rule in rules) {
            val line = ruleLine(rule.host, rule.action, group)
            if (line == null) {
                skipped++
            } else {
                ruleLines.add(line)
                applied++
            }
        }

        if (rulesIdx < 0) {
            if (ruleLines.isEmpty()) {
                return SiteRoutingResult(cleaned.joinToString(nl), 0, skipped, group, true)
            }
            // 配置里没有 rules 段：补一个块状 rules 列表，再插入置顶规则
            val block = mutableListOf("rules:")
            block.add("  $MARK_BEGIN")
            ruleLines.forEach { block.add("  - $it") }
            block.add("  $MARK_END")
            return SiteRoutingResult((cleaned + block).joinToString(nl), applied, skipped, group, true)
        }

        val prefix = detectIndent(cleaned, rulesIdx)
        val block = mutableListOf<String>()
        if (ruleLines.isNotEmpty()) {
            block.add("$prefix$MARK_BEGIN")
            ruleLines.forEach { block.add("$prefix- $it") }
            block.add("$prefix$MARK_END")
        }
        val out = cleaned.toMutableList()
        out.addAll(rulesIdx + 1, block)
        return SiteRoutingResult(out.joinToString(nl), applied, skipped, group, true)
    }

    /** 检测 rules 列表缩进：沿用已有列表项，否则两空格。 */
    private fun detectIndent(lines: List<String>, rulesIdx: Int): String {
        for (i in rulesIdx + 1 until lines.size) {
            val line = lines[i]
            if (line.isBlank() || line.trim().startsWith("#")) continue
            val trimmed = line.trimStart()
            if (trimmed.startsWith("- ")) return line.substring(0, line.length - trimmed.length)
            return "  "
        }
        return "  "
    }
}
