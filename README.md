# Chromorph

**在官方 Chrome for Android 上嫁接 Chromium 扩展系统。**

Chromorph 是一个 LSPosed 模块加一套构建工具。它不重新实现扩展框架，而是把上游 Chromium、Thorium 的扩展组件接进宿主进程。上游扩展源码保持完整，本仓库只维护嫁接层。

> **状态：研究原型，Phase 7 M1–M9 与 Phase 8 G3–G8 / Phase 8.1 已在真机闭环。** 官方 Chrome 本身不含扩展系统；Phase 8 的独立扩展运行时 `org.chromorph.extension_runtime`（Chromium 159 扩展栈）提供真实运行时，LSPosed 模块把官方 Chrome 的标签、网络、页面以及扩展工具栏入口、菜单与 action 按钮接进去。已经真机验证：扩展管理、storage/action/event/DNR、宿主能力、tabs 事件、进程内 CDP、官方 Chrome 流量的 DNR block/allow/redirect、页面 ↔ MV3 service worker 双向消息、Chrome 工具栏内的扩展入口、上游扩展菜单与真实 action badge/icon/click、按 `extensions.pinned_extensions` 自动固定与按 pref 顺序绘制，以及签名 CRX3 安装、运行与重启恢复。G7 的 action Popup 与 `chrome://extensions` 已在 Chrome 标签内容区域承载真实上游页面；Phase 8.1 统一了宿主上下文、标签/文档身份与导航条目身份合同，并在官方 158 上对无法可靠发现的 commit 身份与同形状 NativePage 槽位保持 fail-closed。**仍是研究原型**：安装确认 UI 与真实第三方扩展未验收；Phase 8.2 已建立统一的 RemotePage 交互边界（真实 `ImeAdapterImpl`/`ThreadedInputConnection`、`SelectionPopupControllerImpl` 文本选择、`WebContentsAccessibilityImpl` 无障碍树、文档代次双端校验，生产与验收 APK 均构建及静态通过），但该边界的真机验收因设备离线尚未执行。详见 [`docs/STATUS.md`](docs/STATUS.md)。

## 这个项目证明了什么

| 结论 | 证据 |
|---|---|
| 官方 Chrome 手机版**不含**扩展系统 | GN 闭包 183 个目标中 175 个 `engine_only`；可复用的只有 URL-override shim，扩展 API 与 `ExtensionRegistry` 均不存在，0 个扩展 JNI 入口 |
| `libchrome.so` 提供 **0 个** C++ 导出 | 动态符号表实测，因此"dlopen 宿主"方案被数据否决 |
| 经 JNI 面**可以**从原生代码拿到真实宿主对象 | `WebContentsImpl.isIncognito` 普通页 `false`、无痕页 `true`，VM 调用与直接指针调用一致 |
| switch 号**必须运行时解析，不能写死** | 官方 158：`isIncognito=ZJ#133`、`isDestroyed=ZJ#130`；ChromePublic 159 已无 `isIncognito`、`isDestroyed=ZJ#128`；Titanium 158 `isDestroyed=ZJ#132`。`HostDex` 从安装包字节码读出，测试按构建断言 |
| 同版本号**不等于**同一二进制 | 官方 158 与 Titanium 158 版本相同，签名、build-id、J/N 表均不同；三者 C++ 动态导出都是 0 |
| 官方 Chrome 的流量可以服从引擎的真实 DNR 决策 | M8 真机：`CompositeMatcher` 决策经 CDP Fetch 施加，block 页面出现 `ERR_BLOCKED_BY_CLIENT`，allow/redirect/no-match 各按规则落地 |
| 官方 Chrome 的页面可以与引擎的真实 MV3 service worker 双向消息 | M9 真机：`runtime.onMessageExternal` 端到端 13–116 ms；SW 自己的 storage 记录同一 nonce 与 `hasTab=false` |
| 官方 Chrome 内可以呈现上游扩展工具栏入口、菜单与 action 按钮 | G6 真机 9/9 菜单 + 18/18 action：`toolbar_buttons` 特征匹配注入、移植后的上游菜单行数与真实 registry 一致且无第二 Activity、只绘制 `extensions.pinned_extensions` 中的 action 并按 pref 顺序排列、真实 icon/badge 点击闭环到 `action.onClicked` |
| 宿主导航与文档身份合同可以 fail-closed 地工作 | Phase 8.1 真机 11/11：管理页经宿主 `TabCreator` 成为真实标签 `NativePage`、两个管理标签独立运行时页面、运行时报告 `NavigationEntry` 身份；官方 158 无 navigation-commit Java 面时明确 `entry identity disabled`，同形状 NativePage 槽位 `refusing to choose`，不以 URL 或首个候选替代 |
| 签名 CRX3 可以安装、运行并跨进程重启恢复 | G8 真机 19/19：上游 `CrxInstaller` 校验签名与 ID、SW 外部消息/storage、typed 签名拒绝、prefs 重建 |
| 生产运行时可以从干净上游 + 声明补丁重建 | `artifacts/clean-reconstruction.json`：18 个 `chromorph-legacy` 补丁应用后 333 个文件 SHA-256 全部一致；生产栈只需 3 个 Thorium 补丁 + 4 个 Chromorph 补丁 |
| 生产 GN 闭包不含浏览器产品目标 | `tools/analysis/architecture_gates.py` 实测 17831 个目标中 0 个 `//chrome/android`、`//chrome/browser`、`//chrome/test`、`//content/shell`、`//headless` |

这些结论都有工具在测试里锁住，改坏会直接失败。

## 仓库结构

```
chromorph.py          统一 CLI（sync / patch / build / test）
upstream.lock         所有上游的 commit 固定、工具链要求、许可证策略
engine/               引擎 C ABI、导出契约、GN 构建图
loader/
  lsposed/            LSPosed 模块（Java，无 Gradle 依赖的构建路径）
  native/             原生 loader 与宿主探针（NDK）
patches/
  vendor/thorium/     从 Thorium 引入的补丁（sha256 固定）
  android-extensions/ 完整 Thorium 补丁栈（reference／engine build）
  chromorph/          Chromorph 自有补丁与生产补丁栈
provenance/           上游派生组件机器可读来源清单
licenses/             许可证正文与来源索引
docs/                 实测记录与可行性研究
tools/                sync / build / analysis 工具链
tests/                测试入口
.github/workflows/    watch / sync / runtime-build / compatibility-matrix / CI
```

`artifacts/` 下只有少量人工整理的结论文件（`*.json` / `*.md`）在仓库里；分析中间产物（APK、dex 反汇编、`libchrome.so`）、`builds/`（APK 与签名密钥）、`upstream/`（上游检出）都不入库，按需生成。

## 快速开始

需要 Python 3.11+，无第三方依赖。

```bash
# 1. 拉取锁定版本的上游（体积很大，Chromium 全量需要 Linux 主机）
python chromorph.py sync-upstream

# 2. 跑测试（不需要设备、不需要 Chromium）
python tests/run_tests.py

# 3. 构建生产扩展运行时 APK（Linux + 完整 Chromium checkout + Android SDK）
python tools/build/build_extension_apk.py --jobs 8

# 4. 构建绑定该运行时的 release LSPosed 模块
export ANDROID_SDK_ROOT=/path/to/android-sdk
export JAVA_HOME=/path/to/jdk-21
python tools/build/build_module.py --release \
  --engine-host-pin builds/engine/extension-apk-arm64/host.properties

# 5. 架构门禁与上游来源检查
python tools/analysis/architecture_gates.py --strict
python tools/sync/gen_provenance.py --check
```

工具链路径只从环境变量读取，不在仓库里写死。NDK 用于原生 loader。

## 文档

- [`docs/STATUS.md`](docs/STATUS.md) — 各阶段完成度、真机实测原始输出、明确的未完成项
- [`docs/NATIVE_FEASIBILITY.md`](docs/NATIVE_FEASIBILITY.md) — 原生接入可行性，路线 A/A2/B/C/D/E 对比
- [`docs/NATIVE_GRAFT.md`](docs/NATIVE_GRAFT.md) — 原生嫁接的规范性规则（允许的调用机制、禁止项）
- [`docs/ROUTE_COMPARISON.md`](docs/ROUTE_COMPARISON.md) — 各路线成本与取舍
- [`docs/HOST_MATRIX.md`](docs/HOST_MATRIX.md) — 宿主能力矩阵
- [`docs/ARTIFACTS.md`](docs/ARTIFACTS.md) — 预构建制品管理、版本等级规则、同版本二进制差实测、验收证据索引
- [`docs/ENGINE_CAPABILITY_MATRIX.md`](docs/ENGINE_CAPABILITY_MATRIX.md) — M159 逐能力源码分类与运行时验证状态
- [`docs/architecture/engine-host-graft.md`](docs/architecture/engine-host-graft.md) — 方案 B：扩展运行时与官方 Chrome 的边界与分工
- [`docs/COMPATIBILITY.md`](docs/COMPATIBILITY.md) — 扩展兼容性矩阵（第三方扩展全部未验收）

## 已知限制

- 扩展系统在官方手机 Chrome 中不存在；生产路线是独立扩展运行时 + 鉴权 IPC（Phase 8；Phase 7 的 EngineHost 方案 B 为历史基线），不是把引擎 `.so` 塞进 Chrome。官方 Chrome 不导出引擎所需的 C++ 符号，独立 .so 接入已被实测否决；
- 官方 Chrome 上已有扩展工具栏入口、扩展菜单与 action 按钮/badge（G6）；action Popup 与 `chrome://extensions` 由独立运行时渲染真实上游页面，像素与输入经 Surface/事件通道接入 Chrome 标签内容区域（G7，真机通过）；Back 键保持 Chrome 自身行为，不额外劫持。安装确认 UI 尚未移植，CRX 安装当前由鉴权 IPC 触发上游 settings-page silent 路径；
- 第三方扩展（uBlock Origin Lite、AdGuard、Stylus、Tampermonkey、Bitwarden 等）**全部未验收**；已通过的只有仓库内置夹具与机制级 PoC（含 G8 测试密钥签名的 CRX3，`docs/COMPATIBILITY.md`）；
- `windowId` 恒为 `-1`、`isWindowClosing` 恒为 `false`；页面桥只对新文档注入（已打开页面需 reload）；DNR 执行范围目前限定 loopback URL；多扩展同时匹配时取首个动作；
- 模块 APK 只有在构建前 staging 了引擎产物与清单时才会打包 `libcem_engine.so`（`tools/build/build_module.py --engine-dir` / `builds/engine/asset`）；默认不打包时不冒充已打包。生产扩展能力来自独立扩展运行时 `org.chromorph.extension_runtime` 的鉴权 IPC 会话（Phase 7 的 EngineHost 为历史基线）；
- Windows 上只能构建 LSPosed 模块与原生 loader；
- 按 GPL-3.0-or-later 分发，**不提供任何担保**。

## 参与贡献

- [`CONTRIBUTING.md`](CONTRIBUTING.md) — 贡献规则，尤其是嫁接层必须遵守的边界
- [`SECURITY.md`](SECURITY.md) — 安全问题的报告方式（请勿公开提 issue）
- [`CHANGELOG.md`](CHANGELOG.md) — 变更记录
- [`docs/NATIVE_GRAFT.md`](docs/NATIVE_GRAFT.md) — 原生嫁接的规范性规则，改动前必读

## 许可证

[GPL-3.0-or-later](LICENSE)。第三方归属见 [NOTICE](NOTICE) 与 [`licenses/SOURCES.json`](licenses/SOURCES.json)。

Chromium 是 Chromium Authors 的商标；Google Chrome、Android 是 Google LLC 的商标。本项目独立开发，与 Google 及 Chromium 项目无隶属关系，不重分发 Chrome 或 Chromium 二进制。
