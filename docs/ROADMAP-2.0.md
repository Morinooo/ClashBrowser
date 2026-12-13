# ClashBrowser 2.0 Roadmap | 开发路线图

> **Vision / 愿景**：Evolving ClashBrowser from a lightweight single-context proxy browser into a multi-container, privacy-hardened, and extensible mobile browsing workspace — still with zero VPN permission and zero background bloat.
> 让 ClashBrowser 从“轻量单环境内置代理浏览器”进化为“多容器隔离、隐私强化、可扩展的移动端生产力浏览器”——同时依然保持**零 VPN 权限**与**零后台残留**的初心。

> **Status（2026-12-13）**：本路线图已评审并固化。2.0 在 `dev/2.0` 分支以 PR 方式推进，`main` 仅维护 1.x 稳定版与热修复；2.0 使用独立 `versionCode` 号段（从 `20001` 起），带 `-` 的 tag（如 `v2.0.0-alpha.1`）自动发布为 GitHub prerelease。

## Confirmed decisions | 已确认的决策

| # | Topic | 结论 |
|---|---|---|
| 1 | Container exit / 容器出口 | 2.0 **不做**多端口与并行出口；容器只做 WebView Profile 存储隔离（Cookie / LocalStorage / 缓存，多账号不串号）。代理出口维持**单一全局端口**；容器最多绑定一个偏好策略组，切换容器时**静默调 API 切节点、不强制刷新页面** |
| 2 | One-tap domain routing / 一键分流 | 支持用户指定「默认分流组」；未指定时自动排除 `DIRECT` / `REJECT` / `GLOBAL` 后取第一个 `Selector` 组。自定义规则**独立存储**，每次更新订阅后**自动置顶拼接**并热重载 |
| 3 | Storage / 存储层 | Room + DataStore 迁移**移出 2.0**，且不做新旧双轨混用；2.0 完全不动现有存储层（现有数据规模用文件/SharedPreferences 足够） |
| 4 | Cloud sync / 云同步 | 首版只做**手动加密备份与恢复**（本地加密打包后上传；覆盖或增量导入），WebDAV 优先、Gist 后置；**不做双向自动合并** |
| 5 | Versioning / 版本 | `versionCode` 2.0 从 `20001` 起独立递增（1.x 继续 31、32…）；带 `-` 的 tag 由 release workflow 自动标记 `prerelease: true` |
| 6 | Branching / 分支 | 新建 `dev/2.0` 分支 + PR 推进 2.0；`main` 只维护 1.x；`v2.0.0` GA 后合并回 `main` |

**Already shipped in 1.x（已上线，不再作为 2.0 待办）**

- WebRTC 防泄露：v1.16.1（无痕标签强制禁用 `RTCPeerConnection`，普通标签可在「更多」里开关）
- 外部 VPN 共存与内核自愈：v1.16.5（三证据健康检查、运行期配置自愈、单飞有限恢复、本地控制通道 `NO_PROXY`、哨兵服务被系统回收后重新武装）

---

## Milestones Overview | 里程碑概览

| Milestone | Codename / 代号 | Core Focus / 核心目标 | Status / 状态 |
| :--- | :--- | :--- | :--- |
| **`v2.0.0-alpha.1`** | **Flow & Control** | One-handed UX, WebRTC leak protection & one-tap domain routing<br>单手交互优化、WebRTC 防泄露与一键域名分流 | In design |
| **`v2.0.0-beta.1`** | **Multi-Container** | WebView Multi-Profile isolation & container-bound policy group<br>WebView 多容器存储隔离与容器绑定策略组 | Planned |
| **`v2.0.0` (GA)** | **Ecosystem & Core** | Lightweight Userscript engine, domain-level filter lists & manual encrypted backup<br>轻量化油猴脚本引擎、域名级规则订阅与手动加密备份 | Planned |

---

## Detailed Tasks | 详细任务清单

### 🚩 Milestone 1: `v2.0.0-alpha.1` — UX & Traffic Control (交互升级与快捷分流)

Focus on high-frequency daily usability improvements and network privacy hardening without breaking existing 1.x configurations.
聚焦高频日用交互痛点与基础网络隐私补齐，完全兼容 1.x 现有配置。

- [ ] **Bottom Address Bar & Swipe Gestures | 底部地址栏与手势切换**
  - Add a toggle for bottom-aligned floating address bar & toolbar for easier one-handed reach.
    新增底部悬浮地址栏/工具栏切换选项，优化大屏单手操作体验。
  - Support horizontal swipe gestures on the address bar to switch between adjacent tabs.
    支持在地址栏左右滑动快速切换相邻标签页。
- [ ] **One-Tap Domain Routing | 当前域名一键快捷分流**
  - Add a quick-action menu in the address bar to route the current host via **Proxy / Direct / Block**.
    在地址栏菜单增加“当前域名走代理 / 直连 / 屏蔽”快捷操作。
  - Automatically generate/update a dynamic rule snippet and hot-reload `mihomo` via REST API (`PUT /configs`) without manual YAML editing.
    自动更新动态规则片段并通过 `mihomo` REST API 热重载，无需手动编辑全屏 YAML。
- [x] **WebRTC IP Leak Prevention | WebRTC 防真实 IP 泄露** — ✅ shipped in v1.16.1
  - 以 `document-start` 脚本禁用 `RTCPeerConnection`；无痕标签强制、普通标签可开关。
  - 2.0 可选增强：保留 WebRTC 能力、仅限制 ICE host candidate 的"细粒度模式"（实现复杂度高，需评估反检测风险）。
- [x] **External VPN Coexistence & Core Recovery | 外部 VPN 冲突兼容与自愈优化** — ✅ shipped in v1.16.5
  - 已实现：进程/配置/控制接口三证据健康检查、运行期配置自愈、单飞有限次数恢复、本地控制通道 `NO_PROXY`、后台服务被系统回收后不再误杀内核。
  - 2.0 可选增强：`ConnectivityManager` 网络变化监听 + 检测到外部 VPN（`TRANSPORT_VPN`）时的 UI 状态提示。

### 🚩 Milestone 2: `v2.0.0-beta.1` — Multi-Container Isolation (多维环境隔离)

Break the single-session limitation by isolating browser storage across workspaces/containers, while keeping one global proxy exit.
打破所有标签页共用同一存储上下文的限制，实现环境隔离；代理出口保持单一全局端口。

- [ ] **WebView Multi-Profile Workspaces | 多容器数据隔离（Multi-Profile）**
  - Leverage `androidx.webkit` `Profile` APIs to isolate Cookies, LocalStorage, and HTTP caches across custom containers (e.g., *Default*, *Work*, *Media*, *Alt Account*).
    基于 `androidx.webkit` 的 `Profile` 机制创建独立容器，隔离不同工作区的 Cookie、LocalStorage 与缓存，支持多账号同时登录互不串号。
- [ ] **Container-bound Preferred Policy Group | 容器绑定偏好策略组**（替代原「分容器多端口」）
  - 代理出口保持单一全局端口（`ProxyController` 是进程级覆盖，无法 per-Profile 绑定端口）。
  - 每个容器可绑定一个偏好策略组；切换容器时通过 mihomo REST **静默切换该组当前节点**，**不强制刷新页面**。
  - 容器未绑定策略组时沿用全局当前选择。
- [ ] **Tab Grouping & Background Tab Freezing | 标签页分组与后台自动冻结**
  - Group tabs by container/workspace in the tab switcher.
    在标签切换器中按容器/工作区对标签页进行视觉分组。
  - Serialize state & thumbnail for inactive background tabs after a configurable timeout, destroying the underlying `WebView` instance to cut RAM usage and restoring on focus.
    引入后台标签自动休眠机制，超时后释放闲置 WebView 实例仅保留状态与截图，切回时秒级恢复以降低内存占用。

### 🚩 Milestone 3: `v2.0.0` (GA) — Extensibility & Ecosystem (脚本生态与扩展能力)

Introduce a lightweight extension ecosystem for power users, plus manual encrypted backup/restore.
为进阶用户引入轻量化扩展与手动加密备份/恢复能力（存储层重构移出 2.0）。

- [ ] **Lightweight Userscript Engine | 轻量化油猴脚本（`.user.js`）支持**
  - Parse standard metadata headers (`@name`, `@match`, `@include`, `@run-at`) and inject scripts via `addDocumentStartJavaScript`.
    支持解析标准油猴脚本头部元数据，并通过 `addDocumentStartJavaScript` 按域名规则注入执行。
  - Provide a secure JS bridge for `GM_xmlhttpRequest` routed through ClashBrowser's internal proxy client.
    提供安全桥接层，使脚本内的 `GM_xmlhttpRequest` 跨域请求同样走内置代理网络栈。
  - 安全红线：桥接必须使用 `WebViewCompat.addWebMessageListener` + origin 白名单，禁止 `addJavascriptInterface`；`@match` 需转换为合法的 `allowedOriginRules`（`*://` 展开为 http + https，避免再次出现非法 `http://*` 导致的崩溃）。
- [ ] **Filter List Subscription | 标准去广告规则订阅**
  - Support importing and periodically updating lightweight ad/tracker filter lists (e.g., EasyList / AdGuard DNS filter subsets) in `shouldInterceptRequest`.
    在现有 Host 黑名单基础上，支持订阅轻量级去广告/反追踪规则列表并在请求拦截层高效匹配。
  - 范围收敛：只做 hosts 与 `||domain^` 域名级子集，不做 ABP 正则与元素隐藏（`##`）；在 `shouldInterceptRequest` 用 host 后缀集合匹配（O(1)），更新在启动/打开设置页时按间隔检查，不引入后台定时任务。
- [ ] **Manual Encrypted Backup & Restore | 手动加密备份与恢复**
  - Export/import an encrypted archive of bookmarks, subscription URLs, custom routing rules and userscripts.
  - 首版只做手动加密备份与恢复（本地加密打包后上传；覆盖或增量导入），WebDAV 优先、Gist 后置，**不做双向自动合并**。
  - 密钥必须由用户口令派生（PBKDF2/Argon2 + 随机 salt）——现有 Keystore 密钥不可导出，无法跨设备解密。

---

## Versioning & Release | 版本与发布

- `dev/2.0`：2.0 开发分支；push 与 PR 均触发 Android CI（build + unit tests + lint）。
- `main`：只维护 1.x（bug fix / 热修复），`versionCode` 继续 31、32…
- 2.0 `versionCode` 从 `20001` 起递增；`versionName` 使用 `2.0.0-alpha.N` / `2.0.0-beta.N` / `2.0.0`。
- Tag：`v2.0.0-alpha.1` 等带 `-` 的 tag 自动发布为 GitHub **prerelease**；`v2.0.0` 正常发布。
- 发布说明放在 `docs/releases/<tag>.md`（release workflow 自动读取）。

## Post-2.0 backlog | 2.0 之后

- Room + DataStore 存储迁移（独立里程碑，需迁移兼容层与回滚方案；不做双轨混用）。
- 云同步：自动同步、冲突合并、Gist 后端。
- 容器并行不同出口（需 TUN / VpnService，违背"零 VPN 权限"定位，暂不纳入）。
- Userscript 进阶 GM API（`GM_setValue` / `GM_addStyle` 等，需权限模型）。

## Contributing & Feedback | 参与贡献

Have ideas or want to claim a task for 2.0? Open an issue tagged with `enhancement` or `v2.0`!
如果你对 2.0 有新的想法或想认领某个模块，欢迎提交带有 `enhancement` 或 `v2.0` 标签的 Issue 进行讨论！
