package com.jomo.clashbrowser

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/**
 * 站点分流规则的独立存储（v2.0.0-alpha.1）：
 * 与订阅 YAML 解耦；沿用 SecretStore 加密（站点列表属于浏览行为）；最多 [MAX_RULES] 条。
 *
 * 首次读取时解密并缓存，写操作同步更新缓存；所有磁盘操作都不在调用方线程上阻塞太久
 * （规则量上限 500，加密为单次小数据 AES-GCM）。
 */
object SiteRoutingStore {

    const val MAX_RULES = 500

    private const val PREFS = "routing_prefs"
    private const val KEY_RULES = "site_rules"
    private const val KEY_DEFAULT_GROUP = "default_group"

    private lateinit var prefs: SharedPreferences
    private var cache: List<SiteRule>? = null

    fun init(context: Context) {
        if (::prefs.isInitialized) return
        prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }

    fun rules(): List<SiteRule> {
        cache?.let { return it }
        val list = runCatching {
            val raw = prefs.getString(KEY_RULES, null)
            if (raw.isNullOrEmpty()) emptyList()
            else decode(SecretStore.decrypt(raw) ?: "")
        }.getOrDefault(emptyList())
        cache = list
        return list
    }

    fun ruleFor(host: String): SiteRule? = rules().firstOrNull { it.host == host }

    fun defaultGroup(): String =
        runCatching { prefs.getString(KEY_DEFAULT_GROUP, "") }.getOrNull().orEmpty()

    fun setDefaultGroup(group: String) {
        runCatching { prefs.edit().putString(KEY_DEFAULT_GROUP, group.trim()).apply() }
    }

    /** 新增/覆盖规则；达到上限且是新 host 时返回 false。 */
    fun setRule(host: String, action: SiteAction): Boolean {
        val normalized = SiteRoutingRules.normalizeHost(host) ?: return false
        val current = rules().toMutableList()
        val index = current.indexOfFirst { it.host == normalized }
        if (index >= 0) {
            current[index] = SiteRule(normalized, action)
        } else {
            if (current.size >= MAX_RULES) return false
            current.add(0, SiteRule(normalized, action))
        }
        persist(current)
        return true
    }

    fun removeRule(host: String) {
        val normalized = SiteRoutingRules.normalizeHost(host) ?: return
        persist(rules().filterNot { it.host == normalized })
    }

    fun clear() {
        persist(emptyList())
    }

    private fun persist(list: List<SiteRule>) {
        cache = list
        runCatching {
            prefs.edit().putString(KEY_RULES, SecretStore.encrypt(encode(list))).apply()
        }
    }

    private fun encode(list: List<SiteRule>): String {
        val array = JSONArray()
        list.forEach { rule ->
            array.put(
                JSONObject()
                    .put("h", rule.host)
                    .put("a", rule.action.name)
                    .put("t", rule.time)
            )
        }
        return array.toString()
    }

    private fun decode(json: String): List<SiteRule> {
        if (json.isBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(json)
            (0 until array.length()).mapNotNull { i ->
                val obj = array.optJSONObject(i) ?: return@mapNotNull null
                val host = SiteRoutingRules.normalizeHost(obj.optString("h")) ?: return@mapNotNull null
                val action = runCatching { SiteAction.valueOf(obj.optString("a")) }.getOrNull()
                    ?: return@mapNotNull null
                SiteRule(host, action, obj.optLong("t"))
            }.take(MAX_RULES)
        }.getOrDefault(emptyList())
    }
}
