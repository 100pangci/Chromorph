# Phase 7 历史基线：EngineHost 与官方 Chrome 宿主嫁接

本文记录完整 Chromium EngineHost 的 M1–M9 验收路径，属于 **Phase 7 历史基线**。当前生产扩展运行时采用独立 GN 构建目标并已推进到 Phase 8.6：G3–G8 真机通过，Phase 8.2–8.6 补齐 RemotePage 交互、隔离内容脚本、扩展自有标签、大脚本分块、本地 CRX3 安装/更新与权限确认；运行时、Loader 与宿主错配边界见[Phase 8 架构与复现](phase8-extension-runtime.md)，安装见[安装指南](../INSTALLATION.md)。

**状态（Phase 7 当时）**：架构方向已确定；参考运行时侧已在真机跑到 Running 级验收。Phase 6 已实现官方 Chrome 侧的能力框架、带鉴权的生产 IPC 传输、宿主挂载流水线与独立引擎宿主 App（`org.cem.enginehost`）；M1–M9 已在官方 Chrome 158 真机闭环：Binder 握手与真实 Chromium 浏览器进程/扩展系统、扩展管理与持久恢复、storage/action/event/DNR 求值、六项宿主能力、官方 Chrome tabs 事件进入 MV3 SW、进程内 CDP、官方 Chrome 流量上的真实 DNR block/allow/redirect、页面 ↔ SW 双向消息。详细证据与限制见 `docs/STATUS.md` §12.4–§12.12。**Phase 8 起生产栈已切换为 `org.chromorph.extension_runtime`，本文的 EngineHost 形态不再是当前生产制品；文中“未实现/未覆盖”条目均已在下文注明后续状态。**
**证据基线**：Chromium `159.0.8154.58` @ `dddaafb376caed960222ec039fe068737c3bb2db`（本仓库 `upstream/chromium/src`）。
**相关文档**：`docs/ENGINE_CAPABILITY_MATRIX.md`（逐能力分类与源码行号）、`docs/COMPATIBILITY.md`（当前兼容范围）、`docs/NATIVE_FEASIBILITY.md`（为什么独立 .so 路线被否决）、`docs/STATUS.md`（实测记录）。

本文只规定边界与分工，不把设计写成已实现。每一节的“状态”都按实际到达的等级标注。

---

## 1. 两个运行时

| 运行时 | 是什么 | 当前状态 |
|---|---|---|
| 扩展运行时 | 从本仓库 pin 住的 Chromium 159 源码 + Thorium `android-extensions-support` 最小补丁栈构建的浏览器。当前真机验收使用的是参考 APK `org.cem.reference`（`chrome_public_apk` 目标），它把上游扩展系统（`//extensions/browser`、`//chrome/browser/extensions`、API 层、WebUI）编译进同一个应用进程。`libcem_engine.so` 是同源码树的另一构建目标，**没有参与参考 APK 的验收**。 | APK 已构建（sha256 `414e30f4…c3ad`）；Seeded/Registered/Running 三级已在真机达到（2026-12-09） |
| 官方 Chrome 宿主 | `com.android.chrome`，负责浏览、账户、同步、Google 更新与 Play 签名包完整性。扩展系统未编译，`libchrome.so` 动态导出 0 个 C++ mangled 符号。 | 能力框架与 IPC 客户端已构建；JNI 状态读取已实测（158）；扩展能力仍为 host-lacks，依赖引擎宿主嵌入真实运行时 |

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

**状态（M8，2026-12-11）**：已在官方 Chrome 上实现并真机验收。
`DnrFetchExecutor` 通过进程内 CDP 附加页面 target、对 loopback 请求启用
`Fetch`，每个暂停请求交给 `engine.dnr.evaluate`（上游 `CompositeMatcher`），
再施加 `failRequest(BlockedByClient)` / `continueRequest` /
`continueRequest(url)`；block/allow/redirect/no-match 四向均通过。当前
`Fetch.enable` 的 pattern 限定 `http://127.0.0.1:*/*`，规则决策仍是引擎的
真实结果。用 VPN、全局代理或单独 DNS 过滤冒充 DNR 属于禁止做法，本设计不使用。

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
| 官方 Chrome 接入 | 引擎/嫁接层在官方 Chrome 进程内提供扩展能力 | Phase 7 时为**未实现**（EngineHost 形态）；Phase 8 已通过独立运行时 `org.chromorph.extension_runtime` + 鉴权 IPC 接入官方 Chrome，见[Phase 8 架构](phase8-extension-runtime.md) |

引擎 C ABI 自己的 `cem_engine_state` 阶梯（`library_loaded → … → extension_registered → extension_running`）与验收等级是两套观测：前者由 `libcem_engine.so` 导出函数推进，后者由浏览器的 registry/页面/存储实证。`extension_running` 尚未由 C ABI 观测过；不得因为参考运行时的 Running 验收就声称引擎阶梯已到该级。

## 7. IPC：已实现的传输与鉴权

传输实现位于 `loader/lsposed/src/main/java/org/cem/loader/ipc/`，服务端宿主位于
`engine/host/`。设计约束与实现一一对应：

- **版本化信封**：20 字节头（magic `CEMI`、协议版本、帧类型、请求 id、长度），
  JSON 载荷上限 256 KiB；未知类型、超长帧、截断帧一律关闭连接。
- **能力协商**：HELLO 携带完整宿主身份、所需能力与 resume token；HELLO_ACK 返回
  引擎 build id、session/generation、resume token 与能力状态表。缺席的能力是
  `UNSUPPORTED`，不由版本号推断。
- **数据面**：只传 JSON 可编码的数据与逻辑 id；没有 C++ 指针、Mojo 或文件描述符。
- **失败关闭**：协议版本、引擎 build id、宿主身份结构不完整、鉴权失败、传输死亡
  均拒绝会话；订阅默认拒绝（`SubscriptionPolicy` 为 null 即 deny）。
- **Binder 传输**：三个普通 transaction（REGISTER / SEND / UNREGISTER）加客户端
  回调 `DELIVER`，不使用 AIDL；服务端每笔 transaction 都重新校验调用 UID。
  客户端的 `Intent` 由 pin 中的 action 加显式包名构造，因此引擎宿主的 service
  必须声明匹配的 `intent-filter`——否则系统在解析期就报 `not found`，
  `bindService` 返回 false，根本到不了鉴权层。intent-filter 只解决解析，不授予
  任何权限；真正的门禁仍是每事务 ACL。
- **鉴权**：服务不在 manifest 上要求签名权限，因为注入的模块运行在浏览器 UID
  （`com.android.chrome`）下，无权持有授予 `org.cem.loader` 的权限。实际门禁是
  每事务的 UID → 包名 → 证书 SHA-256 检查，白名单由构建参数
  `--allow-host PACKAGE=SHA256` 写入宿主 APK 的
  `assets/engine-host/acl.properties`；无 ACL 时拒绝一切调用者。
- **请求生命周期**：请求/响应关联、超时、CANCEL、入站/出站背压、每连接速率上限、
  取消令牌；传输死亡或客户端 Binder 死亡会让同连接上的挂起请求明确失败。
- **出站线程**：每连接一个 writer 线程执行 `transport.send`，业务线程只把帧
  入队；**任何线程都不在持有 IPC 状态锁时发起同步 Binder 事务**。M9 的根因
  就是双方都在持锁状态下调用对方回调：宿主的投递回调需要同一把锁，两个同步
  事务互相等待，整条 IPC（消息、授权刷新、DNR warm-up、tab 事件）一起冻结。
  队列有上限（1024 帧），溢出计数并丢弃；`close()` 最多等 500 ms 刷出解释性
  帧后停止 writer，不因对端无响应而挂住关闭路径。
- **会话恢复**：resume token 仅在身份、协议与引擎 build 全部匹配时复用
  session/generation；否则新建会话。

`tests/reference-acceptance/` 里的 CDP 客户端仍是验收观测工具，不是生产 IPC。

## 7.1 引擎宿主的真实状态

`org.cem.enginehost` 的 `EngineRuntime` 是 IPC 与原生引擎之间的唯一接缝。
M2 起由 `org.cem.enginehost.NativeEngineRuntime` 实现（旧的
`AbsentEngineRuntime` 只作为负向测试保留）：

- 进程内调用 `ChromeBrowserInitializer.handleSynchronousStartup()` 启动真实
  的 Chromium 浏览器进程，等待 regular `Profile`，再经 jni_zero 把
  `Profile*` 交给 `engine_host_bridge.cc`；
- `engine.health`/`capabilities`/`runtime_state`/`extension.list`/`get`
  由真实 `ExtensionSystem`/`ExtensionRegistry` 应答，只有 registry 真正
  应答后才置 READY；
- M3 起 `engine.extension.install/uninstall/enable/disable/reload` 由真实
  `UnpackedInstaller`/`ExtensionRegistrar` 执行。install 的源目录写入
  profile 的 `cem-ipc-unpacked.txt`，进程重启并重新 READY 后由
  `restoreUnpacked()` 重载；`status.unpacked_restores_in_progress` 报告
  异步重载进度。uninstall 先删记录，再只删除
  `/cem/extension-staging/` 下的目录；
- 生产构建的调用方 ACL 只允许官方 Chrome。测试验收客户端只能通过
  `cem_enginehost_acceptance=true` 构建选择的 `acl-acceptance.properties`
  加入；该开关默认关闭，产品 args 模板不会设置它。

宿主 build id `cem-enginehost-native-159` 标识这个真实运行时；旧
`cem-enginehost-java-1` 只是传输壳，已被替换。M2 真机结果见
`artifacts/official-chrome-m2.json`；M3 真机验收等待测试 ACL 授权。

## 8. 安全不变量

- 不关闭 Chromium 的 CFI、沙箱、站点隔离或其它安全机制；
- 不伪造安装成功，不绕过用户授权，不跳过 CRX 安全检查；
- 不以 VPN/全局代理/单独 DNS 过滤冒充 DNR；
- 不读取或复制官方 Chrome 的账户凭据、Cookie 数据库、Google 登录令牌；
- 官方 Chrome 的包名、签名与更新能力不变；扩展运行时是独立包。

## 9. Phase 6 落地清单

### 9.1 已实现并进入构建

| 组件 | 位置 | 验证等级 |
|---|---|---|
| 能力状态机与证据账本 | `loader/.../capability/CapabilityRegistry.java`、`CapabilityStatus.java`、`CapabilityEvidence.java` | JVM 断言：未验证不得 AVAILABLE；后加入的 provider 不得抢占已验证能力 |
| 身份/会话/对象注册表 | `HostIdentity.java`、`HostSession.java`、`HostObjectRegistry.java` | JVM 断言：不完整身份不匹配；generation/sequence 拒绝；tab id 复用产生新逻辑 id；incognito 隔离 |
| provider 框架 | `CapabilityProvider.java`、`CapabilityResolver.java`、`ProviderSelector.java`、`CompatibilityReport.java` | JVM 断言：异常 provider 只降级自己；报告 JSON 逐行可读 |
| DEX 解析硬化 | `HostDex.java`、`HostInterfaceResolver.java`、`HostInterfaceManifest.java` | 合成 dex + 真实 Chrome 158：split_chrome 里 `isIncognito=133`、`isDestroyed=130`，base 中 `LJ/N;->ZJ(IJ)Z` |
| 帧协议与 IPC 会话 | `loader/.../ipc/` | JVM：握手/鉴权/build 不匹配/超时/CANCEL/背压/订阅默认拒绝/共享 resume store（108 断言） |
| Binder 传输与宿主鉴权 | `loader/.../ipc/binder/`、`engine/host/` | JVM：ACL 解析与拒绝路径（21 断言）；真机（2026-12-10）：Chrome UID 事务通过 ACL，HELLO/HELLO_ACK 完成，session `0ef2b195…` 为 ACTIVE |
| 宿主挂载流水线 | `loader/.../engine/HostAttachment.java`、`EngineBridge.java`、`EngineHostConfig.java` | 真机：`CEM starting host attachment` → 完整身份 → `CEM engine attachment complete`；`files/cem/compatibility.json` 含 session/build/protocol |
| 引擎宿主 App | `engine/host/`、`tools/build/build_engine_host.py` | APK 构建/签名通过（44.5 KiB），pin 与 ACL 生成；真机：`CEM engine host started; build=cem-enginehost-java-1` |

### 9.2 已修正的旧缺陷

- `HostFingerprint` 不再使用 `Build.SUPPORTED_ABIS[0]`；`ProcessAbi` 用
  `Process.is64Bit()` 选择匹配的 ABI 列表，32 位进程不会拿到 64 位 ABI。
- `HostInterfaceResolver.apkDigests()` 记录每个失败文件；`identityComplete()`
  因此为 false，不完整身份不能建立会话。
- `HostInterfaceManifest.matches()` 现在要求完整身份、双方 build id 非空且相等、
  全部 APK 摘要一致。
- `HostDex` 区分重载（精确 caller 签名）、跨方法冲突报 AMBIGUOUS，不再取首个匹配。
- `engine/BUILD.gn` 不再硬编码 `159.0.8154.58`/commit；`gn gen` 时由
  `engine/gen_identity.py` 从 `//chrome/VERSION` 与 `//build/util/LASTCHANGE`
  派生，缺失或格式错误直接失败。
- `cem_profile_create` 现在要求浏览器 UI 线程（`CEM_ERR_WRONG_THREAD`），并且只在
  该 profile 的 `ExtensionSystem::Get()` 与 `ExtensionRegistry::Get()` 都非空后
  才推进 `EXTENSION_SYSTEM_READY`；`ExtensionsBrowserClient::Get() != null`
  不再作为就绪证据。
- 真机发现：`EngineIpcService` 缺少 pin action 的 `intent-filter`，导致客户端
  `bindService` 返回 false（系统日志 `not found`）。已补 filter；鉴权不变。
- 真机发现：连接成功后的兼容报告把能力映射的 `toString()` 写进
  `engine_build_id` 且 `session=null`。现在写入握手得到的真实 `HostSession`
  （session id/generation 来自 HELLO_ACK，engine build id/protocol 来自 pin）。

### 9.3 Phase 7 未实现项（2026-12-18 更新状态）

- 扩展菜单 / popup / chrome://extensions UI：`extensions.menu` 在 Phase 7 官方 Chrome 上为 UNSUPPORTED；**Phase 8 G6 已补工具栏入口、扩展菜单、action 按钮/badge，G7 已补 action Popup 与 `chrome://extensions` 管理页标签内容区**，Phase 8.2 补 IME/无障碍/文本选择；
- DNR 执行范围仍限定 loopback；多扩展同时匹配时取首个动作，未实现 Chromium 的全局规则优先级合并——**仍是当前真实限制**；
- renderer 侧 content script 生命周期与 `chrome.scripting` 的完整宿主同步：Phase 8.3 已实现主文档、静态声明的隔离内容脚本、同扩展消息与受限框架树查询；**子框架注入、其他 `run_at`、MAIN world、动态注册、`chrome.scripting.executeScript` 与完整 API 仍未验收**；
- 第三方扩展验收、跨版本发现矩阵（M10–M12）：Phase 8.2–8.6 已对 Stylus 2.4.18 与 Dark Reader 4.9.135 完成部分兼容真机验收；**两者均非完整兼容**，其他原包与完整跨版本矩阵仍未完成；
- `cem_profile_create` 仍接收宿主 `BrowserContext*`：这是 Phase 7 完整 EngineHost 路径的历史限制；Phase 8 独立运行时使用自己的 BrowserContext/Profile，不再走该 C ABI 路径。当前运行时错配与身份边界见[Phase 8 架构](phase8-extension-runtime.md#运行时错配与身份边界)。
