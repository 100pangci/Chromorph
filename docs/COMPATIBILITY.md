# 扩展兼容性矩阵

本文只记录**实际发生并被验证**的兼容性事实。安装成功不等于兼容；进入 registry 不等于可运行；夹具通过不等于第三方扩展可用。

**基线**：参考运行时 `org.cem.reference`（Chromium `159.0.8154.58` 与 `android-extensions-support` 最小补丁栈），2026-12-09 真机验收。官方 Chrome M158 和完整 EngineHost 的嫁接验证单独记录在 §4–§5。

## Phase 8 独立原生核心

| 验证项 | 制品和环境 | 结果 |
|---|---|---|
| manifest、固定扩展 ID、storage 声明和显式 host 权限 | Chromium `159.0.8154.58` 原生核心，Android SDK 37／ARM64 shell 进程 | 真机通过 |
| 无效版本、非对象及缺失 manifest、超出当前 Chrome 版本、无效路径和缺失或损坏资源 | 同一原生核心制品 | 真机按预期拒绝 |
| unpacked 扩展安装路径、真实 `ExtensionRegistry` 注册与 `Preferences` 写入 | `ChromorphExtensionRuntime.apk`（G3，Service-only，Chromium `159.0.8154.58`，Android 16／SDK 37 ARM64） | 真机 14/14 通过；静态 15/15。累计 G4 APK 上同一路径复跑仍为 14/14 |
| MV3 Service Worker 执行、`storage.local` 持久化与 declarativeNetRequest 静态规则 | `ChromorphExtensionRuntime.apk`（G4，同一 Service-only 制品） | 真机 19/19 通过：worker 被 `ProcessManager` 跟踪，storage nonce 跨 force-stop 重启稳定，`g4_static_rules` 加载 2 条规则且重启后保持；静态 15/15。多扩展隔离与扩展 frame 的 `LocalFrameHost` 已按上游接线，`webstorePrivate` 整体在无身份/无安装后端时显式拒绝；前两项待 G5 多扩展／页面夹具 |
| 扩展上下文间消息、事件唤醒调度 | `ChromorphExtensionRuntime.apk`（G5，同一 Service-only 制品） | 真机通过：M9 官方 Chrome 页面经 Loader 的 `engine.runtime.message` 打开真实 `MessageService` native-app 通道，MV3 SW 收到 `runtime.onMessageExternal` 并回包（nonce/身份/hasTab=false）；M4 的 `event.dispatch`/`event.broadcast` 唤醒 SW 并写入 storage。取消、TTL 过期、容量淘汰与 `timeout_ms` 超时均在 UI 线程调用 `MessageService::CloseChannel` 释放真实通道。协议 1，`runtime.message` AVAILABLE |
| 动态 DNR | 新生产运行时 | 未验证；G5 仅验证静态规则集求值与真实 block/allow/redirect，G8 未涉及动态规则 |
| 官方 Chrome 兼容、扩展工具栏入口、原生 Popup、管理页和第三方 CRX | 新生产运行时与 Loader | 官方 Chrome 宿主兼容已通过 G5 M2–M9（102/102）与 M3b 禁用跨重启 5/5，生产 ACL 驱动拒绝 4/4；G6 工具栏入口与移植后的上游扩展菜单在官方 Chrome `toolbar_buttons` 内真实呈现，菜单行数与 engine registry 一致且全程无第二 Activity（Phase 8.1 最终制品真机 9/9，[证据](../artifacts/official-chrome-g6-extensions-ui.json)）；上游菜单没有行内启用开关，启用/禁用/重载/卸载仍由 `engine.extension.*` 管理接口验收（见 M3）。真实 action 按钮、图标与 badge 由移植的上游 action API 经 `engine.extension.action` 供给，点击闭环到 `action.onClicked`（真机 17/17，[证据](../artifacts/official-chrome-g6-action-badge.json)）；G7 的 manifest popup 由运行时真实 `WebContents` 渲染到宿主 Surface，触摸/auto-resize/`window.close` 与页面 storage 自证贯通（真机 9/9，[证据](../artifacts/phase8-extension-g7-popup.json)）；G7 工具栏 action 按宿主实测宽度动态内联，溢出 action 留在扩展菜单行并可执行真实 popup/`action.onClicked`，4 action 夹具下 URL 栏保持 345 px 且无宿主按钮重叠（[证据](../artifacts/phase8-extension-g7-toolbar-overflow.json)）；G8 经上游 `CrxInstaller` 安装签名 CRX3，MV3 SW 外部消息与 storage、typed 签名拒绝、重启恢复、卸载全部通过（真机 19/19，[证据](../artifacts/phase8-extension-g8-crx-install.json)）；安装确认 UI、CWS 后端与真实第三方扩展仍待 G9；`chrome://extensions` 管理页已在 G7 以真实上游页面承载，并在 2026-12-13 重构为同一活动标签内容区（透明 `FrameLayout` + `SurfaceView`，非 PopupWindow）后用生产制品真机复验 10/10（[证据](../artifacts/phase8-chrome-extensions-tabhost/README.md)）。Popup 内链接打开当前被显式拒绝 |

下方关于参考运行时及 M1–M9 的记录沿用各自验证时的制品。Phase 8 基础冒烟复用现有 MV3 夹具做解析输入。 [新运行时证据](../artifacts/phase8-extension-runtime-smoke.json) · [G3 构建清单](../artifacts/phase8-extension-apk-build.json) · [G3 静态证据](../artifacts/phase8-extension-apk-static.json) · [G3 真机证据](../artifacts/phase8-extension-apk-smoke.json) · [G4 构建清单](../artifacts/phase8-extension-g4-build.json) · [G4 静态证据](../artifacts/phase8-extension-g4-static.json) · [G4 真机证据](../artifacts/phase8-extension-g4-smoke.json) · [G5 构建清单](../artifacts/phase8-extension-g5-build.json) · [G5 静态证据](../artifacts/phase8-extension-g5-static.json) · [G5 生产构建](../artifacts/phase8-extension-g5-production-build.json) · [G5 生产静态](../artifacts/phase8-extension-g5-production-static.json) · [M2–M9 真机证据](../artifacts/official-chrome-m2.json) · [M3b 禁用跨重启](../artifacts/official-chrome-m3-disable-restore.json) · [生产 ACL 复验](../artifacts/official-chrome-acl-production.json) · [G6 验收](../artifacts/official-chrome-g6-extensions-ui.json) · [G6 action 验收](../artifacts/official-chrome-g6-action-badge.json) · [G7 popup 验收](../artifacts/phase8-extension-g7-popup.json) · [G7 popup 静态](../artifacts/phase8-extension-g7-popup-static.json) · [G8 构建清单](../artifacts/phase8-extension-g8-build.json) · [G8 静态证据](../artifacts/phase8-extension-g8-static.json) · [G8 真机证据](../artifacts/phase8-extension-g8-crx-install.json) · [G8 生产静态](../artifacts/phase8-extension-g8-production-static.json) · [G8 生产 M9](../artifacts/phase8-extension-g8-production-m9.json) · [架构与门禁](architecture/phase8-extension-runtime.md)

**Phase 8.1 宿主集成合同（2026-12-13，真机结论，官方 Chrome 158.0.8127.107）**：最终生产制品 sha256 `7a181a65…ae9d`、ELF Build ID `2166cdc096e3c30f`、非 debuggable、ACL 仅官方 Chrome。真机事实：① `chrome://extensions` 管理页经菜单“管理扩展程序”由宿主 `TabCreator` 打开，是真实标签 `NativePage` 内容区（透明 `FrameLayout` + 运行时 renderer 的 `TextureView`），无 Activity 根覆盖层或 `PopupWindow`；两个管理标签拥有独立运行时页面（Back 后两个不同 `page=` id），Back 销毁宿主代理并保留运行时页面。② 运行时报告真实 `NavigationEntry` 身份（`entry=2/8`）；loader 的 `NavigationMirror` 以条目身份而非 URL 对齐，pushState/replaceState/reload/历史遍历语义由单元合同测试覆盖。③ 官方 Chrome 158 的 `TabImpl` 体系**没有** 5 参 navigation-commit Java 方法，loader 记录 `entry identity disabled` 并 fail-closed，不以 URL 或首个候选替代；`NativePageSemantics` 对 reload/download/notifyHidingWithBack/destroy 同形状槽位报告 `refusing to choose`，管理标签刷新因此不可用；其余能力保持 `caps=19`。④ 工具栏只绘制 `extensions.pinned_extensions` 中的 action，安装完成按上游默认固定策略自动固定（`pinned=true`），badge 实时刷新与点击闭环真机 18/18。⑤ 宿主无障碍树只暴露页面容器与工具栏，运行时页面内部 DOM 不进入宿主 a11y；这是独立 renderer + 上游 UI 不模拟的必然边界，也是下一阶段 RemotePage 交互（IME/无障碍/文本选择）的起点。（Phase 8.2 已恢复内容库 `NavigationHandle.didStart/didFinish` 接缝、把宿主菜单 reload 路由到运行时页面，并以 `RemotePageBridge` 补齐 IME/选择/无障碍；③ 保留为 8.1 当时的能力状态。） [G7 导航](../artifacts/official-chrome-g7-navigation.json) · [G6 action](../artifacts/official-chrome-g6-action-badge.json) · [G6 菜单](../artifacts/official-chrome-g6-extensions-ui.json)

**Phase 8.2 RemotePage 交互边界（2026-12-14，构建/静态通过，真机待设备恢复）**：官方 Chrome 与独立运行时之间新增统一交互通道：管理页与 action popup 共用真实 `ImeAdapterImpl`/`ThreadedInputConnection` 的 IME、`SelectionPopupControllerImpl` 的平台文本选择、`WebContentsAccessibilityImpl` 的 AX 树与 `WebContentsImpl` 的编辑命令；宿主提供真实 `InputConnection`、`AccessibilityNodeProvider` 与 Surface 承载，不引入隐藏 `EditText`、逐字符 JS 注入、截图/OCR 或自绘语义。文档代次在提交回调内同步推进，写请求执行前校验代次；迟到的旧文档响应触发宿主完整失效，不会以旧镜像配新代次写页面。生产 APK sha256 `1f3e2a0c…2b35`（211,744,291 B）、静态 15/15、GN 闭包浏览器产品目标 0；验收 APK sha256 `75c0fbcb…14f3`（debuggable + 测试 ACL）。设备离线导致 G7 interaction/navigation 真机脚本未运行；兼容性结论仅限构建与静态证据。 [生产清单](../artifacts/phase8-extension-g82-build.json) · [静态证据](../artifacts/phase8-extension-g82-static.json) · [验收清单](../artifacts/phase8-extension-g82-acceptance-build.json)

**生产补丁栈与静态矩阵（2026-12-13，无真机）**：生产栈收敛为 `thorium-runtime`（3 个 Thorium 补丁）+ `chromorph-core`（4 个 Chromorph 补丁）。生产 APK 静态检查：`debuggable=false`、ACL 仅 `com.android.chrome`、唯一 exported 组件为 `ExtensionRuntimeService`、无 launcher Activity；GN 闭包 17,831 个目标，浏览器产品目标 0；ELF 为 AArch64、含 170 个 JNI 导出、无 `cem_engine_` 导出、无 EngineHost 负载；IPC 的签名校验、uid 0 拒绝、单签名者、协议版本与无裸指针检查通过；未知版本由 `GenericChromeAdapter` 降级。该矩阵是静态与构建证据，不替代真机。 [矩阵证据](../artifacts/compatibility-matrix.json) · [架构门禁](../artifacts/architecture-gates.json) · [来源清单](../provenance/upstream-provenance.json) · [重建证据](../artifacts/clean-reconstruction.json)

## 1. 状态词表

| 状态 | 判定 |
|---|---|
| 已获得源码 | 仓库中存在可构建的扩展源码或可从官方渠道获取的 CRX |
| 已安装 | 扩展文件到达设备安装路径；**不**代表被 Chromium 接受 |
| 已加载 | 扩展出现在浏览器 target/进程模型中 |
| 已初始化 | 扩展的 registry 条目、权限、事件监听器就绪 |
| 已运行 | content script/service worker 实际执行并产生可观测副作用 |
| 已功能验收 | 该扩展的核心用户功能按验收脚本通过 |

## 2. 内置夹具与运行时 PoC（非第三方）

| 对象 | 已安装 | 已加载 | 已初始化 | 已运行 | 已功能验收 | 证据 |
|---|---|---|---|---|---|---|
| acceptance fixture（MV3 + content script + SW messaging + storage） | ✅ | ✅ | ✅ registry ENABLED | ✅ isolated world、echo、storage 往返 | ✅ 45/45 required checks | `docs/STATUS.md` §8.2 |
| DNR fixture（静态规则 block/allow/redirect） | ✅ | ✅ | ✅ registry | ✅ 真实 fetch 被阻断/放行/重定向 | ✅ 含禁用对照 | `docs/STATUS.md` §8.3 |
| tabs fixture（tabs 事件 → MV3 SW） | ✅ | ✅ | ✅ registry | ✅ created/activated/updated/removed | ✅ id 匹配 | `docs/STATUS.md` §8.3 |

## 3. 第三方扩展（按任务书验收顺序）

| 顺序 | 扩展 | 已安装 | 已加载 | 已初始化 | 已运行 | 已功能验收 | 说明 |
|---|---|---|---|---|---|---|---|
| 1 | 简单 Content Script 扩展 | ❌ | ❌ | ❌ | ❌ | ❌ | 内置夹具覆盖了同类机制，但不等同第三方包 |
| 2 | 简单 Popup 扩展 | ❌ | ❌ | ❌ | ❌ | ❌ | 机制已在 G7 用内置 popup 夹具闭环（真实 WebContents 渲染到宿主 Surface，9/9），但第三方 popup 包尚未获取/安装/验收 |
| 3 | Stylus | ❌ | ❌ | ❌ | ❌ | ❌ | 未获取、未安装、未验收 |
| 4 | Tampermonkey / Violentmonkey | ❌ | ❌ | ❌ | ❌ | ❌ | 未获取、未安装、未验收 |
| 5 | AdGuard | ❌ | ❌ | ❌ | ❌ | ❌ | 未获取、未安装、未验收；DNR PoC 只证明机制，不证明该扩展 |
| 6 | uBlock Origin Lite | ❌ | ❌ | ❌ | ❌ | ❌ | 未获取、未安装、未验收；静态 DNR 机制已验证，扩展本身未验证 |
| 7 | Bitwarden | ❌ | ❌ | ❌ | ❌ | ❌ | 未获取、未安装、未验收 |

**结论**：截至 2026-12-09，**没有任何第三方扩展通过验收**。参考运行时的夹具与 PoC 证明的是上游 M159 扩展系统的子集能力，不是这些扩展的兼容性。任何“安装成功”“出现在列表里”的说法都不构成通过。

**G8 状态（2026-12-12）**：Phase 8 已通过上游 `CrxInstaller` 安装并运行一个由测试密钥签名的 CRX3 夹具（ID `pilcbpejlnadinodepofdhmccjochmam`），覆盖签名校验、ID 派生、MV3 SW 外部消息、`chrome.storage.local`、typed 签名拒绝、force-stop 重启恢复与卸载（真机 19/19）。它不是 Chrome Web Store 第三方扩展，上表七项仍全部未验收。 [G8 证据](../artifacts/phase8-extension-g8-crx-install.json)

**G7 popup 状态（2026-12-12）**：内置 `action-popup` 夹具已在官方 Chrome 内打开 manifest popup，页面由独立运行时的真实扩展 renderer 绘制到宿主提供的 Surface；两次触摸注入后页面自证 `clicks=2`，GROW 触发 auto-resize 且 `grows=1`，CLOSE 触发 `window.close()` 后宿主窗口关闭且 `closes=1`。这是机制验收，不是第三方 popup 扩展验收。 [G7 证据](../artifacts/phase8-extension-g7-popup.json)

**G7 工具栏溢出状态（2026-12-12）**：4 个 action 夹具下工具栏只内联 1 个真实 action 按钮，其余 3 个由扩展菜单行承载；菜单行执行有 popup 的 action 会打开同一个运行时 popup（锚定内联按钮或扩展入口），执行 observer action 会返回 `action.onClicked` 成功。容量按宿主视图实测宽度与 URL 最小保留宽度计算，不硬编码设备宽度或 action 数量。 [G7 溢出证据](../artifacts/phase8-extension-g7-toolbar-overflow.json)

## 4. 官方 Chrome

| 能力 | 状态 |
|---|---|
| 扩展系统编译 | ❌（`enable_extensions_core=false`） |
| 扩展 C++ 符号导出 | ❌（实测 0 个） |
| 引擎 `.so` 加载进官方 Chrome | ❌（已放弃；改为独立扩展运行时 + IPC） |
| 浏览器原生扩展 UI/registry | ❌ 宿主制品不含（158 实测全部缺失）；✅ 经 Loader 注入上游工具栏入口、扩展菜单与 action 按钮/badge，数据来自独立运行时 registry（G6 真机 12/12、action 17/17） |
| 能力框架（身份/状态/证据/报告） | ✅ 已实现并构建（JVM 108 断言） |
| `webcontents.is_incognito` / `is_destroyed` provider | ✅ 活体 WebContents 探针通过，真机 AVAILABLE（M5，2026-12-11）；DEX 常量在 158 上复核 |
| 生产 IPC 客户端（Binder + 帧协议） | ✅ 真机握手成功（2026-12-10/11，协议 1，16 项引擎能力） |
| 独立引擎宿主传输 | ✅ 真机 bind/HELLO/HELLO_ACK 全链路；真实 `NativeEngineRuntime` 启动 Chromium 浏览器进程，扩展系统 READY |
| 方案 B 宿主嫁接（扩展能力） | **✅ M3–M9 真机闭环（2026-12-11，官方 Chrome 158）**：管理、storage/action/event/DNR、tabs 事件、CDP、DNR 执行、页面↔SW 消息；范围与限制见 §5 |

## 5. 官方 Chrome 嫁接验收（2026-12-11，M3–M9）

以下每一项都由官方 Chrome `158.0.8127.107` 真机验收，决策与状态来自独立
引擎 `org.cem.enginehost` 中的真实 Chromium 159 扩展栈；loader 只做宿主侧
嫁接，没有 JS API 模拟器。Phase 8 G5 起生产宿主已切换到
`org.chromorph.extension_runtime`，本节 Phase 7 记录保持历史基线；G8 行使用
新运行时。

| 能力 | 官方 Chrome 上的状态 | 证据 |
|---|---|---|
| 扩展管理（install/uninstall/enable/disable/reload） | ✅ 真实 `UnpackedInstaller`/`ExtensionRegistrar`，重启后恢复 | `artifacts/official-chrome-m3.json` |
| 生产 ACL 恢复 | ✅ 仅官方 Chrome；测试驱动被拒 | `artifacts/official-chrome-acl-production.json` |
| storage（get/set/keys/remove） | ✅ | `artifacts/official-chrome-m4.json` |
| action / event.dispatch / dnr.evaluate | ✅ 真实 `ExtensionAction`、`EventRouter`、`CompositeMatcher` | `artifacts/official-chrome-m4-capabilities.json` |
| 六项宿主能力 | ✅ AVAILABLE（`host.browser_process`、`webcontents.*`、`tabs.model_*`、`profile.regular`） | `artifacts/official-chrome-m5-host-capabilities.json` |
| tabs 事件 → MV3 SW | ✅ created/activated/updated/removed、resync、无痕 withheld | `artifacts/official-chrome-m6-tabs.json` |
| CDP Provider | ✅ `Browser.getVersion`、`Target.getTargets` | `artifacts/official-chrome-m7-cdp.json` |
| DNR 执行（block/allow/redirect/no-match） | ✅ 经 CDP Fetch，错误页 `ERR_BLOCKED_BY_CLIENT` | `artifacts/official-chrome-m8-dnr.json` |
| 页面 ↔ SW 双向消息 | ✅ `runtime.onMessageExternal`，13–116 ms | `artifacts/official-chrome-m9-page-bridge.json` |
| 扩展菜单 / popup / chrome://extensions UI | Phase 7 时 ❌（`extensions.menu` UNSUPPORTED）；Phase 8 G6 已补工具栏入口、扩展菜单与 action 按钮/badge（菜单 12/12、action 17/17）；G7 已补 action popup 真实渲染、触摸、auto-resize 与 `window.close`（9/9），以及工具栏 action 动态内联与菜单溢出执行；`chrome://extensions` 管理页已由真实上游页面承载，2026-12-13 改为标签内容区承载并真机复验 10/10 | `artifacts/official-chrome-g6-extensions-ui.json` · `artifacts/official-chrome-g6-action-badge.json` · `artifacts/phase8-extension-g7-popup.json` · `artifacts/phase8-extension-g7-toolbar-overflow.json` · `artifacts/phase8-chrome-extensions-tabhost/README.md` |
| 签名 CRX3 安装与运行（Phase 8 G8） | ✅ 上游 `CrxInstaller` 安装、真实 SW 外部消息/storage、typed 签名拒绝、重启恢复、卸载；夹具密钥非 CWS | `artifacts/phase8-extension-g8-crx-install.json` |
| 第三方扩展 | ❌ 未验收 | — |

**限制**：`windowId` 恒 `-1`；`isWindowClosing` 恒 `false`；页面桥只在新
文档注入（已打开页面需 reload）；DNR 执行范围目前为 loopback URL；多扩展
同时匹配时取首个动作；无痕 withheld 的自动化验收需人工打开无痕标签。G8 的
CRX 安装由鉴权 IPC 触发上游 settings-page silent 路径，安装确认 UI 尚未移植；
夹具密钥签名的 CRX 不是 CWS 包。
