# Alpha.1 Design — One-Tap Site Routing | 一键域名分流设计

- Status / 状态：**Implemented，待 CI 与真机验证**（2026-12-14）
- Branch / 分支：`dev/2.0`
- Target / 目标版本：`v2.0.0-alpha.1`（versionCode `20001`）
- Related decision / 对应决策：`docs/ROADMAP-2.0.md` → Confirmed decisions #2

---

## 1. 目标与范围 | Goal & Scope

在地址栏为**当前站点**提供「走代理 / 直连 / 屏蔽」一键分流，规则独立存储、自动置顶，更新订阅后仍生效，不需要用户手写 YAML。

In scope:
- 地址栏快捷菜单（当前 host → Proxy / Direct / Block / 清除）。
- 规则独立存储 + 置顶注入 + 热重载。
- 默认分流组（用户指定；未指定时自动解析）。
- 「更多 → 站点分流」管理页（列表 / 默认组 / 删除 / 清空）。

Out of scope（本里程碑不做）:
- 正则/通配符规则编辑器（只做精确 host 的 DOMAIN-SUFFIX）。
- 按标签页/容器区分规则（容器在 beta 里程碑）。
- 规则云同步（GA 里程碑）。
- 修改用户订阅内容或用户手写规则（只在其前面插入）。

---

## 2. 数据模型 | Data model

```kotlin
enum class SiteAction { PROXY, DIRECT, BLOCK }

data class SiteRule(
    val host: String,      // 归一化后的域名（见 §3）
    val action: SiteAction,
    val time: Long = System.currentTimeMillis()
)
```

约束：
- **同一 host 唯一**：再次设置覆盖 `action` 并刷新 `time`。
- 上限 **500 条**（建议值，待确认）：达到上限时拒绝新增并提示，不静默丢弃。
- 排序：按 `time` 倒序（仅用于展示与稳定输出；匹配语义与顺序无关，因为 host 唯一）。

存储（`routing_prefs`，MODE_PRIVATE）：
- `site_rules`：`SecretStore.encrypt(JSONArray)` —— 站点列表属于浏览行为，沿用项目 at-rest 加密（AES-GCM + Keystore）。
  - 解密失败 → 回退空列表并写 `CoreEventLog`（与订阅列表同样的行为；换机/清数据后规则丢失可接受）。
- `default_group`：String，空串表示「自动」。

---

## 3. Host 归一化 | Normalization

`normalizeHost(raw)`：
1. trim；为空返回 null。
2. 用 `java.net.URI` 取 host（失败则按纯 host 处理）。
3. 小写、去尾部点号、去端口（URI.host 已去端口）。
4. 非 ASCII 域名用 `java.net.IDN.toASCII` 转换（punycode）。
5. 校验：必须包含 `.` 或以 localhost 结尾；拒绝 `about:`、`data:` 等非 http(s) scheme。
6. 长度上限 253。

示例：`HTTPS://M.Example.com:443/path` → `m.example.com`。

---

## 4. 规则生成 | Rule generation

| 动作 | mihomo 规则 |
|---|---|
| DIRECT | `DOMAIN-SUFFIX,<host>,DIRECT` |
| BLOCK | `DOMAIN-SUFFIX,<host>,REJECT` |
| PROXY | `DOMAIN-SUFFIX,<host>,<group>` |

- `group` = 用户指定的默认分流组；未指定时从**配置文本的 `proxy-groups`** 解析（不依赖内核运行）：取第一个 `type` 含 `select`、名称不在 `{DIRECT, REJECT, GLOBAL, PASS}` 的组。
- 内核未运行也能正确解析与注入（纯文本解析），不会写入不存在的组导致配置加载失败。
- **注入前校验组名**：规则目标组必须出现在该配置的 `proxy-groups` 中；缺失时**跳过该条规则**（不注入），避免整份配置加载失败。管理页在"当前配置没有可用策略组"时给出提示。
- 使用 `DOMAIN-SUFFIX`：精确 host 会同时覆盖其子域（漫画站常见 `m.example.com`），符合"整站分流"的直觉。

---

## 5. 注入实现 | Injection（关键）

新增纯函数对象（可单测，不依赖 Android）：

```kotlin
internal object SiteRoutingRules {
    fun normalizeHost(raw: String?): String?
    fun ruleLine(rule: SiteRule, group: String?): String?   // PROXY 且 group 为空 → null
    fun inject(runtimeYaml: String, rules: List<SiteRule>, group: String?): String
}
```

`inject` 约定：
1. 生成规则行（保持与配置相同的换行风格 LF/CRLF）。
2. 定位行首无缩进的 `rules:`：
   - **块状列表**（`rules:` 后无内容，下一行是 `  - ...` 或 `- ...`）：自定义规则插到 `rules:` 下一行，缩进沿用下一行规则。
   - **无 `rules:`**：文件末尾追加 `rules:` + 缩进规则。
   - **flow 风格**（`rules: [...]`）或行内已有值：不支持，返回原文，并让调用方提示「请改为块状 rules 列表」。
3. 自定义规则永远位于订阅/用户规则**之前**（置顶，符合 mihomo 顺序匹配语义）。
4. 幂等：若配置已包含由本模块注入的规则（以统一注释标记，如 `# cb-site-routing`），先移除旧块再插入，避免重复累积。

**收口（必须）**：`ProxyManager` 所有"写运行配置"的路径统一走一个函数，避免遗漏：

```kotlin
private fun buildRuntimeConfig(raw: String): String =
    SiteRoutingRules.inject(ensureBasics(raw), SiteRoutingStore.rules(), SiteRoutingStore.defaultGroup())
```

覆盖路径：
- `init()` 首次写盘
- `saveConfigAndApply()`（订阅更新、切换档案、YAML 编辑器保存都会经过它）
- `ensureRuntimeConfig()`（运行期配置自愈）

生效：
- `applySiteRules()`：读取当前 `config.yaml` → `buildRuntimeConfig` → 原子写盘 + 更新 `config.enc` → 若内核 RUNNING 则 `reloadConfig()`（`PUT /configs?force=true`）。
- 不修改 `active_sub` 指针（与"自定义 YAML"路径区分）。
- 连续操作 **300 ms 防抖**，合并为一次写盘 + reload。
- 内核未运行：只写盘，下次启动生效。

---

## 6. UI 设计 | UI

### 6.1 地址栏入口
- 非主页且 host 非空时，地址栏右侧（代理状态圆点旁）显示分流图标：
  - 无规则：默认色；PROXY：主题紫；DIRECT：灰；BLOCK：红。
- 点击弹出 `DropdownMenu`：
  - `走代理（<组名>）` —— 无法解析组时置灰；
  - `直连`；
  - `屏蔽`；
  - `清除本站规则`（仅当已有规则时显示）。
- 选中后 Toast：「m.example.com 已设置为走代理（组：XXX）」，失败时显示具体原因。

### 6.2 管理页
工具箱 → 更多 → **站点分流**：
- 默认分流组：下拉/单选（列出 Selector 组 + 「自动」）；
- 规则列表：host、动作、时间、删除按钮；
- 清空全部：二次确认（沿用项目破坏性操作规范）；
- 空态文案：「还没有站点规则。打开网页后点地址栏的分流图标即可设置。」

### 6.3 状态提示
- 当前配置没有可用 Selector 组时，管理页提示「走代理规则暂不生效」；
- reload 失败时 Toast + 内核日志。

---

## 7. 文件级改动清单 | Files

| 文件 | 改动 |
|---|---|
| `SiteRoutingStore.kt`（新增） | 数据模型、加密持久化、增删查、默认组、上限、事件日志 |
| `SiteRoutingRules.kt`（新增） | `normalizeHost` / `ruleLine` / `inject`（纯函数） |
| `ProxyManager.kt` | `buildRuntimeConfig()` 收口三处写盘；`applySiteRules()`；`selectorGroups()` / `resolveDefaultRoutingGroup()`；注入前组名校验 |
| `MainActivity.kt` | 地址栏分流图标 + `DropdownMenu` + 动作 + 300ms 防抖 |
| `ToolboxSheet.kt` | 「更多」页新增「站点分流」入口与管理页 |
| `SiteRoutingRulesTest.kt`（新增） | 单测（见 §8） |
| `CHANGELOG.md` / `docs/releases/v2.0.0-alpha.1.md` / About | alpha.1 发布时更新 |

---

## 8. 测试计划 | Tests

纯 JVM（`SiteRoutingRulesTest`）：
1. `normalizeHost`：大小写、端口、尾点、IDN、空、非法 scheme、超长。
2. `ruleLine`：三种动作；PROXY 无组 → null；host 为空 → null。
3. `inject`：
   - 无 `rules:` → 末尾追加；
   - 块状 `rules:`（2 空格 / 无缩进）→ 插到头部且缩进正确；
   - CRLF 配置 → 保持 CRLF；
   - flow 风格 → 返回原文；
   - 重复注入 → 幂等（不累积）；
   - 订阅规则未被改动（内容前缀保持不变）。
4. 默认组解析：纯函数输入 `(名称, 类型)` 列表 → 期望结果（排除 DIRECT/REJECT/GLOBAL/PASS，取第一个 Selector）。

真机回归清单：
- 设置「直连」→ 打开该站，确认不走代理（内核日志/出口 IP）。
- 设置「屏蔽」→ 页面被拒绝。
- 设置「走代理」→ 走默认组；切换组后生效。
- 更新订阅 / 切换档案 / 保存自定义 YAML 后，规则仍置顶生效。
- 删除规则 / 清空后恢复原行为。
- 内核未运行时设置，启动内核后生效。
- 组名失效（订阅换组名）→ 配置仍能加载，列表标红。

---

## 9. 风险与边界 | Risks

| 风险 | 处理 |
|---|---|
| 与用户手写 YAML 重复/冲突 | 自定义规则用注释标记块 + 管理页提示「自动置顶，无需手写」 |
| 订阅更新后组名变化 | 注入前校验组名；缺失则跳过该条并提示，避免配置加载失败 |
| flow 风格 `rules:` | 不支持，返回原文并提示 |
| 加密规则依赖 Keystore | 换机/清数据后规则丢失（与订阅列表一致，接受） |
| reload 过于频繁 | 300ms 防抖，合并写盘与 reload |
| 规则过多影响匹配性能 | 500 条上限；mihomo 原生规则匹配，非 WebView 热路径 |

---

## 10. Definition of Done

1. 地址栏可对当前 host 设置三种动作，内核运行中 ≤1s 生效。
2. 更新/切换订阅、保存自定义 YAML 后，规则仍置顶生效。
3. 删除/清空规则后恢复订阅规则行为。
4. 内核未运行时设置只写盘，下次启动生效。
5. 默认组可指定/自动解析；组缺失有明确提示且不影响配置加载。
6. 单测覆盖 normalize / ruleLine / inject / 默认组解析。
7. CI（build + unit tests + lint）通过。
8. 1.x 配置与数据格式零破坏。

---

## 11. 已确认决策 | Confirmed decisions（2026-12-14）

1. 地址栏**新增分流图标**（紧邻页内查找/刷新图标组），不塞进「更多」菜单。
2. 默认分流组选择器放在「站点分流」管理页。
3. 站点规则采用 **SecretStore 加密存储**。
4. 规则上限 **500 条**。
