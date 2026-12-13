# ClashBrowser 2.0 Roadmap | 开发路线图

> **Vision / 愿景**：Evolving ClashBrowser from a lightweight single-context proxy browser into a multi-container, privacy-hardened, and extensible mobile browsing workspace — still with zero VPN permission and zero background bloat.
> 让 ClashBrowser 从“轻量单环境内置代理浏览器”进化为“多容器隔离、隐私强化、可扩展的移动端生产力浏览器”——同时依然保持**零 VPN 权限**与**零后台残留**的初心。

---

## Milestones Overview | 里程碑概览

| Milestone | Codename / 代号 | Core Focus / 核心目标 | Status / 状态 |
| :--- | :--- | :--- | :--- |
| **`v2.0.0-alpha.1`** | **Flow & Control** | One-handed UX, WebRTC leak protection & one-tap domain routing<br>单手交互优化、WebRTC 防泄露与一键域名分流 | Planned |
| **`v2.0.0-beta.1`** | **Multi-Container** | WebView Multi-Profile isolation & per-container `mihomo` port binding<br>WebView 多容器环境隔离与 `mihomo` 多端口节点绑定 | Planned |
| **`v2.0.0` (GA)** | **Ecosystem & Core** | Lightweight Userscript engine, Room DB migration & WebDAV/Gist sync<br>轻量化油猴脚本引擎、Room 数据库重构与云端配置同步 | Planned |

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
- [ ] **WebRTC IP Leak Prevention | WebRTC 防真实 IP 泄露**
  - Inject a `document-start` script via `WebViewCompat.addDocumentStartJavaScript` to restrict or rewrite `RTCPeerConnection` ICE candidates when enabled.
    提供隐私开关，通过 `WebViewCompat.addDocumentStartJavaScript` 注入脚本拦截或重写 `RTCPeerConnection`，防止 STUN/UDP 探测泄露真实 IP。
- [ ] **External VPN Coexistence & Core Recovery | 外部 VPN 冲突兼容与自愈优化**
  - Detect port/interface conflicts when an external system VPN is active while backgrounded, and smoothly re-verify/rebind `127.0.0.1:17890` on `ON_RESUME`.
    优化后台期间外部系统 VPN 介入导致的网络状态变化检测，切回前台时更平滑地校验并重连本地内核端口。

### 🚩 Milestone 2: `v2.0.0-beta.1` — Multi-Container Isolation (多维环境与端口隔离)

Break the single-session limitation by isolating browser storage and proxy exit nodes across workspaces/containers.
打破所有标签页共用同一存储上下文与单一代理出口的限制，实现真正的环境隔离。

- [ ] **WebView Multi-Profile Workspaces | 多容器数据隔离（Multi-Profile）**
  - Leverage `androidx.webkit` `Profile` APIs to isolate Cookies, LocalStorage, and HTTP caches across custom containers (e.g., *Default*, *Work*, *Media*, *Alt Account*).
    基于 `androidx.webkit` 的 `Profile` 机制创建独立容器，隔离不同工作区的 Cookie、LocalStorage 与缓存，支持多账号同时登录互不串号。
- [ ] **Per-Container `mihomo` Multi-Port Binding | 分容器独立端口与节点绑定**
  - Dynamically inject multiple `listeners` ports into the runtime `mihomo` config (e.g., `17891` → HK, `17892` → JP) and bind each WebView container to its own local proxy port.
    在运行时 `mihomo` 配置中动态生成多个 `listeners` 端口，使不同容器或标签页直接绑定不同地区出口节点，无需全局反复切换。
- [ ] **Tab Grouping & Background Tab Freezing | 标签页分组与后台自动冻结**
  - Group tabs by container/workspace in the tab switcher.
    在标签切换器中按容器/工作区对标签页进行视觉分组。
  - Serialize state & thumbnail for inactive background tabs after a configurable timeout, destroying the underlying `WebView` instance to cut RAM usage and restoring on focus.
    引入后台标签自动休眠机制，超时后释放闲置 WebView 实例仅保留状态与截图，切回时秒级恢复以降低内存占用。

### 🚩 Milestone 3: `v2.0.0` (GA) — Extensibility & Architecture Modernization (脚本生态与架构升级)

Upgrade the persistence layer and introduce a lightweight extension ecosystem for power users.
重构本地存储架构，并为进阶用户引入轻量化扩展与跨设备同步能力。

- [ ] **Lightweight Userscript Engine | 轻量化油猴脚本（`.user.js`）支持**
  - Parse standard metadata headers (`@name`, `@match`, `@include`, `@run-at`) and inject scripts via `addDocumentStartJavaScript`.
    支持解析标准油猴脚本头部元数据，并通过 `addDocumentStartJavaScript` 按域名规则注入执行。
  - Provide a secure JS bridge for `GM_xmlhttpRequest` routed through ClashBrowser's internal proxy client.
    提供安全桥接层，使脚本内的 `GM_xmlhttpRequest` 跨域请求同样走内置代理网络栈。
- [ ] **Filter List Subscription | 标准去广告规则订阅**
  - Support importing and periodically updating lightweight ad/tracker filter lists (e.g., EasyList / AdGuard DNS filter subsets) in `shouldInterceptRequest`.
    在现有 Host 黑名单基础上，支持订阅轻量级去广告/反追踪规则列表并在请求拦截层高效匹配。
- [ ] **Storage Layer Migration (Room + DataStore) | 存储层重构**
  - Migrate bookmarks, browsing history, download records, and container metadata from `SharedPreferences`/flat files to **Room Database** and **Proto DataStore**.
    将书签、历史记录、下载任务与容器元数据从 `SharedPreferences` 迁移至 Room 数据库与 Proto DataStore，提升冷启动与检索性能。
- [ ] **Encrypted Cloud Backup & Sync | 端到端加密配置同步**
  - Support encrypted backup and sync of bookmarks, subscriptions, custom routing rules, and userscripts via **WebDAV** or private **GitHub Gist**.
    支持通过 WebDAV 或私有 GitHub Gist 对书签、订阅链接、分流规则及脚本进行端到端加密备份与跨设备同步。

---

## Contributing & Feedback | 参与贡献

Have ideas or want to claim a task for 2.0? Open an issue tagged with `enhancement` or `v2.0`!
如果你对 2.0 有新的想法或想认领某个模块，欢迎提交带有 `enhancement` 或 `v2.0` 标签的 Issue 进行讨论！
