# 引擎能力矩阵（Chromium M159）

**宿主协议和恢复**　[Chrome 159 真机及三版静态探针](../artifacts/official-chrome-phase97-host.json)显示，当前宿主帧可在提交后执行隔离脚本，无法据此提供解析器内的同步入口。普通 WebContents 对原包扩展地址产生不透明来源。Runtime 仍负责扩展 WebContents、权限与执行。已验证同一 Chrome 进程内连续五次 Runtime 重连。157 的具名帧接口缺失，158 仅静态发现。尚无真实跨版本升级结论。

**Phase 9.7 增量**　[同机真机记录](../artifacts/official-chrome-phase9-runtime-reuse.json)中，宿主普通 WebContents 无法提交两款原包的扩展来源。Runtime 的扩展渲染器与进程映射保留。宿主接口按当前安装集复核并随新进程重新发现。跨版本升级、宿主扩展绑定与原生首脚本前执行均未验收。

**证据基线**：Chromium `159.0.8154.58` @ `dddaafb376caed960222ec039fe068737c3bb2db`，本仓库 `upstream/chromium/src`。
**方法**：逐 API 族读上游源码，定位“数据/决策在哪、必须执行在哪、宿主缺什么”，再与真机参考运行时已有的运行时证据对齐。除“运行时验证”一列外，本文条目均为源码级结论；源码级结论**不等于**已在官方 Chrome 上验证。
**配套文档**：`docs/architecture/engine-host-graft.md`（Phase 7 边界规则）、`docs/architecture/phase8-extension-runtime.md`（Phase 8 当前架构与错配边界）、`docs/COMPATIBILITY.md`（当前兼容性）、`docs/NATIVE_FEASIBILITY.md`（路线判定）。

**当前状态总览（2026-12-18）**：生产形态已转为独立扩展运行时 `org.chromorph.extension_runtime` + 鉴权 IPC，真机基线为官方 Chrome `159.0.8154.107`（源码锁定 `159.0.8154.58`）。Phase 8 已补上工具栏入口/扩展菜单/action 按钮与 badge（G6）、action popup 与管理页标签内容区（G7）、签名 CRX3 安装（G8）、管理页 IME/无障碍/文本选择（8.2）、主文档隔离内容脚本与同扩展双向消息（8.3）、扩展自有标签与并发消息（8.4）、大脚本分块与只读标签/窗口子集（8.5）、本地文件选择/权限确认/手动更新（8.6）。原版 Stylus 2.4.18 与 Dark Reader 4.9.135 仅有部分兼容证据。

[Phase 9 生产双包实测](../artifacts/official-chrome-phase9-execution-lifecycle.json)覆盖单主文档 scripting、部分 AUTHOR CSS、BFCache 激活和 Renderer 重建。子帧、动态注册与 MAIN 的范围见[兼容性矩阵](COMPATIBILITY.md)。仍未验证原生先于首段脚本、任意多目标、跨扩展外部消息以及完整商店安装更新。

**Phase 7.0 历史真机补充（2026-12-11）**：官方 Chrome `158.0.8127.107` +
独立引擎 `org.cem.enginehost`（Chromium M159）完成了 M3–M9 验收：
storage / action / event.dispatch / DNR 求值在引擎侧真实运行（M4），
`host.browser_process`、`webcontents.*`、`tabs.model_*`、`profile.regular`
六项宿主能力活体 AVAILABLE（M5），官方 Chrome 的 tabs 事件进入 MV3 SW
（M6），进程内 CDP 可用（M7），DNR 决策经 CDP Fetch 在官方 Chrome 的
loopback 请求上真实 block/allow/redirect（M8），页面经 native-app
`MessageService` 通道与 SW 双向通信（M9）。证据见
`artifacts/official-chrome-m{3..9}*.json`。该段原文所称“菜单/popup/WebUI 与第三方扩展仍未验证”是 **Phase 7 当时**的状态；Phase 8 的后续结论见上方总览与 `docs/COMPATIBILITY.md`。

分类词表：

| 分类 | 含义 |
|---|---|
| `engine-only` | 扩展运行时自己的 Chromium 代码即可完成，不依赖官方 Chrome 的对象或钩子 |
| `host-state-sync` | 需要宿主提供实时状态（tab/window id、成员关系、权限上下文） |
| `host-action` | 必须由宿主进程或宿主 UI 执行的动作 |
| `host-network` | 必须由持有套接字的网络栈执行 |
| `host-renderer` | 需要宿主渲染进程承载（SW、content script、页面渲染、CDP 会话） |
| `host-lacks` | 官方 Chrome 默认不存在的 seam/代码 |

---

## 1. storage / messaging / action / menus / notifications / SW 生命周期

| 能力 | 分类 | 依据（`upstream/chromium/src/`） | 运行时验证 |
|---|---|---|---|
| `chrome.storage.local`（storage area + LevelDB 路径派生） | `engine-only` | `extensions/browser/api/storage/storage_frontend.cc:231-255`；`storage_frontend.cc:246-249`；`chrome/browser/extensions/chrome_extension_system.cc:124-125`；`components/value_store/value_store_factory_impl.cc:20-31`；路径 `<profile>/Local Extension Settings/<id>`（`extensions/common/constants.h:119-126`） | **已验证**：参考运行时夹具写入 `cem_run_id`、SW 启动时间戳并读回 |
| `chrome.runtime` messaging（sendMessage/onMessage/connect） | `host-renderer` | `extensions/browser/api/messaging/message_service.cc:1319-1370`；`message_service.h:66-115`；`extensions/browser/event_router.cc:1454-1583`；`service_worker_task_queue.cc:331-391` | **已验证**：content script 经 `sendMessage` callback 收到 SW echo（`channel/type/run/storage/echo/from`） |
| `chrome.action`（setBadge/Title、popup、onClicked） | 数据模型 `engine-only`；呈现与点击 `host-action` | `extensions/browser/extension_action.h:274-282`；`chrome/browser/extensions/api/extension_action/extension_action_api.cc:80-98,521-574`；`extension_action_dispatcher.cc:85-125`；Android 仅有 `chrome/browser/ui/android/extensions/extension_actions_bridge.cc:30-82`（无工具栏 action 面） | 数据模型与 `onClicked` 派发**已验证（M4）**；官方 Chrome 内的入口、action 按钮/badge 与点击已由 G6 真机验证（17/17），popup 渲染与触摸由 G7 验证（9/9）；工具栏固定/取消固定和拖拽顺序仍有未覆盖项 |
| `chrome.contextMenus`（create/update/remove/onClicked） | 数据模型 `engine-only`；菜单呈现与点击 `host-action` | `chrome/browser/extensions/menu_manager.h:290,323,329,371`；`menu_manager.cc:693-898`；`context_menus_api.cc:35-67` | 未验证；Phase 8.2 在 Stylus 交互中观察到 `contextMenus.create/remove` 缺失 |
| `chrome.notifications`（create/clear） | 权限判定与 helper 链 `engine-only`；物理展示 `host-action` | `chrome/browser/extensions/api/notifications/notifications_api.cc:534-570`；`extension_notification_display_helper*.cc`；`notification_display_service_impl.cc:219-252`；`notification_platform_bridge_android.cc:21,37` | 未验证 |
| MV3 service worker 生命周期（注册、唤醒、keepalive、idle stop） | `host-renderer` | `service_worker_task_queue.cc:331-438,645-649,1436-1440`；`extension_util.cc:285-317`；`service_worker_keepalive.cc:60-61`；`content/browser/service_worker/service_worker_version.cc:3452-3459` | **已验证**：SW target 存在、事件监听器可见、冷重启后 storage 保留 |
| 官方 Chrome 完全不含扩展系统 | `host-lacks` | `extensions/buildflags/buildflags.gni:48,73-74`（`enable_extensions_core=false`）；`chrome/browser/extensions/api/BUILD.gn:11`；`chrome/browser/extensions/chrome_extension_system.cc:124-125` | 真机 dex 已确认 |

## 2. declarativeNetRequest（DNR）

| 能力 | 分类 | 依据 | 运行时验证 |
|---|---|---|---|
| 规则编译/索引：`RulesetSource::IndexRules → FlatRulesetIndexer → CreateVerifiedMatcher → RulesetMatcher` | `engine-only` | `extensions/browser/api/declarative_net_request/ruleset_source.cc:101,186,192`；`flat_ruleset_indexer.h:24`；`components/url_pattern_index/BUILD.gn:5,21` | **已验证**：静态规则集被编译，block/allow/redirect 三条规则生效 |
| 规则集生命周期：`RulesMonitorService` / `RulesetManager`（静态/动态/会话规则） | `engine-only` | `rules_monitor_service.h:60,92,106,180`；`ruleset_manager.h:50` | **已验证**：reload 后规则集重新装载；disable 后 block 规则失效（对照） |
| 匹配/求值：`EvaluateRequestInternal → GetAction/GetModifyHeadersActions`，`RequestParams` 有独立构造器 | `engine-only` | `ruleset_manager.cc:492,507`；`ruleset_manager.h:93,101`；`ruleset_matcher.h:40,54,59`；`request_params.h:39-47` | **已验证**：block 命中、priority-2 allow 覆盖、priority-3 redirect 落点 |
| 匹配输入的宿主状态：`tab_id`/frame/`PageAccess`/`CanExtensionAccessURL` | `host-state-sync` | `ruleset_manager.cc:644-730`；`extensions/browser/api/web_request/permission_helper.h:22`；`web_request_permissions.cc` | 参考运行时内由同一进程提供；官方 Chrome 需嫁接层同步 |
| 动作施加：`WebRequestEventRouter` + `WebRequestProxyingURLLoaderFactory` 代理链 | `host-network`（扩展代理存在时） | `extension_web_request_event_router.cc:965,1039,1054-1098,1260-1316`；`web_request_proxying_url_loader_factory.cc:319,343`；`web_request_api.cc:781,836,906`；安装点 `chrome_content_browser_client.cc:6986-7004` | 参考运行时内生效（真实 `fetch` 被阻断/重定向）；官方 Chrome 侧请见下方 CDP Fetch 行，范围仅 loopback 且多扩展取首个动作 |
| WebSocket 握手的 DNR/webRequest 拦截 | `host-network` | `web_request_proxying_websocket.cc:104,139` | 未单独验证 |
| 官方 Chrome 的扩展代理 seam | `host-lacks` | `chrome_content_browser_client.cc:6986` 整段被 `ENABLE_EXTENSIONS_CORE` 编译掉；`buildflags.gni:48,52-53,73-74`；`engine/src/cem_engine.cc:444` fail-closed | 官方 Chrome 上无此 seam |
| 官方 Chrome 现存唯一可选网络执行 seam：CDP Fetch | 执行 `host-action`；会话形态 `host-renderer` | `content/browser/devtools/protocol/fetch_handler.cc:179,194,344,427,461,498`；`devtools_instrumentation.cc:2025`；`render_frame_host_impl.cc:13504,14957`；`navigation_url_loader_impl.cc:1305,2382`；`download_manager_impl.cc:407`；`Fetch.pdl:89,97,119`；`Network.pdl:60` | **已验证（M8）**：官方 Chrome 上 block/allow/redirect/no-match 四向生效，仅限 loopback pattern |
| DNR 编译/权限门控 | `engine-only` | `declarative_net_request/BUILD.gn:7`、`extensions/browser/BUILD.gn:17` 的 `assert(enable_extensions_core)`；`_permission_features.json:204-215`（stable、`extension_types=['extension']`、无平台限制）；`_api_features.json:167-188`（`privileged_extension`，`unpacked` 可满足） | 参考运行时内由补丁打开 |

**DNR 五问结论**：

1. 规则编译/匹配/生命周期/求值全部在扩展运行时的扩展代码内闭合，依赖仅 `base`/`flatbuffers`/`protobuf_lite`/`url`。
2. 引擎可独立算出“如果想拦截会发生什么”，但不能把动作施加到官方 Chrome 的请求上。
3. 动作施加必须发生在持有套接字的进程（扩展代理链）；主机权限与 tab_id 必须由宿主同步。
4. 官方 Chrome 上不存在扩展代理，唯一现存的执行 seam 是 CDP Fetch（每 Target 会话、WebSocket 需另挂 Network 域、改 URL 是客户端重定向）。
5. 用 VPN/全局代理/单独 DNS 过滤冒充 DNR 属于禁止做法；CDP Fetch 只能作为宿主执行体，规则→动作的决策仍必须在引擎侧完成。

## 3. tabs / windows / scripting / webNavigation / 事件分发

| 能力 | 分类 | 依据 | 运行时验证 |
|---|---|---|---|
| `chrome.tabs` 状态解析（get/query/getCurrent、可见性） | `host-state-sync` | `components/sessions/content/session_tab_helper.cc:23`；`chrome/browser/android/tab_features.cc:255-265,335-351`；`extension_tab_util.cc:346-347,620-723,661`；`tabs_api.cc:629-664` | 参考运行时事件路径已验证；官方 Chrome 经 Phase 8.2/8.5 的受控宿主快照支持 `tabs.get/query` 子集、活动状态/固定/索引/当前窗口/URL/标题和 `tabs.getCurrent`；`discarded`/`frozen`/`autoDiscardable` 在 Android 分支不应用，无法确认的查询 fail-closed |
| `chrome.tabs` create/update/activate/remove | `host-action` | `tabs_api.cc:869,1146-1156,1577,1622,2063,2145`；`open_tab_helper.cc:159-163,193-194`；`browser_extension_window_controller.cc:118` | **事件侧已验证**（见下）；Phase 8.4 仅支持 `tabs.create` 打开当前扩展自身的前台 `chrome-extension://` 页面，其余更新/激活/移除 API 未作为完整验收项 |
| `chrome.tabs` 事件（created/updated/removed/activated） | `host-state-sync`（跟踪）+ `engine-only`（分发） | `tabs_event_router.cc:242-252,254-272,311-366`；`tabs_event_router_platform_delegate_android.cc:33-44`（`kStandard TabModel`、同 Profile） | **已验证**：CDP 创建/激活/导航/关闭标签，SW 记录 created/activated/updated/removed，created 与 removed 的 numeric tab id 相同；事件桥 `windowId` 仍为 `-1`、`isWindowClosing` 为 `false`，`removeInfo` 字段不全 |
| `chrome.windows` 状态（get/getAll/update/getCurrent/getLastFocused） | `host-state-sync` | `browser_extension_window_controller.cc:114-126,150-152,216-264`；`window_controller_list.cc:35-48,75-87`；`browser_window_features.cc:835-836` | Phase 8.2 已支持 `windows.getCurrent`、`windows.getLastFocused` 在唯一可确认的普通窗口上返回任务 ID；其余 windows 查询/update 未验证 |
| `chrome.windows.create` | `host-action` | `windows_api.cc:601-624,713-717`（Android 仅 `TYPE_NORMAL`/`TYPE_POPUP`，异步回调） | 未验证 |
| `chrome.scripting` 目标准入（`IsValidTabId` + `ScriptExecutor`） | `host-state-sync` | `extensions/browser/scripting_utils.cc:346-360`；`chrome_extensions_browser_client.cc:873-886`；`tab_helper.cc:86,92` | 补丁 0010 委派到现有真实文档。上游权限复查与签名夹具的未知框架、冲突目标、旧文档拒绝通过 |
| `chrome.scripting` isolated world 执行 | `host-renderer` | `scripting_utils.cc:470-500`；`api/scripting/scripting_api.cc:76-84,268-329`；`extensions/common/mojom/frame.mojom:44-82,117-118` | 已验证主框架函数与文件、MAIN 无扩展端点、隔离世界中的 Promise 回传和消息。未覆盖全帧广播与用户激活 |
| `chrome.webNavigation` 事件数据 | 数据来源 `host-network`；成员关系 `host-state-sync` | `web_navigation_tab_observer.cc:64,92,183,272`；`web_navigation_api_helpers.cc:61-99,117-118`；`web_navigation_event_router.cc:58-110`（`TabModelListObserver`） | 未验证；Phase 8.3 仅实现 `webNavigation.getAllFrames` 的受限只读查询（单框架或已核实同进程子树），不含事件流 |
| 事件分发层 1：`EventRouter` + `ProcessManager`（keyed services） | `engine-only` | `core_browser_context_keyed_service_factories.cc:56,74`；`event_router.cc:1378-1452`；`events/event_dispatch_helper.cc:194-244,278-345` | **已验证**：SW lazy listener 接收事件 |
| 事件分发层 2：renderer listener 注册与 ProcessMap | `engine-only` | `event_router.cc:1454+`；`chrome_content_browser_client_extensions_part.cc:769,819`；`renderer_startup_helper.cc:321,411`；`process_manager.cc:183-204` | 参考运行时内可用 |
| tab/window id 渲染器同步（`SetTabId`/`UpdateBrowserWindowId`） | `host-renderer` | `tab_helper.cc:94-95,362-378`；`frame.mojom:94,127`；`extension_web_contents_observer.cc:84-88,433-441` | 未单独验证 |
| 官方 Chrome 的 tabs/windows/webNavigation/scripting seam | `host-lacks` | `extensions/buildflags/buildflags.gni:48`；`tab_features.cc:335-351`（`ENABLE_EXTENSIONS_CORE` 下才装配 helper）；`scripting_utils.cc:354-360`（无 `ScriptExecutor` 即 Invalid tab） | 官方 Chrome 无 EventRouter/TabHelper/ProcessMap |

**结构含义**：`chrome.tabs`/`windows`/`webNavigation` 只能看到 `WindowControllerList` 与 `TabModel` 中的 WebContents；`chrome.scripting` 要求目标 WebContents 带有扩展 `TabHelper`。官方 Chrome 不装配这些 helper，因此嫁接层必须重新同步宿主 id 与成员关系，而不是把上游 helper 直接塞进宿主。

## 4. Web Store / chrome://extensions / action popup / loader 主机状态

| 能力 | 分类 | 依据 | 运行时验证 |
|---|---|---|---|
| `chrome.webstorePrivate` 安装流（beginInstallWithManifest3/completeInstall） | `engine-only` | `extensions/browser/api/webstore_private/webstore_private_api.cc:94,545,596,645,702,1243,1275,1285`；`webstore_private/BUILD.gn` `assert(enable_extensions_core)` | 未验证（未做 CWS 安装）；Phase 8.6 的本地文件选择器走上游 `CrxInstaller`，不经过 CWS/webstorePrivate 后端 |
| CWS 委派可用性（webstorePrivate 仅 CWS host） | `engine-only` | `extensions/common/api/_api_features.json:1018`；`extensions/common/webstore_override.cc`；`chrome/common/scoped_chrome_extensions_client.cc`；`browser_process_impl.cc:441` | 未验证 |
| 安装确认/权限提示 UI | `host-action` | `extension_install_prompt_client.h`；`extensions_browser_client.h:720`；`chrome_extensions_browser_client.cc:1350-1356`；`extension_install_dialog_view_android.cc:39,218` | 参考运行时卸载确认与 Phase 8.6 生产版安装确认/权限提示、更新确认已在真机验证：宿主复用 Android 安装对话框权限容器，权限文案来自上游 `PermissionsParser`/`PermissionMessageProvider`；CWS 安装流程仍未验证 |
| `CWSInfoService` 元数据抓取 | `host-network` | `cws_info_service_factory.cc:24-57`；`extensions/browser/cws_info_service.cc:238` | 未验证 |
| `chrome://extensions` WebUI 控制器/资源/internals | `engine-only`（代码） | `extensions_ui.cc:94,568-569,573,598`；`webui/extensions/BUILD.gn:7`；`chrome_extension_system.cc:323` | **已验证**：参考运行时打开 `chrome://extensions-internals/` 读到真实 registry JSON；developerPrivate reload/enable/disable/remove 可用。Phase 8.1/8.4 已将真实上游管理页接入官方 Chrome 标签内容区并验证导航、交互、IME/无障碍与跨重启恢复 |
| `chrome://extensions` 的 `WebUIConfig` 注册 | `host-action`（graft 必需） | `chrome_web_ui_configs.cc:439`（唯一注册点，`ENABLE_EXTENSIONS_CORE` 下） | 参考运行时内已注册；官方 Chrome 未注册该 WebUIConfig，Phase 8.1 改由宿主真实标签 `NativePage` 内容区承载运行时页面 |
| 扩展 WebUI 页面渲染 | `host-renderer` | 同上，依赖 content::WebUI 与 blink 渲染器 | 参考运行时可用；Phase 8.1/8.2/8.4 在官方 Chrome 上完成真实上游页面渲染、输入/无障碍、扩展标签与并发消息验收 |
| 扩展 action 模型（ExtensionAction/Manager/ToolbarActionsModel） | `engine-only` | `extensions/browser/extension_action.cc`；`extension_action_manager.cc`；`chrome/browser/ui/extensions/BUILD.gn:8` | **已验证（G6/G7）**：真实 `ExtensionActionManager`/registry 驱动 action 按钮、badge、icon、点击与 popup；固定/取消固定、拖拽顺序仍有边界 |
| popup 内容渲染与触发 | `host-renderer` | `extension_action_popup_contents.cc`；`chrome/browser/ui/android/extensions/extensions_toolbar_android.cc`；`extension_action_delegate_android.cc` | **已验证（G7）**：manifest popup 由运行时真实 `WebContents` 渲染到宿主 Surface，触摸、auto-resize、`window.close` 与页面 storage 自证通过（9/9）；Phase 8.2 补 IME/无障碍；popup 内链接打开仍被显式拒绝 |
| Android 工具栏 action 入口装配链 | `host-action` | `ExtensionsToolbarCoordinator.java:66-71`；`ExtensionUi.java` / `ExtensionUiBackendImpl.java`；`ToolbarManager.java:2802-2804,2839-2860`（依赖仅 Desktop Android 的 `ChromeAndroidTask`） | 官方 release 被 R8/集成裁剪，原装配链仍是 host-lacks；Loader 通过 `toolbar_buttons` 特征匹配注入上游入口/菜单与 action 按钮（G6/G7），未启用被裁剪的宿主链 |
| loader 现有 host 状态读取：WebContents 存在性/isIncognito/isDestroyed/原生指针 | `host-state-sync` | `HostNativeProbe.java`；`cem_host_probe.cpp`（`J/N.ZJ` 的 VM 调用与 ArtMethod 指针交叉验证） | **已验证**（157/158 真机双极性）；159 使用按签名/形状探测与活体探测，解析失败 fail-closed |
| loader 现有 host 状态读取：Profile → `BrowserContext*` | `host-state-sync` | `ProfileResolver.java:101-214`（`BrowserContextHandle` 的 `()J` 访问器） | 已在官方 Chrome 158/159 的 dex 上实测解析 |
| loader 现有 host 状态读取：进程级 T1/T2/T3 生命周期 | `host-state-sync` | `BrowserProcessHook.java`；`HookTargets` | **已验证**（真机） |
| loader 现有 host 状态读取：tab 枚举、per-tab URL/id、关闭/导航事件 | `host-state-sync` | Phase 8 的 `HostTabBridge`、`HostPageBridge`、`HostWindowBridge` 按签名/特征匹配访问真实 `TabModel`/`Tab`；历史 `HostProbe` 仅探测类存在 | Phase 8.1–8.5 已实现只读标签/窗口查询、导航/文档身份和关闭事件；事件 `windowId=-1`、`isWindowClosing=false` 与部分 `removeInfo` 字段仍有限制 |
| 官方 `libchrome.so` 的 C++ 符号面 | `host-lacks` | `host_symbols.inc`；实测 0 个 C++ 动态导出 | 已实测 |
| 引擎 .so 装载进官方 Chrome 进程 | `host-action`（需 graft） | `NativeLoader.java:218-228`（adapter 路径为 null 即拒绝）；官方适配器恒 null | **已明确否决，不迁移**：官方 `libchrome.so` 不做 C++ 导出，生产采用独立扩展运行时 + 鉴权 IPC；保留为历史证据 |

## 5. 已实际运行的运行时验证（2026-12-09）

全部在参考运行时 `org.cem.reference`（`chrome_public_apk`，sha256 `414e30f4…c3ad`）上、经浏览器自身 DevTools socket 观测：

| 能力 | 证据 |
|---|---|
| ExtensionRegistry（真实 registry JSON） | fixture id `dmlidcpfmjaibafcindhmpnhlfocofmc`，`COMMAND_LINE`/`ENABLED`，MV3，`storage` 权限 |
| content script + isolated world | 两次不同 nonce 均 `stage=done`，marker 带 run id/扩展 id/storage 值/echo/nonce |
| `chrome.runtime.sendMessage` + SW echo | 直接探针与页面脚本均收到 `echo=sw-alive` |
| `chrome.storage.local` | `cem_run_id` 与 `cem_sw_starts[run]` 写入/读回 |
| MV3 SW target + event listeners | `/json/list` 中 SW target 存在；registry 中 listener 可见 |
| 冷/热启动、禁用/启用、卸载（原生确认对话框） | 全部有独立 required check |
| DNR 静态规则 block/allow/redirect + disable 对照 | 三条规则全部按预期；禁用后 blocked 请求成功 |
| `chrome.tabs` 生命周期事件 → MV3 SW | created/activated/updated/removed 均记录；created/removed tab id 相同 |

**参考运行时基线未验证（2026-12-09 历史记录）**：`chrome.action`/`contextMenus`/`notifications`/`windows.create`/`webNavigation`/`scripting.executeScript`/CWS 安装/官方 Chrome 上的扩展行为。该清单不是 2026-12-18 的当前状态；当前已完成与未完成项见顶部总览及 `docs/COMPATIBILITY.md`。

## 6. 对方案 B 的直接含义

1. 扩展运行时的数据面可用：storage、registry、DNR 编译/匹配、事件分发已在参考运行时真机验证。
2. 官方 Chrome 不提供任何扩展 C++ seam；唯一可用的网络执行 seam 是 CDP Fetch，且形态受限。
3. 因此必须做“引擎决策 + 宿主执行”的嫁接：引擎算 DNR action，宿主经 CDP Fetch/代理执行；SW 与 content script 由宿主渲染进程承载；action/menu/notification 由宿主 UI 承接；tab/window id 由宿主同步。
4. **历史结论已由 Phase 8 更新**：Phase 6–8 已实现生产 IPC（framed Binder + 每事务 UID/签名 ACL + 握手）和官方 Chrome 宿主嫁接层（独立运行时 `org.chromorph.extension_runtime`、工具栏/菜单/action、Popup、管理页标签内容区、主文档隔离内容脚本等）。参考验收的 CDP 通道仍只用于观测；当前生产运行的 DNR 执行仍限 loopback、多扩展取首个动作，且有运行时错配边界（见 `docs/architecture/phase8-extension-runtime.md`）。原文“尚未实现”是 Phase 5 当时的状态。
