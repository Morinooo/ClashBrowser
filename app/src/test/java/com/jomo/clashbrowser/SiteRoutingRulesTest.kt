package com.jomo.clashbrowser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 站点分流纯逻辑测试（v2.0.0-alpha.1）：归一化、组解析、规则生成与置顶注入。 */
class SiteRoutingRulesTest {

    private val yaml = """
        mixed-port: 17890
        proxy-groups:
          - name: GLOBAL
            type: select
            proxies: []
          - name: 香港节点
            type: select
            proxies: []
          - name: 自动测速
            type: url-test
            proxies: []
        rules:
          - MATCH,DIRECT
    """.trimIndent()

    @Test
    fun normalizeHostCases() {
        assertEquals("m.example.com", SiteRoutingRules.normalizeHost("https://M.Example.com:443/path?x=1"))
        assertEquals("example.com", SiteRoutingRules.normalizeHost("example.com:8080"))
        assertEquals("example.com", SiteRoutingRules.normalizeHost("  Example.COM.  "))
        assertNull(SiteRoutingRules.normalizeHost("about:home"))
        assertNull(SiteRoutingRules.normalizeHost(""))
        assertNull(SiteRoutingRules.normalizeHost("localhost"))
    }

    @Test
    fun ruleLineCases() {
        assertEquals("DOMAIN-SUFFIX,a.com,DIRECT", SiteRoutingRules.ruleLine("a.com", SiteAction.DIRECT, null))
        assertEquals("DOMAIN-SUFFIX,a.com,REJECT", SiteRoutingRules.ruleLine("a.com", SiteAction.BLOCK, null))
        assertEquals("DOMAIN-SUFFIX,a.com,香港节点", SiteRoutingRules.ruleLine("a.com", SiteAction.PROXY, "香港节点"))
        assertNull(SiteRoutingRules.ruleLine("a.com", SiteAction.PROXY, null))
        assertNull(SiteRoutingRules.ruleLine("a.com", SiteAction.PROXY, "bad,group"))
    }

    @Test
    fun parsesGroupsAndAutoSelection() {
        val groups = SiteRoutingRules.parseGroups(yaml)
        assertEquals(listOf("GLOBAL", "香港节点", "自动测速"), groups.map { it.name })
        // GLOBAL 被排除，第一个 Selector 是 香港节点
        assertEquals("香港节点", SiteRoutingRules.autoGroup(groups))
        assertEquals("香港节点", SiteRoutingRules.resolveGroup(groups, null))
        assertEquals("自动测速", SiteRoutingRules.resolveGroup(groups, "自动测速"))
        // 指定组不存在时回退到自动
        assertEquals("香港节点", SiteRoutingRules.resolveGroup(groups, "不存在的组"))
    }

    @Test
    fun injectPrependsRulesBeforeSubscribedRules() {
        val result = SiteRoutingRules.inject(
            yaml,
            listOf(SiteRule("a.com", SiteAction.DIRECT), SiteRule("b.com", SiteAction.PROXY)),
            null
        )
        assertTrue(result.supported)
        assertEquals(2, result.applied)
        assertEquals(0, result.skipped)
        assertEquals("香港节点", result.group)
        assertTrue(result.text.contains("DOMAIN-SUFFIX,a.com,DIRECT"))
        assertTrue(result.text.contains("DOMAIN-SUFFIX,b.com,香港节点"))
        val lines = result.text.lines()
        val begin = lines.indexOfFirst { it.contains(SiteRoutingRules.MARK_BEGIN) }
        val matchLine = lines.indexOfFirst { it.contains("MATCH,DIRECT") }
        assertTrue("注入块应位于订阅规则之前", begin in 0 until matchLine)
    }

    @Test
    fun injectIsIdempotent() {
        val rules = listOf(SiteRule("a.com", SiteAction.DIRECT))
        val once = SiteRoutingRules.inject(yaml, rules, null).text
        val twice = SiteRoutingRules.inject(once, rules, null).text
        assertEquals(once, twice)
        assertEquals(1, twice.lines().count { it.contains(SiteRoutingRules.MARK_BEGIN) })
        assertEquals(1, twice.lines().count { it.contains("DOMAIN-SUFFIX,a.com") })
    }

    @Test
    fun injectRemovesBlockWhenRulesCleared() {
        val rules = listOf(SiteRule("a.com", SiteAction.DIRECT))
        val injected = SiteRoutingRules.inject(yaml, rules, null).text
        val cleared = SiteRoutingRules.inject(injected, emptyList(), null).text
        assertFalse(cleared.contains("DOMAIN-SUFFIX"))
        assertFalse(cleared.contains(SiteRoutingRules.MARK_BEGIN))
        assertEquals(1, cleared.lines().count { it.contains("MATCH,DIRECT") })
    }

    @Test
    fun appendsRulesWhenNoRulesBlock() {
        val noRules = "mixed-port: 17890\nrules: []\n"
        val flow = SiteRoutingRules.inject(noRules, listOf(SiteRule("c.com", SiteAction.BLOCK)), null)
        assertFalse(flow.supported)

        val blockless = "mixed-port: 17890\n"
        val result = SiteRoutingRules.inject(blockless, listOf(SiteRule("c.com", SiteAction.BLOCK)), null)
        assertTrue(result.supported)
        assertEquals(1, result.applied)
        assertTrue(result.text.contains("rules:"))
        assertTrue(result.text.contains("DOMAIN-SUFFIX,c.com,REJECT"))
    }

    @Test
    fun preservesCrlfAndIndent() {
        val crlf = "mixed-port: 17890\r\nrules:\r\n  - MATCH,DIRECT\r\n"
        val result = SiteRoutingRules.inject(crlf, listOf(SiteRule("d.com", SiteAction.DIRECT)), null)
        assertTrue(result.text.contains("\r\n"))
        assertTrue(result.text.contains("  - DOMAIN-SUFFIX,d.com,DIRECT"))
    }

    @Test
    fun skipsProxyRuleWhenNoGroupAvailable() {
        val noGroups = "mixed-port: 17890\nrules:\n  - MATCH,DIRECT\n"
        val result = SiteRoutingRules.inject(
            noGroups,
            listOf(SiteRule("f.com", SiteAction.PROXY), SiteRule("g.com", SiteAction.DIRECT)),
            null
        )
        assertEquals(1, result.applied)
        assertEquals(1, result.skipped)
        assertFalse(result.text.contains("f.com"))
        assertTrue(result.text.contains("DOMAIN-SUFFIX,g.com,DIRECT"))
    }
}
