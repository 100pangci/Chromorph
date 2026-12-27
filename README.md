# Chromorph

<a name="project-top"></a>

<p align="center"><img src=".github/readme-banner.svg" width="100%" alt="Android / Research — Extensions in mobile Chrome"></p>

<p align="center"><a href="https://github.com/100pangci/Chromorph/releases">GitHub Releases</a> &nbsp; · &nbsp; <a href="#guide-1">这个项目证明了什么</a> &nbsp; · &nbsp; <a href="#guide-3">快速开始</a> &nbsp; · &nbsp; <a href="#guide-5">已知限制</a></p>

**在官方 Chrome for Android 上嫁接 Chromium 扩展系统。**

Chromorph 由宿主模块（Loader）和独立扩展运行时（Runtime）组成。官方 Chrome 负责普通网页、标签、账户和同步。Runtime 复用 Chromium 扩展组件，负责扩展页面、权限和后台任务。管理页与弹窗在 Chrome 内呈现，目前仍由 Runtime 渲染。

> **研究原型。** 在 Android 17 真机的官方 Chrome 159.0.8154.107 上，生产版已通过扩展菜单直接安装原版 Stylus 2.4.18 和 Dark Reader 4.9.135。在 IANA 公网 HTTPS 页面用原版编辑器保存样式后，字间距和深色主题可独立切换。另用同密钥签名的测试包验证了手动更新、权限增加后的重新授权、停用、启用和移除。暂不支持商店一键安装和自动更新。[真机复验](artifacts/official-chrome-phase86.json) · [操作与兼容性](docs/COMPATIBILITY.md#phase-86-公网双扩展与本地安装)
>
> **Phase 9.7 进度。** [四款原包复测](artifacts/official-chrome-phase9-four-originals-reuse.json)记录了 Stylus、Dark Reader、Violentmonkey 和 uBlock Origin Lite 的部分功能。随后更换 Loader 的[宿主与恢复测试](artifacts/official-chrome-phase97-host.json)验证了同版 Chrome 中连续 5 次 Runtime 断连恢复。两组均使用开发证书，尚未验证 Chrome 原位升级。
>
> [安装指南](docs/INSTALLATION.md) · [项目状态](docs/STATUS.md) · [兼容性矩阵](docs/COMPATIBILITY.md) · [Phase 9 架构与验证边界](docs/architecture/phase9-compatibility.md)
>
> `0.9.0-alpha.1` 的[早期增量构建](artifacts/release-0.9.0-alpha.1.json)在恢复扩展时崩溃。修复后，同版本开发签名双包通过[保留数据覆盖复验](artifacts/official-chrome-phase86-in-place-upgrade.json)。请按 APK 摘要区分这两次构建。
>
> **发布入口（待发布）：** 目标版本 **`0.9.0-alpha.1`**。正式发布后将通过 [GitHub Releases](https://github.com/100pangci/Chromorph/releases) 提供带 `SHA256SUMS` 的发布包和发布说明；发布流程见 [docs/RELEASE.md](docs/RELEASE.md)，签名与校验见 [docs/SIGNING.md](docs/SIGNING.md)，安装步骤见 [docs/INSTALLATION.md](docs/INSTALLATION.md)。**当前尚未完成正式构建与发行静态配对校验，尚未创建 `v0.9.0-alpha.1` tag，也尚无 GitHub Releases 可下载包。** 目前请按安装指南自行构建。

<a name="guide-1"></a>

## 这个项目证明了什么

| 结论 | 证据 |
|---|---|
| 历史基线中的官方 Chrome 158 手机版未提供完整扩展系统 | GN 闭包 183 个目标中 175 个 `engine_only`；可复用的只有 URL-override shim，扩展 API 与 `ExtensionRegistry` 均不存在，0 个扩展 JNI 入口 |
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

<a name="guide-3"></a>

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

- [`docs/INSTALLATION.md`](docs/INSTALLATION.md) — 构建、配对、安装、验证、卸载与运行时错配排查
- [`docs/RELEASE.md`](docs/RELEASE.md) — 版本、GitHub Releases 发布与制品校验流程
- [`docs/SIGNING.md`](docs/SIGNING.md) — 签名、证书与发布校验说明
- [`docs/STATUS.md`](docs/STATUS.md) — 各阶段完成度、真机实测原始输出、明确的未完成项（含历史基线与当前状态区分）
- [`docs/NATIVE_FEASIBILITY.md`](docs/NATIVE_FEASIBILITY.md) — 原生接入可行性，路线 A/A2/B/C/D/E 对比（Phase 2–5 历史基线）
- [`docs/NATIVE_GRAFT.md`](docs/NATIVE_GRAFT.md) — 原生嫁接的规范性规则（允许的调用机制、禁止项）
- [`docs/ROUTE_COMPARISON.md`](docs/ROUTE_COMPARISON.md) — 各路线成本与取舍（Phase 2 历史研究）
- [`docs/HOST_MATRIX.md`](docs/HOST_MATRIX.md) — 宿主能力矩阵（含 158 历史实测与 159 当前基线说明）
- [`docs/ARTIFACTS.md`](docs/ARTIFACTS.md) — 预构建制品管理、版本等级规则、同版本二进制差实测、验收证据索引
- [`docs/ENGINE_CAPABILITY_MATRIX.md`](docs/ENGINE_CAPABILITY_MATRIX.md) — M159 逐能力源码分类与运行时验证状态
- [`docs/architecture/phase9-compatibility.md`](docs/architecture/phase9-compatibility.md) — 宿主版本差异、四款原包、脚本时序和断连恢复
- [`docs/architecture/phase8-extension-runtime.md`](docs/architecture/phase8-extension-runtime.md) — Phase 8 独立扩展运行时、门禁、错配边界与复现
- [`docs/architecture/engine-host-graft.md`](docs/architecture/engine-host-graft.md) — Phase 7 历史基线：EngineHost 与官方 Chrome 的边界与分工
- [`docs/COMPATIBILITY.md`](docs/COMPATIBILITY.md) — 扩展兼容性矩阵与原包复验步骤
- [`docs/LICENSE_COMPLIANCE.md`](docs/LICENSE_COMPLIANCE.md) — 许可证分发义务调研与发布前材料清单

<a name="guide-5"></a>

## 已知限制

- 扩展系统在官方手机 Chrome 中不存在；生产路线是独立扩展运行时 + 鉴权 IPC（Phase 8；Phase 7 的 EngineHost 方案 B 为历史基线），不是把引擎 `.so` 塞进 Chrome。官方 Chrome 不导出引擎所需的 C++ 符号，独立 .so 接入已被实测否决；
- 官方 Chrome 上已有扩展工具栏入口、扩展菜单与 action 按钮/badge（G6）；action Popup 与 `chrome://extensions` 由独立运行时渲染真实上游页面，像素与输入经 Surface/事件通道接入 Chrome 标签内容区域（G7，真机通过）；Back 键保持 Chrome 自身行为，不额外劫持。Phase 8.6 已提供扩展菜单内的“安装或更新 CRX 扩展程序”、系统文件选择器、上游权限确认框与本地更新流程；商店一键安装、后台自动检查和批量更新尚未接入；
- **原包仅部分兼容。** [兼容性矩阵](docs/COMPATIBILITY.md)分别记录了 Stylus 2.4.18 的样式、Dark Reader 4.9.135 的动态主题、Violentmonkey 2.50.0 的编辑器与部分 GM 操作，以及 uBlock Origin Lite 2026.1218.1630 对指定公网 HTTPS 请求的过滤。冷启动时曾有动态主题未生效的情况，原因仍待确认。AdGuard、Tampermonkey 和 Bitwarden 尚未完成原包验收。
- **脚本时序仍有限制。** 跨进程子框架、动态注册和单目标执行已有签名测试扩展的限定结果。未等待扩展的页面仍由网页首段脚本先执行，不能保证原生 `document_start`。这些用例的通过范围不能直接推广到所有网站和第三方扩展。
- 标签事件中的 `windowId` 仍为 `-1`、`isWindowClosing` 为 `false`（只读标签/窗口查询另行使用 Chrome 的 Android 任务 ID）。页面桥只对新文档注入，已打开页面需要重载。DNR 的回环测试与公网测试覆盖范围不同。公网记录仅验证特定请求随原包启停而改变，未覆盖所有资源与规则冲突。`0.9.0-alpha.1` 的构建脚本在 staged `ENGINE_BUILD_ID` 追加产品版本，并让 `host.properties` 携带 `runtime_sha256` 供发行静态校验绑定最终运行时 APK；**正式签名双包尚未构建和实测**。运行期 Loader 仍只校验证书、包名、`engine_build_id` 与协议，不读取 APK 摘要，因此安装或更新任一侧 APK 后仍需按[安装指南](docs/INSTALLATION.md)核对配对并 force-stop Chrome；
- 模块 APK 默认不打包 `libcem_engine.so`；只有显式 staging 引擎产物与清单（`tools/build/build_module.py --engine-dir`）的历史路径才会打包，默认不打包时不冒充已打包。生产扩展能力来自独立扩展运行时 `org.chromorph.extension_runtime` 的鉴权 IPC 会话（Phase 7 的 EngineHost 为历史基线）；
- Windows 上只能构建 LSPosed 模块与原生 loader；
- 按 GPL-3.0-or-later 分发，**不提供任何担保**。二进制分发的第三方许可证与对应源码材料尚未补齐；公开发布 APK 前请先完成[许可证与分发义务](docs/LICENSE_COMPLIANCE.md)中的清单。

## 参与贡献

- [`CONTRIBUTING.md`](CONTRIBUTING.md) — 贡献规则，尤其是嫁接层必须遵守的边界
- [`SECURITY.md`](SECURITY.md) — 安全问题的报告方式（请勿公开提 issue）
- [`CHANGELOG.md`](CHANGELOG.md) — 变更记录
- [`docs/NATIVE_GRAFT.md`](docs/NATIVE_GRAFT.md) — 原生嫁接的规范性规则，改动前必读

## 许可证

[GPL-3.0-or-later](LICENSE)。第三方归属见 [NOTICE](NOTICE) 与 [`licenses/SOURCES.json`](licenses/SOURCES.json)；二进制分发前还需补齐的第三方组件与源码/许可证材料见[许可证与分发义务调研](docs/LICENSE_COMPLIANCE.md)。

Chromium 是 Chromium Authors 的商标；Google Chrome、Android 是 Google LLC 的商标。本项目独立开发，与 Google 及 Chromium 项目无隶属关系，不重分发 Chrome 或 Chromium 二进制。

---

<p align="center"><a href="https://github.com/100pangci">100pangci</a> &nbsp; · &nbsp; <a href="#project-top">↑ Chromorph</a></p>
