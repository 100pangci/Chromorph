# 方案 B：扩展运行时与官方 Chrome 宿主嫁接

**状态**：架构方向已确定；参考运行时侧已在真机跑到 Running 级验收；官方 Chrome 侧的 IPC 与宿主嫁接尚未实现，未构建，未接入。
**证据基线**：Chromium `159.0.8154.58` @ `dddaafb376caed960222ec039fe068737c3bb2db`（本仓库 `upstream/chromium/src`）。
**相关文档**：`docs/ENGINE_CAPABILITY_MATRIX.md`（逐能力分类与源码行号）、`docs/NATIVE_FEASIBILITY.md`（为什么独立 .so 路线被否决）、`docs/STATUS.md`（实测记录）。

本文只规定边界与分工，不把设计写成已实现。每一节的“状态”都按实际到达的等级标注。

---

## 1. 两个运行时

| 运行时 | 是什么 | 当前状态 |
|---|---|---|
| 扩展运行时 | 从本仓库 pin 住的 Chromium 159 源码 + Thorium `android-extensions-support` 最小补丁栈构建的浏览器。当前真机验收使用的是参考 APK `org.cem.reference`（`chrome_public_apk` 目标），它把上游扩展系统（`//extensions/browser`、`//chrome/browser/extensions`、API 层、WebUI）编译进同一个应用进程。`libcem_engine.so` 是同源码树的另一构建目标，**没有参与参考 APK 的验收**。 | APK 已构建（sha256 `414e30f4…c3ad`）；Seeded/Registered/Running 三级已在真机达到（2026-12-09） |
| 官方 Chrome 宿主 | `com.android.chrome`，负责浏览、账户、同步、Google 更新与 Play 签名包完整性。扩展系统未编译，`libchrome.so` 动态导出 0 个 C++ mangled 符号。 | 仅 JNI 状态读取已实测；扩展能力为 host-lacks |

两者是**不同进程、不同二进制、不同 Profile**。任何“把官方 Chrome 的 Profile/Cookie/登录令牌交给扩展运行时”的做法都越过了项目红线；扩展运行时使用自己的包私有数据目录。

## 2. 跨运行时边界（硬规则）

禁止跨运行时传递或解引用：

- `BrowserContext*`、`Profile*`、`WebContents*`、`RenderProcessHost*`、`ExtensionRegistry*` 等任何 C++ 指针；
- `base::` 对象、`scoped_refptr`、Mojo 内部对象/消息管道、V8 对象；
- 官方 Chrome 的账户凭据、Cookie 数据库、Google 登录令牌。

只允许：

- 序列化的结构化数据（JSON 或等价的自描述编码）；
- 逻辑 ID（扩展 id、逻辑 tab/window id、规则集 id、请求 id）；
- 显式的能力接口与请求/响应（版本化信封、能力协商、错误码）；
- 观测通道（例如 CDP）——但观测通道不是生产 IPC，不能替代 IPC。

JNI 面（`J/N` mux、`ArtMethod` 函数指针、`BrowserContextHandle` 的 `()J` 访问器）只允许在**同一进程内、由 loader 作为宿主侧读取器**使用，见 `docs/NATIVE_GRAFT.md`；它不是跨运行时数据通道。

## 3. 能力分工

完整逐项分类、源码行号与运行时验证情况见 `docs/ENGINE_CAPABILITY_MATRIX.md`。摘要：

| 分类 | 含义 | 代表能力 |
|---|---|---|
| engine-only | 扩展运行时自己的 Chromium 代码完成，无官方 Chrome 参与 | `chrome.storage.local`、ExtensionRegistry、DNR 规则编译/索引/匹配、规则集生命周期、EventRouter/ProcessManager、action/菜单数据模型、通知 helper 链、WebUI 控制器与资源 |
| host-state-sync | 需要官方 Chrome 的实时状态作为输入 | tab/window id 与成员关系、`TabModel` 跟踪、`WebRequestPermissions` 所需的 tab_id/frame/PageAccess、Profile 身份 |
| host-action | 必须由宿主界面或宿主进程执行的动作 | 工具栏 action/角标/popup 呈现、右键菜单、系统通知、窗口 create/activate/close、`chrome://extensions` 的 `WebUIConfig` 注册、安装确认对话框 |
| host-network | 必须由持有套接字的网络栈执行 | DNR 动作施加（`WebRequestProxyingURLLoaderFactory` 代理链）、CWS 元数据抓取 |
| host-renderer | 需要宿主的渲染进程承载 | MV3 service worker 的执行与唤醒、content script 的 isolated world、popup/WebUI 页面渲染、CDP Fetch 的会话形态 |
| host-lacks | 官方 Chrome 默认完全没有的 seam | 以上全部扩展系统代码与钩子；`enable_extensions_core=false`，`WillCreateURLLoaderFactory` 中的扩展代理安装整段被编译掉 |

## 4. 官方 Chrome 侧可用的唯一网络执行 seam

官方 Chrome 不编译 `WebRequestAPI`，因此不存在上游 DNR 的代理安装点。内容层的 **CDP Fetch 域**与扩展 buildflag 无关，是现存唯一可安全用于“执行 DNR 决策”的钩子：

- `Fetch.enable` 在 DevTools Target（frame/page/ServiceWorker）attach 会话维度生效；
- `failRequest(BlockedByClient)` 可得到与 `net::ERR_BLOCKED_BY_CLIENT` 等价的阻断；
- `continueRequest`/`fulfillRequest` 可改 URL/方法/请求头/postData，或返回本地响应；
- 覆盖 frame 请求、主/子框架导航与下载。

约束（不可略过）：

- 每个 Target 必须单独 attach；未 attach 的目标完全不被拦截；
- Fetch 域不覆盖 WebSocket 帧，需联动 `Network.webSocketFrame*`；
- 改 URL 是浏览器进程内客户端重定向，不是 HTTP 302，跳转后的新请求要重新评估；
- 决策必须由引擎（规则 → 动作）完成，CDP 只是执行体，不能把匹配逻辑下沉到宿主。

**状态**：源码级可行性与约束已确认（证据行号在能力矩阵中）；官方 Chrome 侧未实现、未构建、未接入。用 VPN、全局代理或单独 DNS 过滤冒充 DNR 属于禁止做法，本设计不使用。

## 5. 事件与 tab/window 身份的传递

`chrome.tabs` / `chrome.windows` / `chrome.webNavigation` 的数值 id 来自宿主对象：

- tab id：`content::SessionTabHelper` 的 `SessionID::NewUnique()`；
- window id：`BrowserWindowInterface::GetSessionID()`；
- 成员关系：`WindowControllerList` + Android `kStandard TabModel`；
- scripting 还要求目标 `WebContents` 上有 `extensions::TabHelper` 等价的 `ScriptExecutor`。

因此官方 Chrome 侧必须由嫁接层把宿主 id 同步给引擎，引擎不得自行编造 id。反过来，MV3 service worker 与 content script 的执行必须发生在宿主的渲染进程中；引擎 .so 没有自己的渲染进程。

## 6. 生命周期与状态阶梯

| 阶梯 | 观测条件 | 当前 |
|---|---|---|
| Seeded | bootstrap 向已 resumed 的浏览器窗口追加 `--load-extension` 且无 `Extensions are disabled` | 参考运行时真机通过 |
| Registered | `chrome://extensions-internals/` 的 registry JSON 含夹具 id、ENABLED、MV3、storage 权限 | 参考运行时真机通过 |
| Running | content script 在 isolated world 执行、与 MV3 SW 完成 `sendMessage` echo、storage 往返、导航 nonce、SW target 存在；冷/热启动、禁用/启用、卸载均有独立检查 | 参考运行时真机通过（45/45 required checks + 1 informational） |
| 官方 Chrome 接入 | 引擎/嫁接层在官方 Chrome 进程内提供扩展能力 | **未实现** |

引擎 C ABI 自己的 `cem_engine_state` 阶梯（`library_loaded → … → extension_registered → extension_running`）与验收等级是两套观测：前者由 `libcem_engine.so` 导出函数推进，后者由浏览器的 registry/页面/存储实证。`extension_running` 尚未由 C ABI 观测过；不得因为参考运行时的 Running 验收就声称引擎阶梯已到该级。

## 7. IPC 设计约束（未实现）

生产 IPC 必须满足：

- **版本化信封**：协议版本、消息类型、请求 id、能力位图；
- **能力协商**：宿主缺少某能力时引擎返回明确的 `UNSUPPORTED`，不是静默降级；
- **数据面**：只传序列化数据与逻辑 id；禁止任何 C++ 指针/Mojo 句柄；
- **失败关闭**：版本不匹配、能力缺失、宿主对象生命周期不明时拒绝服务；
- **可审计**：每条请求/响应可记录、可回放（不含用户隐私数据）。

**当前没有生产 IPC 实现**。`tests/reference-acceptance/` 里的 CDP 客户端是验收观测工具；它不是引擎与官方 Chrome 之间的生产 IPC，也不能作为任务 C 的完成证据。

## 8. 安全不变量

- 不关闭 Chromium 的 CFI、沙箱、站点隔离或其它安全机制；
- 不伪造安装成功，不绕过用户授权，不跳过 CRX 安全检查；
- 不以 VPN/全局代理/单独 DNS 过滤冒充 DNR；
- 不读取或复制官方 Chrome 的账户凭据、Cookie 数据库、Google 登录令牌；
- 官方 Chrome 的包名、签名与更新能力不变；扩展运行时是独立包。
