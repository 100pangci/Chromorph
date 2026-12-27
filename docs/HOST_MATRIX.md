# 官方 Chrome 宿主能力矩阵

**历史实测宿主（2026-12-06 基线）**：`com.android.chrome` **158.0.8127.107**（versionCode 812710704，arm64-v8a，Android 17/SDK 37，实测设备）
**Phase 9.7 实测宿主**：官方 Google Chrome **159.0.8154.107**，Android 17 / SDK 37 / arm64-v8a；生产栈为 release Loader + `org.chromorph.extension_runtime`。安装与配对见[安装指南](INSTALLATION.md)。
**锁定目标**：`159.0.8154.58`（Chromium `dddaafb376caed960222ec039fe068737c3bb2db`）

[Phase 9.7 证据](../artifacts/official-chrome-phase97-host.json)中，157、158 仅供离线对照。Chrome 159 在同一版本内验证了 Runtime 重连，尚未执行保留配置的 Chrome 跨版本升级。下文 158 的设备数据来自更早的构建，不能作为当前双包在 158 上的通过记录。

> **版本差异说明**：本文正文的类/符号/可行性实测数据来自 2026-12-06 的 **158.0.8127.107**，属于历史基线；源码分析基于 159 checkout。当前真机运行 159.0.8154.107，与锁定源码补丁号 159.0.8154.58 不同。实际适配中 `Chrome159StableAdapter` 仅声明同 tag 且 `verified=false`，159.0.8154.107 使用 `GenericChromeAdapter`，能力探测 fail-closed；重连时会复核安装集和原生构建身份。若宿主已变更或信息不完整，原会话无法直接复用，详见[重连和升级边界](architecture/phase9-compatibility.md)。158 的扩展编译开关结论和具体类名/方法名保留情况应结合对应版本证据阅读，不能直接当作 159 二进制事实。

---

## 1. 结论先行（158 历史真机数据；159 当前适配见顶部）

官方 Chrome for Android 的手机形态**不编译扩展系统**。以下表格保留 158 历史实测，不是推断：

| 判据 | 实测结果 | 证据 |
|---|---|---|
| 扩展实现类是否在 APK 中 | **全部缺失** | 合并 base/split_chrome/split_on_demand 共 33,749 类，`ExtensionUiBackendImpl`、`ExtensionActionsBridge`、`ExtensionActionPopupContents`、`ExtensionsMenuBridge`、`ExtensionsToolbarBridge`、`ExtensionInstallDialogBridge`、`ExtensionDeveloperPrivateBridge` **均不存在** |
| 三个 stub 工厂是否存在 | **全不存在** | 连"始终编译"的 `*BridgeFactory` stub 也被 R8 剥离 |
| `ExtensionUi` / `ExtensionUiBackend` 接口 | **不存在**（与源码分析相反） | 源码注释称"always compiled"，但实测 158 包中无此类。R8 在其无引用时仍可剥离，或该 seam 在 158 尚未引入 |
| `Profile` | 存在，**仅在 split_chrome.apk** | 15417 类的那个 split |
| `ChromeTabbedActivity` | 存在，在 split_chrome.apk | |

**这推翻了此前一条源码层面的假设**：`ExtensionUi` 并非在所有构建中都存在。`docs/HOST_MATRIX.md` 旧版 §2 的"始终编译接缝"在 158 实测中不成立。该 seam 不可用。

**结论不变且更强**：CEM 必须自带整个扩展运行时；不存在"激活休眠功能"的可能。

---

## 2. 原生可行性：决定性证据（实测 ELF）

从 `base.apk` 提取 `lib/arm64-v8a/libchrome.so`：

| 项 | 实测值 |
|---|---|
| 大小 | 207,227,464 字节 |
| SHA-256 | `538a21c5d15e5c21ee99b760d2482217c37e445799001a63b1914c731b3e301f` |
| GNU build-id | `12bc2fc5eb8176410e9dff1799a0dc9304705c30` |
| 机器 | AArch64（ET_DYN） |
| `.dynsym` 条目 | 1,059 |
| **已定义符号** | **353** |
| 其中 `Java_*` | **350** |
| 其中 C++ `_Z*` | **0** |
| 其余 | `CrashpadHandlerMain`、`JNI_OnLoad`、`NativeChildProcessService_onCreate` |
| `.symtab` / `.strtab` | **不存在**（stripped） |

引擎所需符号全部缺失：

```
_ZN4base11CommandLine17ForCurrentProcessEv                                  ABSENT
_ZN10extensions17ExtensionRegistry3GetEPN7content14BrowserContextE          ABSENT
_ZN7content11WebContents19FromJavaWebContentsERKN4base7android7JavaRefIPvEE ABSENT
```

**判定：条件 A（宿主导出引擎所需 C++ 符号）不成立。** 外部独立构建的 `.so` 无法通过 `dlsym` 获取任何 Chrome 内部 C++ API。类别 5 = `5-not-attachable-as-separate-lib` 由实测 ELF 背书。

真机运行时的 loader 探测也独立复现了同一结论：`native probe: 0/13 resolved, missing 4/4 required`。

三份相互独立的方法（Python 手工解析二进制、解析已捕获的 readelf 输出、NDK llvm-readelf 重跑并逐字节 diff）得到完全一致的数值。

---

## 3. 升级后仍有效的 hook 点（真机验证）

R8 会重命名非 keep 规则保护的类。实测把 `ChromeBrowserInitializer` 变成 `bm4`，`handleSynchronousStartup` 被完全内联消失。因此 hook 策略不依赖具体类名，而锚定在三类构建保证上：

### 3.1 三层锚定

| 层 | 锚定对象 | 构建保证 | 158 实测 |
|---|---|---|---|
| **T1** | `BrowserStartupControllerImpl#browserStartupComplete` / `#minimalBrowserStartupComplete` | JNI Zero `@CalledByNative` keep 规则（`-keepclasseswithmembers ... @CalledByNative <methods>`），类名在 `libchrome.so` 的 class-name 池中 | **2 个 hook 安装成功，`browserStartupComplete` 真实触发** |
| **T2** | manifest 声明的 activity 的 `finishNativeInitialization` | AndroidManifest 引用 + PackageManager 运行时读取，无硬编码 | **12 个 hook 安装成功** |
| **T3** | 宿主 Application 的 `onCreate` | `Application#getClass()` 运行时取值 | **安装成功，Chrome 启动时触发** |

### 3.2 关键实测：classloader 与时机

两个真实陷阱，均已修复：

**陷阱 1：`lpparam.classLoader` 看不到 split 类。**
LSPosed 提供的 classloader 只绑定 `base.apk`。实测 `Class.forName("org.chromium.chrome.browser.ChromeTabbedActivity", false, lpparam.classLoader)` 抛 `ClassNotFoundException`，而同进程用 Application 的 loader 能成功。修复：`HookTargets.splitAwareLoader()` / `HostProbe.setApplicationLoader()` 会回退到 Application 自身 loader。修复后 `Profile`、`ChromeTabbedActivity`、`TabModelSelector` 全部由 ABSENT 变为 PRESENT。

**陷阱 2：`browserStartupComplete` 早于 split 挂载约 7ms。**
T1 触发时 split 类仍不可解析；`finishNativeInitialization` 是启动期一次性调用，晚期安装会错过。修复：late pass 在主线程以 100ms 间隔重试，上限 40 次（4 秒），并幂等（进程级 `Set` 防止重复挂钩）。实测在 `.868` 完成全部 12 个 T2 hook。

### 3.3 混淆基类的正确处理

日志中出现的 `e91#finishNativeInitialization` 与 `customtabs.a#finishNativeInitialization` **不是缺陷**：

- `e91` 是 `DocumentPictureInPictureActivity` 的基类
- `customtabs.a` 是 `WebappActivity` 的基类

两者都是多个 manifest activity 共享的真实声明类。hook 共享基类能一次覆盖所有子类；名字由运行时父类链发现，不是硬编码，因此每次构建自动适配。

### 3.4 明确不可用的旧 hook（已移除）

`ChromeBrowserInitializer#handleSynchronousStartup` —— 类被 R8 重命名为 `bm4`，方法被内联，三个 dex 中字符串出现 0 次。原实现位于已删除的旧版 `BrowserProcessHook.java`。`tools/analysis/verify_hook_strategy.py` 会阻止任何回退。

---

## 4. 五类能力划分（实测填充）

| 类别 | 含义 | 158 实测结论 |
|---|---|---|
| 1. 已编译且可直接复用 | 类/符号存在且可调用 | `Profile`（split_chrome）、`BrowserStartupControllerImpl`、`ApplicationStatus`、`libchrome.so` 本体 |
| 2. 存在但未初始化 | 类在但从不实例化 | **无**。stub 工厂本身都被剥离 |
| 3. 被构建开关排除 | 根本不编译 | 整个扩展实现面（14 个诊断类全部缺失） |
| 4. 完全缺失，须由 CEM 提供 | 引擎必须自带 | 扩展运行时、`ExtensionUi*`、所有 bridge、所有 factory |
| 5. 无法作为独立共享库接入 | 依赖宿主内部符号 | **已证实**：0 个已定义 C++ 导出 |

### 4.1 JNI 面的可复用性（2026-12-06 新增维度）

上表的第 5 类只说"不能作为独立 .so 接入"。宿主仍然导出了 350 个 `Java_*` 入口，这是一条独立于 C++ 符号的可复用之路径。

| 项 | 158 实测 |
|---|---|
| 可机械推导的 `J/N` mux 方法 | 340（190 direct + 150 switch，0 unresolved） |
| 用 `GetStaticMethodID` 取 `J/N.ZJ(IJ)Z` | 成功，VM 校验描述符 |
| `WebContentsImpl.isIncognito()` 的 switch 号 | **133**（该版本 dex 中 16 个 `ZJ` 调用点之一）。模块不写死这个数：`HostDex` 在运行时从安装包 `classes*.dex` 读出（见 STATUS §3.6） |
| 解析器在 159 / Titanium 上的结果 | 159 无 `isIncognito`（拒绝调用）、`isDestroyed=128`；Titanium 158 `isDestroyed=132`。三个构建三个数 |
| 原生直接调用 vs VM 中介调用 | 普通页与隐身页各一次，全部一致 |
| 与 Java API 地面真值 | 一致（`false` / `true`） |
| 宿主导出扩展相关的 JNI 入口 | **0** |

**结论**：JNI 面可用于"观测与操作宿主已有对象"，但不能提供扩展系统——宿主里没有扩展方法可调。

---

## 5. 真机取证流程（2026-12-06 历史复现命令）

```bash
# 1. 设备与宿主事实
python tools/analysis/device_probe.py --json artifacts/device-probe.json

# 2. 拉取全部 split APK
python tools/analysis/device_probe.py --pull-dir artifacts/chrome-apks \
    --json artifacts/device-probe.json

# 3. 合并多 APK 生成矩阵（必须合并，单分析 base 会漏 split 类）
python tools/analysis/host_matrix.py \
    --apk artifacts/chrome-apks/base.apk \
    --apk artifacts/chrome-apks/split_chrome.apk \
    --apk artifacts/chrome-apks/split_on_demand.apk \
    --json artifacts/host-matrix-chrome-158-merged.json \
    --markdown artifacts/host-matrix-chrome-158-merged.md

# 4. 安装模块并抓取日志
adb install -r builds/cem-module/cem-loader-2.0.0-alpha1-debug.apk
adb logcat -c && adb shell am start -n com.android.chrome/org.chromium.chrome.browser.ChromeTabbedActivity
adb logcat -d | grep "CEM"
```

LSPosed 启用模块并授予 `com.android.chrome` 作用域后，必须让 `lspd` 重新读取配置（重启 Chrome 进程即可，无需重启设备）。上述 `cem-loader-*-debug.apk` 与 `artifacts/chrome-apks` 是历史取证路径；当前生产安装、配对核对与排查以[安装指南](INSTALLATION.md)为准，不要在真实设备上把 debug 模块当作发布物。

填表规则：

- `present` 只表示"类存在"，不等于"可用"；
- 只有 `PRESENT` 且能成功调用，才可标记为"已初始化"；
- `EXISTS_UNINITIALIZED` 必须写明宿主从未初始化的证据。

---

## 6. 历史快照（2026-12-06 实测，非当前状态）

| 项目 | 状态（2026-12-06 当时） |
|---|---|
| 上游版本对应关系 | **已验证**（`verify_upstream` 15/15，零 SKIP） |
| 扩展编译开关分析 | **已验证**（对照真实 Chromium 159 源码树） |
| 官方 APK 类/符号矩阵 | **已实测**（三 split 合并，33,749 类；`extension_system_compiled=false`） |
| 原生符号可行性 | **已实测**（`libchrome.so` 0 个 C++ 导出，条件 A 不成立） |
| hook 点跨版本有效性 | **已实测**（T1/T2/T3 三层，Chrome 158 真机全部安装并触发） |
| 引擎源码完整性 | **部分**（GN 目标已在真实树中核对；构建需 Linux + 120 GiB） |
| 模块 APK | **已构建**（348,851 B，2026-12-06；含两个 ABI 的 `libcem_loader.so`，apksigner 验签通过） |
| 引擎注入官方 Chrome | **不可能**（宿主 0 个 C++ 导出；适配器明确拒绝，不是失败而是判定） |

**当前状态（2026-12-18 文档整理）**：生产形态是官方 Chrome 159.0.8154.107 + release Loader + 独立运行时 `org.chromorph.extension_runtime`。宿主仍不含扩展系统；扩展通过鉴权 IPC、工具栏/菜单/action 嫁接、真实上游 Popup/管理页标签内容区和隔离内容脚本接入。当前真机通过范围、第三方部分兼容边界与已知未验证项见[兼容性矩阵](COMPATIBILITY.md)；运行时错配边界见[Phase 8 架构](architecture/phase8-extension-runtime.md#运行时错配与身份边界)；完整真机记录见[STATUS](STATUS.md)。

---

## 7. 对 CEM 形态的含义

条件 A 不成立意味着"引擎作为 `libcem_engine.so` 被 `dlopen` 进官方 Chrome"这条路线**被实测否决**。这不是可以绕过的问题：静态链接的 `bm4`、PLT、`stack_chk_guard` 之所以能工作，是因为 Android 多 `.so` 共享同一套静态 libc 符号；一旦跨越不同版本构建到不同 APK，`.so` 之间的 libc 地址就不再一致（不同版本链接到不同的 libc.so 时，PLT/scratch 地址按各自 libc 布局固定）。强行 `dlsym` 未导出地址属于被明确禁止的方案 D。

剩下可走的形态在 `docs/NATIVE_FEASIBILITY.md` §4 中列出，需要基于这条实测结论做取舍，而不是在数据不足时实现"表面可运行"的模拟。Phase 5 之后已采纳方案 B 的独立扩展运行时 + IPC，并在 Phase 8 收敛为 `org.chromorph.extension_runtime`；本节的 `.so` 路线判定仍有效，但“生产 IPC 未实现”等 Phase 5 当时状态已由 Phase 6–8 取代，见[Phase 8 架构](architecture/phase8-extension-runtime.md)与[STATUS](STATUS.md)。
