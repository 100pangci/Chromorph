# Chromorph

**在官方 Chrome for Android 上嫁接 Chromium 扩展系统。**

Chromorph 是一个 LSPosed 模块加一套构建工具。它不重新实现扩展框架，而是把上游 Chromium、Thorium 的扩展组件接进宿主进程。上游扩展源码保持完整，本仓库只维护嫁接层。

> **状态：研究阶段，未完成。** 扩展系统本身无法在手机上运行——宿主官方构建里没有编译进去。本仓库的核心产物是一套**可复现的实测结论**和**已经真机验证过的宿主接入层**，不是可用的扩展浏览器。详见 [`docs/STATUS.md`](docs/STATUS.md)。

## 这个项目证明了什么

| 结论 | 证据 |
|---|---|
| 官方 Chrome 手机版**不含**扩展系统 | GN 闭包 183 个目标中 175 个 `engine_only`；可复用的只有 URL-override shim，扩展 API 与 `ExtensionRegistry` 均不存在，0 个扩展 JNI 入口 |
| `libchrome.so` 提供 **0 个** C++ 导出 | 动态符号表实测，因此"dlopen 宿主"方案被数据否决 |
| 经 JNI 面**可以**从原生代码拿到真实宿主对象 | `WebContentsImpl.isIncognito` 普通页 `false`、无痕页 `true`，VM 调用与直接指针调用一致 |
| switch 号**必须运行时解析，不能写死** | 官方 158：`isIncognito=ZJ#133`、`isDestroyed=ZJ#130`；ChromePublic 159 已无 `isIncognito`、`isDestroyed=ZJ#128`；Titanium 158 `isDestroyed=ZJ#132`。`HostDex` 从安装包字节码读出，测试按构建断言 |
| 同版本号**不等于**同一二进制 | 官方 158 与 Titanium 158 版本相同，签名、build-id、J/N 表均不同；三者 C++ 动态导出都是 0 |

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
  android-extensions/ 补丁栈清单
licenses/             许可证正文与来源索引
docs/                 实测记录与可行性研究
tools/                sync / build / analysis 工具链
tests/                测试入口
```

`artifacts/` 下只有少量人工整理的结论文件（`*.json` / `*.md`）在仓库里；分析中间产物（APK、dex 反汇编、`libchrome.so`）、`builds/`（APK 与签名密钥）、`upstream/`（上游检出）都不入库，按需生成。

## 快速开始

需要 Python 3.11+，无第三方依赖。

```bash
# 1. 拉取锁定版本的上游（体积很大，Chromium 全量需要 Linux 主机）
python chromorph.py sync-upstream

# 2. 跑测试（不需要设备、不需要 Chromium）
python tests/run_tests.py

# 3. 构建 LSPosed 模块（Windows/Linux 均可）
export ANDROID_SDK_ROOT=/path/to/android-sdk
export JAVA_HOME=/path/to/jdk-21
python chromorph.py build-module
```

工具链路径只从环境变量读取，不在仓库里写死。NDK 用于原生 loader。

## 文档

- [`docs/STATUS.md`](docs/STATUS.md) — 各阶段完成度、真机实测原始输出、明确的未完成项
- [`docs/NATIVE_FEASIBILITY.md`](docs/NATIVE_FEASIBILITY.md) — 原生接入可行性，路线 A/A2/B/C/D/E 对比
- [`docs/NATIVE_GRAFT.md`](docs/NATIVE_GRAFT.md) — 原生嫁接的规范性规则（允许的调用机制、禁止项）
- [`docs/ROUTE_COMPARISON.md`](docs/ROUTE_COMPARISON.md) — 各路线成本与取舍
- [`docs/HOST_MATRIX.md`](docs/HOST_MATRIX.md) — 宿主能力矩阵
- [`docs/ARTIFACTS.md`](docs/ARTIFACTS.md) — 预构建制品管理、版本等级规则、同版本二进制差实测

## 已知限制

- 扩展系统在官方手机 Chrome 中不存在，引擎无法在未打补丁的宿主上初始化；
- 参考引擎已针对打了补丁的 Chromium 159 在 Linux 主机上构建成功（`libcem_engine.so`，25 个 C ABI 导出，见 `docs/STATUS.md` §7），并在一个独立的 Android 冒烟宿主中完成过 `dlopen` 与初始化（§7.5）；但它**从未进入官方 Chrome 进程**——官方 Chrome 不导出引擎所需的 C++ 符号，独立 .so 接入已被实测否决，需要方案 B 的架构决策；
- 即使完成该架构决策，当前两个 `HostAdapter`（`Chrome159StableAdapter`、`GenericChromeAdapter`）的 `engineLibraryPath()` 都硬编码返回 `null`，模块 APK 也不打包 `libcem_engine.so`；因此按现有代码，任何宿主上 `NativeLoader.load()` 都会在第一道门禁返回 `false`，引擎永远不会被加载，扩展验收也永远不会被调度。这是尚未接通的嫁接链路，不是一次开关配置；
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
