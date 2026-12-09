# CEM 2.0 状态报告

**日期**：2026-12-07
**目标宿主**：`com.android.chrome` 159.0.8154.58（锁定）
**实测宿主**：**`com.android.chrome` 158.0.8127.107**（实测设备，Android 17/SDK 37）
**Chromium**：`159.0.8154.58` @ `dddaafb376caed960222ec039fe068737c3bb2db`
**引擎参考构建**：`libcem_engine.so`，Fedora 45 构建主机，2026-12-08 重编，27 个 C ABI 导出，sha256 `dd0177ca7f28b109353d61d48f7fd6ce3b0e77d246a6696e8c32a8270af577ba`

> 设备上的 Chrome 是 158，锁定的检查树是 159。两者在扩展编译开关上结论一致；具体类名/方法名保留情况以 158 实测为准。这是已记录的不一致。

本报告只记录**已经发生并被验证**的事实。未完成项明确标注，不以推测代替。

**当前结论（2026-12-07 运行时链路复核 + 冒烟）**：`CemModule.handleLoadPackage` → `BrowserProcessHook.onBrowserProcessReady` → `NativeLoader.load` 的链路已经接通到第一道门禁，但门禁之后仍是断路：`Chrome159StableAdapter.engineLibraryPath()` 与 `GenericChromeAdapter.engineLibraryPath()` 均返回 `null`（各自文件 71/81 行），`NativeLoader.load()` 因此在 `NativeLoader.java:218-224` 直接返回 `false`。模块 APK 也不打包 `libcem_engine.so`（`tools/build/build_module.py:step_package`）。所以引擎在**任何 Chrome 宿主**中都从未走到 dlopen，扩展验收（§8）也从未被调度；唯一的加载记录来自一个不入库的独立冒烟宿主（§7.5），它证明产物本身可加载、可初始化。缺的是宿主侧的 engine 路径与打包决策，不是已被否决的架构路线本身。

**进度等级**（Phase 2.1–3.0 §13 要求的区分；每项只标它**真正到达**的等级）：

| 能力 | 源码获得 | 预构建获得 | 已构建 | 已加载 | 已初始化 | 运行中 | 扩展验收 |
|---|---|---|---|---|---|---|---|
| 上游 Chromium 159 扩展源码 | ✅ | — | — | — | — | — | — |
| 扩展补丁栈（165 项 Thorium 全量 / 最小 10） | ✅ | — | — | — | — | — | — |
| 宿主 JNI 面（读 WebContents 状态） | 宿主自带 | — | ✅ | ✅ | ✅ | **✅ 真机** | — |
| CEM LSPosed 模块 | ✅ | — | ✅ | ✅ | ✅ | **✅ 真机** | — |
| 原生 loader / 宿主探针 | ✅ | — | ✅ | ✅ | ✅ | **✅ 真机** | — |
| 扩展引擎（CEM 引擎） | ✅ | ✅ 159 参考制品 | **✅ Linux 主机（§7）** | **✅ 冒烟宿主（§7.5）** | **✅ 冒烟宿主（§7.5）** | ❌ | ❌ |
| 引擎初始化状态阶梯 | ✅ | — | **✅（§7.6，2026-12-08 重编生效）** | **✅ 冒烟宿主（§7.5）** | — | ❌ | — |
| `install_unpacked` 闭环 | ✅ | — | **✅（编译进引擎）** | ❌ | ❌ | ❌ | ❌ |
| `chrome://extensions` 集成 | ✅ | — | ❌（依赖引擎 UI 闭环） | — | — | — | — |
| 第三方扩展验收 | **✅ 驱动就绪（§8）** | — | — | — | — | — | ❌ |

引擎已构建（2026-12-08 重编，27 符号含状态阶梯）、`install_unpacked` 已编译进产物；引擎**已在独立的 Android 冒烟宿主进程中完成 dlopen、初始化与状态阶梯 0→2→0 的全部断言**（§7.5，`artifacts/engine-smoke-logcat.txt`），但**从未进入官方 Chrome 进程**——独立 .so 路线被实测否决（§4），加载需要方案 B 的架构决策。扩展验收驱动（`AcceptanceHarness` + 夹具 + 结构化 Profile 解析）已完成静态实现，等待引擎接入宿主后即可运行。表中 ✅ 的每一格都有下文对应实测输出。

---

## 1. 阶段完成度

| 阶段 | 内容 | 状态 | 证据 |
|---|---|---|---|
| Phase 1 | Upstream Import | **完成** | `upstream.lock`、四个 checkout 全部 pin 到真实 commit、`verify_upstream` 15/15 |
| Phase 2 | Native Engine Baseline | **完成（2026-12-07）** | 完整 Chromium 159 源码树（43 GiB）+ 10 个最小扩展补丁 + `gn gen` 成功 + `libcem_engine.so` 链接成功（当时 25 个导出，§7；源码现新增状态阶梯 2 个导出共 27，待 Linux 重编）。独立 .so 接入宿主仍被否决（§4） |
| Phase 3 | Host Integration | **真机验证通过** | loader 真实 dlopen、真实 JNI 探测、12 个 hook 真实安装并触发 |
| Phase 4 | Native Runtime Bootstrap | **部分成立（2026-12-06 修正）** | C++ 面仍否决：0 个 C++ 导出。**JNI 面成立**：经 `J/N` mux 入口读到了真实 `WebContentsImpl` 的 `isIncognito`，普通页 `false`、隐身页 `true`，VM 调用与直接指针调用一致。见 §3.5 |
| Phase 5 | Chrome Integration | **不可能以独立 .so 形态** | 需架构决策（见 `docs/NATIVE_FEASIBILITY.md` §4 方案 B） |
| Phase 6 | Upstream Update Verification | **完成（制品侧）+ 工具就绪（源码侧）** | 真实版本切换实验通过（§3.7）；`gen_lock.py` 可执行一次版本迁移 |

---

## 2. Phase 1：已有产物

### 2.1 上游固定（真实 checkout）

```
chromium  159.0.8154.58   dddaafb376ca  （完整源码树，HEAD 已检出，工作区干净）
thorium   main (M159)     95f35c9152e0
titanium  main            b6a348897bff
vanadium  158.0.8127.107.0 5e0db4233662  （titanium 子模块，同 commit）
```

`tools/sync/verify_upstream.py` 输出 **15/15 checks passed，零 SKIP**。

> 本轮修正的验证缺陷：`upstream.lock` 中 chromium 的 `checkout` 曾写成 `upstream/chromium`，而 git 仓库实际在 `upstream/chromium/src`，导致 pin 校验永远 SKIP；浅克隆的 tag fetch 只写 `FETCH_HEAD` 不建本地 tag，导致 tag 校验永远失败。两处已修正，且 `sync_upstream.py` 现在会补建 tag 引用。

### 2.2 补丁体系

| 文件 | 内容 |
|---|---|
| `patches/vendor/thorium/*.patch` | 165 个 Thorium 补丁（文件名含 "extension" 的 8 个；`thorium-android-full.stack.json` 中扩展相关条目同为 8），逐个 sha256 见 MANIFEST |
| `patches/vendor/thorium/series.txt` | Thorium 官方 165 条序列 |
| `patches/android-extensions/thorium-android-full.stack.json` | 165 条 |
| `patches/android-extensions/cem-minimal-extensions.stack.json` | 10 条，引擎所需最小集 |
| `patches/vendor/MANIFEST.json` | 逐文件摘要 |

**真实补丁应用测试**：`tests/test_patch_application.py` 从 gitiles 抓取 Chromium 159 真实文件，应用真实 Thorium hunk，验证 token 插入与字节级还原。2/2 通过（tool=gnu-patch）。

> 本轮修正：`--revert` 曾按正序回退（后一个补丁依赖前一个，正序必然失败），已改为逆序；`--check` 曾对脏树也返回 0，现已校验 journal 与实际树状态一致。

### 2.3 构建工具链（Windows 侧）

| 工具 | 结果 |
|---|---|
| `build_loader_native.py` | **真实编译**（`llvm-strip --strip-unneeded`）：`libcem_loader.so` 350,080 B（arm64-v8a）、207,312 B（armeabi-v7a），各导出 **7** 个 JNI 符号（原记 5 个，见 `verify_jni.py` 一行） |
| `build_module.py` | **构建成功**：APK 348,851 B（2026-12-06 构建），含两个 ABI 的 `libcem_loader.so` 与 arm64 诊断用 `libcem_host_probe.so`，apksigner 验签通过 |
| `verify_exports.py` | 25 个符号三方一致（map / header / JSON） |
| `verify_jni.py` | **7** 个 JNI 入口（原记 5 个，漏计后加的 `nativeInstallUnpacked` / `nativeListExtensions`），按 Java 路径推导完整前缀比对 |
| `verify_mangling.py` | 18 个 mangled 名字经 `llvm-cxxfilt` 逐条验证 |
| `api_contract.py` | **在线 22/22** 引擎调用的上游 API 声明在 Chromium 159 头文件中确认（`contract covers 22 declarations; all includes present`） |
| `syntax_check_native.py` | 3 个源文件 × 2 个 ABI 用真实 NDK 头编译通过 |
| `gen_host_symbols.py --check` | 探测表由 `HostSymbols.json` 生成，防漂移 |

APK 内容已确认：

```
AndroidManifest.xml
resources.arsc
classes.dex
assets/xposed_init          → org.cem.loader.CemModule
lib/arm64-v8a/libcem_loader.so
lib/armeabi-v7a/libcem_loader.so
META-INF/CEM.SF, CEM.RSA, MANIFEST.MF
```

其中**没有** `libcem_engine.so`：模块构建脚本只打包 `builds/native/jni` 与 `builds/native/probe` 下的两个诊断/桥接库（`tools/build/build_module.py` 的 `step_package`），引擎产物留在 Linux 构建主机上，未进入 APK。

### 2.4 Java 进程治理

所有 JVM 调用经 `tools/build/jrun.py`，本轮**重写**为 Job Object 模型：

- Windows：子进程放入 `JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE` 的 Job Object，关闭句柄即终止整棵树，不会因 PID 复用误杀无关进程；
- POSIX：`start_new_session=True` + `killpg`，不会触及调用者进程组；
- 实测：子进程超时被杀（rc=124）；父进程正常退出后其 spawn 的子 JVM 也被杀；孤儿扫描为空。

---

## 3. Phase 3：宿主集成现状

### 3.1 已实现

| 组件 | 文件 | 说明 |
|---|---|---|
| 宿主指纹 | `HostFingerprint.java` | 包名/版本/ABI/Chromium tag |
| 能力探测 | `HostProbe.java` | **经宿主 classloader**、`initialize=false`；工厂类调用 `create()` 判 stub/impl |
| 适配器注册 | `HostAdapterRegistry.java` | 精确 tag 匹配；`verified()` 不再是选中条件 |
| Chrome 159 适配器 | `Chrome159StableAdapter.java` | 明确返回 null，且 `verified()` 如实返回 false |
| 原生加载器 | `cem_loader.cpp` | ABI 检查 → dlopen → 绑定 → init；失败清空 `g_api`，无 use-after-unload |
| 符号探测 | `host_symbols.cpp` + 生成表 | 仅 `dlsym`；名字经 cxxfilt 验证 |
| 生命周期钩子 | `BrowserProcessHook.java` | 在 `handleSynchronousStartup` 后真正调用 `NativeLoader.load` |
| 引擎提取 | `NativeLoader.extractEngine` | 从模块 APK 解压 engine 到私有目录后 dlopen |

### 3.2 本轮对抗性审查修正的真实缺陷

一份独立审查（无 Chromium checkout，基于当时仓库）列出了 45 条，我逐条用真实 Chromium 159 源码复核，确认并修复了其中**属实**的项：

| 类别 | 缺陷 | 修正 |
|---|---|---|
| JNI 致命 | 导出函数返回 `ScopedJavaLocalRef<jstring>`（非平凡析构，ABI 不匹配） | 改回 `jstring`，`NewStringUTF` |
| JNI 致命 | 包名错：`Java_org_cem_loader_NativeLoader_*` 而 Java 在 `org.cem.loader.nativebridge` | 全部改为正确前缀；`verify_jni.py` 从 Java 路径推导前缀，不再只比后缀 |
| 安全门失效 | `Initialize` 用编译期常量与自身比较，tag gate 恒真 | JNI 增加 `chromiumTag` 参数，比较宿主真实 tag |
| 崩溃 | `BindEngineApi` 失败后 `g_api` 残留指向已卸载库 | 绑定到局部结构，成功后发布；`Shutdown` 仅 `g_engine && g_api.shutdown` 时调用 |
| 崩溃 | `ExtensionsBrowserClient::Get()` 为空时 keyed-service 工厂 DCHECK | `cem_profile_create` 先判空并返回 HOST_MISMATCH |
| 崩溃 | `ExtensionActionManager::Get(...)->GetExtensionAction` 未判空 | 先检查 manager |
| 数据竞争 | `last_error` 是共享字符串，头文件承诺 thread-local | 改为真正的 `thread_local` |
| 数据竞争 | `LastReport()` 返回引用，逃逸锁 | 改为按值返回 |
| 能力虚报 | 任意 capability 名返回 OK | 按名字查表，未知名返回 INVALID_ARGUMENT |
| 能力虚报 | `ProbeHost` 无条件 `kOk` | required（分配器）缺失即 `kHostUnsupported` |
| 能力虚报 | 4 个 WebUI/Mojo/messages API 空实现返回 OK | 改为 `CEM_ERR_UNSUPPORTED` 并设 `last_error` |
| 契约错误 | `get_ids` 返回遍历总数而非写入数；错误返回正 enum | 返回 written；错误返回负值 |
| 契约错误 | `resource_get_by_id` 返回正 enum | 返回负值 |
| 契约错误 | `install_unpacked` 从不写 `out_error` | 所有失败分支写入 |
| 语义编造 | `enabled = visible` | 改用 `registry->enabled_extensions().Contains(id)` |
| 内存 | extension handle map 无人消费且无界增长 | 移除 map |
| 构型错误 | `//base/android:jni_android|jni_string` 不存在（源码在 `//base`） | loader 改纯 JNI，NDK 独立可编译；GN 目标不再依赖 base |
| 构型错误 | GN `source_set` 混入 `android_library`/`generate_jni` | 改为 `group` |
| 构型错误 | `cem_engine_build_id` 从未定义，恒为 "unversioned" | 新增 `gen_build_id.py` 生成头文件 |
| 构型错误 | `build_engine.py` 不 staging `engine/`、`loader/native/` | 增加 `stage_sources()` 并按内容去重复制 |
| 构型错误 | `gen_stamp.py` 不创建父目录 | `os.makedirs(exist_ok=True)`；`is_official` 取自 args.gn |
| 工具说谎 | `HostProbe` 用模块 classloader，看不到 `org.chromium.*`，全报 ABSENT | 传入 `lpparam.classLoader` |
| 工具说谎 | `verified()` 恒 true | 如实返回 false（声明≠实测） |
| 工具说谎 | `test_patch_application` 离线算 PASS | 默认失败，需显式 `--offline-skip` |
| 工具说谎 | `verify_upstream` SKIP 不计失败，全树缺失也 PASS | 默认把 SKIP 视为失败，`--allow-skip` 才放行 |
| 进程治理 | Windows 回收后仍 taskkill 可能误杀复用 PID；POSIX killpg 杀到调用者 | Job Object + 新会话 |

**复核后判定不成立或已过时的条目**：mangling 表中部分错误（`CommandLine` 16→17、`BrowserContext` 15→14、`WebContents` 误拆命名空间）——这条属实，已用 `llvm-cxxfilt` 和编译器实际输出修正 5 个符号并固化为 `verify_mangling.py`；`status()` 路径错误——已在审查期间修正。

### 3.3 真机实测结论（2026-12-06，已取代此前的源码推测）

`Chrome159StableAdapter.extensionRegistryClass()` 返回 `null`。此前这是源码层面的预测；**现在已是实测事实**：

- 三 split 合并 33,749 类，14 个扩展诊断类**全部缺失**，包括声称"始终编译"的 `ExtensionUi`/`ExtensionUiBackend`；
- 三个 stub 工厂类也被 R8 剥离，`HostProbe.probeFactory` 的 stub-vs-impl 判据在 158 上无从执行；
- `libchrome.so` 已定义动态符号 353 个，其中 0 个 C++ mangled 符号。

在宿主没有扩展系统、且不导出任何引擎所需的 C++ 符号的前提下强制注入，只能得到崩溃或残缺的假系统。两者都在项目明确禁止之列。

### 3.4 本轮真机修复的缺陷

| 缺陷 | 现象 | 修复 |
|---|---|---|
| loader 动态链接 `libc++_shared` | `dlopen failed: library "libc++_shared.so" not found ... namespace clns-10` | `-static-libstdc++` 静态链接，DT_NEEDED 只剩 libm/libdl/libc |
| `System.loadLibrary("cem_loader")` 找宿主目录 | 永远 `UnsatisfiedLinkError`（宿主进程里 loadLibrary 搜的是宿主 nativeLibraryDir） | 从模块 APK 提取 `.so` 后 `System.load(绝对路径)` |
| native 库探测写死目录名 | 现代 split APK 用 `lib/arm64/` 而非 `lib/arm64-v8a/`，探测报 ABSENT | 遍历 `sourceDir` + `splitSourceDirs` 的 zip 条目 |
| `lpparam.classLoader` 看不到 split 类 | `Profile`/`ChromeTabbedActivity` 报 ABSENT，T2 hook 一个都装不上 | 回退到 Application 自身 classloader（`splitAwareLoader`） |
| `browserStartupComplete` 早于 split 挂载 | T2 首次尝试时 split 类不可解析 | 主线程 100ms×40 次重试，幂等 |
| 旧 hook 点 `ChromeBrowserInitializer#handleSynchronousStartup` | 类被 R8 重命名为 `bm4`，方法被内联，hook 永不解析 | 改为 T1/T2/T3 三层锚定，`verify_hook_strategy.py` 防止回退 |
| 构建失败仍产出"成功" | javac 报错后仍打印 `APK ready`，装到设备的是旧包 | 失败时删除旧产物；本轮曾因此误判两轮 |
| `HostCapabilityReport` 早期探测结果残留 | 3 present 的旧值不会被后续覆盖 | `put()` 覆盖同 key；晚期 `reprobe()` 重算 |

---

## 4. Phase 2 阻塞项（已解除，记录历史）

| 要求 | 当时 | 结果 |
|---|---|---|
| Linux x86_64 主机 | 无（Windows） | **已提供**：Fedora 45，16 核，30 GiB RAM，磁盘余量 247 GiB（2026-12-06） |
| depot_tools / gclient / GN / Ninja | 未安装 | **已安装**：CIPD 引导 `bootstrap-2@3.11.8.chromium.35_bin`；GN 2616；autoninja 走普通 ninja（`use_siso=false`） |
| 磁盘 | ~120 GiB 可用 | 满足；完整 Chromium 159 Android 树 43 GiB |
| 内存 | 建议 ≥64 GiB | 30 GiB，偏低但增量构建可用（完整构建约 75 分钟，51285 个目标） |

`build_engine.py --check-host` 不满足时报错并打印 Linux 侧命令，不伪造构建产物。

详细的构建过程与六类 GN 修复见 §7。

---

## 5. 真机执行结果（2026-12-06，已完成）

```bash
# 1. 设备
adb devices -l
# <device serial>  <model>, arm64-v8a, Android 17/SDK 37, rooted + LSPosed

# 2. 宿主事实与 APK 分析
python tools/analysis/device_probe.py --pull-dir artifacts/chrome-apks
# base.apk 6215 类 / split_chrome.apk 15417 / split_on_demand.apk 12117 = 33749

python tools/analysis/host_matrix.py \
    --apk artifacts/chrome-apks/base.apk \
    --apk artifacts/chrome-apks/split_chrome.apk \
    --apk artifacts/chrome-apks/split_on_demand.apk \
    --json artifacts/host-matrix-chrome-158-merged.json \
    --classes-out artifacts/all-dex-classes.txt
# extension_system_compiled=false, impl_classes_present=[]
# all-dex-classes.txt 是 extensions_closure.py 的宿主证据输入（33,749 条）

# 3. 模块安装与运行
adb install -r builds/cem-module/cem-loader-2.0.0-alpha1-debug.apk
adb logcat -c && adb shell am start -n com.android.chrome/org.chromium.chrome.browser.ChromeTabbedActivity
adb logcat -d | grep CEM
```

> 启动 activity 用 **`org.chromium.chrome.browser.ChromeTabbedActivity`**（manifest 中声明 LAUNCHER 和 `android.activity.launch_mode` 的是它）。
> 早期记录里的 `com.google.android.apps.chrome.Main` 是 `IntentDispatcher` 别名，在重新安装 split APK 后可能不再可解析；用错会得到
> `Error type 3: Activity class ... does not exist`，看起来像包损坏，实际只是活动名不对。

**实测输出（摘要）**：

```
CEM native loader loaded from /data/user/0/com.android.chrome/files/cem/native/libcem_loader-arm64-v8a.so
CEM native probe: status=2;...0/13 total resolved;host is missing 4/4 required symbols
CEM lifecycle hook installed: T1 ...BrowserStartupControllerImpl#browserStartupComplete
CEM lifecycle hook installed: T1 ...BrowserStartupControllerImpl#minimalBrowserStartupComplete
CEM lifecycle hook installed: T3 ...SplitChromeApplication#onCreate
CEM browser process ready (T1 ...BrowserStartupComplete)
CEM late lifecycle hook installed: T2 ...ChromeTabbedActivity#finishNativeInitialization
... 共 12 个 T2 hook
CEM adapter: chrome-generic
CEM: no engine artifact for chrome-generic
```

**与源码分析预期的差异（以实测为准）**：
- `ExtensionUi`/`ExtensionUiBackend` 接口**不存在**（源码注释称"always compiled"，但 158 产物中被剥离）；
- 三个 stub 工厂类也不存在，`probeFactory` 判据在本宿主上无法执行。

`docs/HOST_MATRIX.md` 已按实测重写。

---

### 3.5 原生对象访问 PoC（2026-12-06，Phase 2 任务 8）

这是本轮唯一新增的**由原生代码完成**的实测，取代了"未经确认不调用 Native 地址"的空白状态。

```
CEM object probe (org.chromium.content.browser.webcontents.WebContentsImpl,
  handle=..., switch=133, java=false):
  ok=1;stage=ok;value=0;vm=0;fn=0x77453f6be4;
  detail=ArtMethod word 2 = 0x77453f6be4 inside [0x773e081000,0x774a1b4000); vm/direct agree
```

隐身标签页的同一调用：

```
ok=1;stage=ok;value=1;vm=1;fn=0x77453f6be4;... vm/direct agree
```

机制，逐步：

1. `GetStaticMethodID(J/N, "ZJ", "(IJ)Z")` — VM 解析描述符，签名不符则返回 null；
2. `CallStaticBooleanMethod` — VM 中介调用，作为基线；
3. 从 `jmethodID`（= `ArtMethod*`）读出注册的函数指针（本例为第 2 个字）；
4. 校验该指针落在宿主可执行映射 `0x773e081000-0x774a1b4000` 内；
5. 直接调用，要求结果与第 2 步一致；
6. 同时用 `WebContents.isIncognito()`（该方法在发布 dex 中**未被混淆**）作为地面真值。

**地址不是常量，机制才是**。上面两个读数来自 158 的一个进程；同一构建换个进程，函数指针与映射范围都会变（ASLR 加上每次重新加载宿主）。真正在不同构建之间保持不变的是三件事：方法名 `isIncognito` 未被混淆、`J/N.ZJ` 的 switch 号 133、以及函数指针位于 ArtMethod 的第 2 个字。跨构建实测：157.0.8103.78 指针 `0x74e9b24e74`，158.0.8127.107 指针 `0x74e9c83be4`，两者都是各自进程里宿主自己注册的地址。

**双版本对照（2026-12-06 补完）**：

```
157.0.8103.78  2/2 agreed; java=0,value=0,vm=0 | java=1,value=1,vm=1  fn=0x74e9b24e74  switch=133
158.0.8127.107 2/2 agreed; java=0,value=0,vm=0 | java=1,value=1,vm=1  fn=0x74e9c83be4  switch=133
```

两个构建都是官方 arm64 包，都在同一台实测设备上、用同一份模块 APK 测出，中间没有改任何按版本分支的代码。

**为什么不用 `dlsym`**：模块 .so 在 LSPosed 的独立 linker namespace（`clns-10`），看不到宿主对象；`/proc/<pid>/maps` 里也没有名为 `libchrome.so` 的条目——宿主的 193 MiB 可执行段直接来自 `base.apk`。`dl_open` 第二份 libchrome 会造成两套 static 全局，属于禁止项。

**生命周期边界（这是最硬的限制）**：158 宿主的存活登记表 `GetAllocatedWebContentsAndroids()` 是函数内 `static base::NoDestructor<std::unordered_set<...>>`，无导出符号；159 源码树中该登记表已被删除。两代宿主都无法让原生侧查询句柄有效性。规则只能是"弱引用持有 Java 对象；弱引用清空后停止使用 `long` 句柄"。测得 `lifetime=wired(strong-ref-kept)`，死亡转换未被强制触发（探针不拥有标签页）。

**跨版本实测（2026-12-06 补完）**：官方 Chrome 157.0.8103.78 与 158.0.8127.107 两个 arm64 构建都在同一台真机上测到同一结论——方法名 `isIncognito` 未被混淆，`J/N.ZJ` switch 号为 133，ArtMethod 第 2 个字即 VM 注册的函数指针，且该指针落在 `base.apk` 支撑的可执行映射内。157 上同一次探测同时观察到两种极性（普通标签页 `java=0/value=0`、无痕标签页 `java=1/value=1`），两条记录的函数指针同为 `0x74e9b24e74`，VM 调用与直接调用结果一致。因此 JNI 面在两个官方构建之间没有任何需要改代码的变化。

**测量过程中暴露并修掉的调度缺陷**：30 秒启动窗口在 157 上差 1 秒错过无痕标签页（16:02:26 开标签，末次尝试 16:02:25）。原打算兜底的定时 watch 又被错误地挂在 `settled`（T2 activity hook 安装成功）上，而 157 的 T2 找不到 `finishNativeInitialization`，`settled` 恒为 false，watch 从未启动。探针只依赖 `split_chrome.apk` 里的 `WebContentsImpl` 与 `J/N`，与 activity hook 无关，因此条件已解耦；证据也改为按极性分别累积，避免"只看到普通页"的探测覆盖"只看到无痕页"的探测。

**没有证明的事**：不证明能接入纯 C++ 组件（仍 0 导出），不证明引擎可初始化。跨版本可用性现在**只覆盖 JNI 面**（方法名、switch 号、ArtMethod 字索引、调用约定），不覆盖扩展系统——宿主根本没有扩展系统的 JNI 入口。

### 3.6 HostAdapter 2.0：运行时解析 JNI Zero switch 号（2026-12-06，Phase 2.1–3.0 §6）

**本节取代 §3.5 中所有"switch=133"的硬编码描述。** Phase 2.1–3.0 要求"彻底移除生产路径中的固定回退值"，`HostNativeProbe` 里旧的 `return sIncognitoSwitch > 0 ? sIncognitoSwitch : 133;` 已删除。现在的路径是：

```
HostNativeProbe.runObjectProbe
  → HostInterfaceResolver.resolve()               （每进程一次，失败也缓存）
      → PackageManager 取 sourceDir + splitSourceDirs
      → HostDex.openAll(每个 APK)                  （读 classes*.dex）
      → 任一处声明 J/N.<mux>(<desc>)              （声明与调用点可跨 split）
      → HostDex.findMuxSwitch(caller, method, mux) （const → invoke-static）
      → HostInterfaceManifest(package, version, versionCode, ABI,
                              APK sha256, ELF build-id, 每个接口的 switch)
  → switchFor("webcontents.isIncognito") 未解析时抛异常，调用方得到 -1 并停止
```

实现（全部新增）：

| 文件 | 作用 |
| --- | --- |
| `loader/.../host/HostDex.java` | 只读 DEX 解析：字符串/类型/方法/类表、MUTF-8、`class_data`、`code_item`、完整 Dalvik 指令宽度表；`findMuxSwitch` 返回调用点字面量 |
| `loader/.../host/HostInterfaceResolver.java` | 把规格映射为实测值；声明与调用点可以位于不同 split；fail-closed |
| `loader/.../host/HostInterfaceManifest.java` | 实测清单；`matches()` 绑定包名/版本/ABI/每个 APK 摘要；`switchFor()` 对未解析项抛异常 |
| `loader/.../host/ElfNotes.java` | 从 APK 内 `libchrome.so` 头部读 GNU build-id |

**真机实测（官方 Chrome 158.0.8127.107，同一份模块 APK）**：

```
CEM host-iface com.android.chrome 158.0.8127.107 (812710704) arm64-v8a \
  build=12bc2fc5eb8176410e9dff1799a0dc9304705c30; \
  webcontents.isIncognito=ZJ#133; webcontents.isDestroyed=ZJ#130
CEM object probe (...WebContentsImpl, handle=…, switch=133, java=false): \
  ok=1;stage=ok;value=0;vm=0;fn=0x74e9c83be4;… vm/direct agree
```

`switch=133` 现在**来自安装包字节码**，不是常量；`isDestroyed=ZJ#130` 是解析器新解出的第二个接口。§3.5 的两次跨版本实测与 T2 hook 结果保持一致。

**开发中暴露并修掉的四个解析器缺陷**（每个都会导致静默错误，因此都以真实 APK 回归测试锁定）：

| 缺陷 | 后果 | 修复 |
| --- | --- | --- |
| `HostDex.open()` 把 APK 当裸 dex 打开 | 全部 UNRESOLVED（文件头是 `PK` 不是 `dex`） | `openAll()` 读 zip 内 `classes*.dex` |
| MUTF-8 解码多消费一个字节 | `LJ/N;` 变成 `J/N;`，`WebContentsImpl` 类名永远匹配不上 | 只读 uleb128 量，再读字符串体 |
| `class_defs_off` 取自 0x60（实为 `class_defs_size`，偏移在 0x64） | `class_data` 全部读错位 | 分离 size/off 两个常量 |
| 只匹配 `invoke-static/range`（0x74–0x78），且 `type_list` 按 uleb128 解析 | 真实调用是 35c `invoke-static`（0x71）；参数表错位使 `ZJ` 显示成 `(BB)Z` | 覆盖 0x71/0x77；`type_list` 按 uint32 size + ushort 表解析 |

**跨构建 switch 号实测**（`tests/HostDexTest.java` 对每个真实 APK 断言，与 dexdump 独立核对）：

| 构建 | `isIncognito` | `isDestroyed` |
| --- | --- | --- |
| 官方 Chrome 158 | `ZJ#133` | `ZJ#130` |
| ChromePublic 159 | 方法不存在 → 拒绝调用 | `ZJ#128` |
| Titanium 158 | 方法不存在 → 拒绝调用 | `ZJ#132` |

同一接口在三份制品上是三个不同的数、并且 159 已删除 `isIncognito`。固定回退值在任何一份制品上都会把调用派发到另一个原生函数；这就是删除它的工程原因，而不是风格偏好。

**规则与边界**：

- 解析失败 → `switchFor()` 抛 `IllegalStateException`，probe 记录 `host_interface` gap 并返回 -1，**不再有"上次已知可用值"**；
- manifest 只在进程内有效，绑定本次安装的 APK 摘要与 build-id；换安装后必须重新解析；
- 解析一次即缓存（含失败结果）；DEX 在进程生命周期内不会改变；
- 解析器只读打开，不写回、不重定位、不加载二进制。

### 3.7 真实版本切换实验（2026-12-06，Phase 2.1–3.0 §12）

规范要求"至少一次真实的版本切换实验"。`tests/test_artifact_update.py` 对**实时 GitHub 发布源**运行真实的 `match_release()`，并把宿主版本移一位再做一次，要求结果随之改变：

```
[chrome-public] host 159.0.8154.58: 159.0.8154.58 (exact, 1 asset)
[chrome-public] host 158.0.8154.58: 158.0.8127.42 (same-milestone)
[titanium]      host 159.0.8154.58: 158.0.8127.107 (adjacent-milestone, 1 asset)
[titanium]      host 158.0.8154.58: 158.0.8127.107 (same-milestone)
```

这同时验证了两件事：

1. 匹配逻辑不是"永远返回最新版"：把宿主版本从 159 移到 158，chrome-public 选出的发布从 159.0.8154.58 变成 158.0.8127.42，等级从 exact 变成 same-milestone；
2. 版本等级与可用性判断一致：Titanium 的最新发布对 159 宿主只是 adjacent-milestone，按 §3 的引擎输入门禁不可作为引擎输入（`verify-artifacts --require-engine-input titanium-158.0.8127.107` 实测退出 1）。

离线时测试输出 SKIP 并以 0 退出（与 `tests/test_patch_application.py` 一致）；`--strict` 时离线算失败。

**没有证明的事**：这是制品侧的版本迁移。源码侧（Chromium checkout 从 159 迁到更新 tag）仍需要 Linux 构建主机与完整检出才能实测。

---

## 6. 未做的事（明确列出，2026-12-07 更新）

- ~~**未构建原生引擎**~~ —— **已构建**（§7），并已在独立冒烟宿主中完成加载与初始化（§7.5）。但引擎**尚未进入官方 Chrome 进程**：独立 .so 接入被实测否决（`libchrome.so` 0 个 C++ 导出），需要方案 B 的架构决策；且现有 adapter 均不提供引擎路径、APK 不打包引擎，运行时链路在第一道门禁就停止（见本报告开头的运行时链路复核）；
- **`install_unpacked` 已实现并编译进引擎，但未在宿主上跑过**：它调用的是上游 M159 真实的 `UnpackedInstaller::LoadFromCommandLine`（同步路径），22/22 在线契约检查通过。运行时依赖宿主/引擎内存在 `ExtensionsBrowserClient`，`cem_profile_create` 会先判空并返回 HOST_MISMATCH（引擎已按此设计）；引擎作为独立构建**不会自动拥有**该全局，因此首次加载必须附带一个 `ExtensionsBrowserClient` 绑定或替换 stub 工厂——这是方案 B 的一部分，本轮未实施。`AcceptanceHarness`（§8）已完成静态实现，能跑时会给出 PASSED/FAILED 与证据链；
- **switch 号解析只覆盖 `webcontents.isIncognito` / `webcontents.isDestroyed` 两个接口**：解析机制是通用的（任意 `J/N` mux + 调用方类/方法），但每接一个新接口都要写一条 `InterfaceSpec` 并在至少一份真实制品上实测；159 上 `isIncognito` 已被删除，说明接口集合本身也会变化；
- **`HostAdapter 2.0` 的 manifest 尚未用于引擎门禁**：manifest 已记录 APK 摘要与 build-id，但引擎加载路径（`install_unpacked`）还没有消费它；`exact` 等级制品的门禁逻辑见 `docs/ARTIFACTS.md`；
- **引擎无法以独立 .so 接入**：实测 `libchrome.so` 0 个 C++ 导出，条件 A 不成立。这不是"待做"，是"已被数据否决"，需要架构决策（`docs/NATIVE_FEASIBILITY.md` §4 方案 B）；
- **跨版本验证只完成 JNI 面**：官方 Chrome 157.0.8103.78 与 158.0.8127.107 已双双在真机上测完 `isIncognito` 的两种极性（见 §5）。这只是 JNI 面；扩展系统本身在两个构建里都不存在，所以"扩展系统跨版本可用"这一条**仍未验证**；
- ~~`install_unpacked` 的异步回调链未接（`TODO-E1`）~~ —— 已用同步的 `LoadFromCommandLine` 实现并编译进引擎（§7.3）；引擎仍需能在宿主内加载才能实证；
- 资源 `.pak` 的加载与 id 映射未实现（`TODO-R1`）；
- WebUI/Mojo/messages 注册未实现（现明确返回 UNSUPPORTED）；
- `cem_extension_registry_get` 的 handle 只是一个递增整数，尚无对应的 release API（当前没有调用方消费它）；
- T2 hook 错过了启动期的 `finishNativeInitialization` 调用（安装时机晚于调用）；它对后续新建的 activity 有效。

这些都不会被报告为已完成。

---

## 7. 原生引擎构建实录（2026-12-06 → 2026-12-07）

### 7.1 构建主机

| 项 | 值 |
|---|---|
| 主机 | 外借 Linux 构建主机，Fedora 45，16 核，30 GiB RAM，磁盘余量 247 GiB（地址与账号不入库） |
| 代码位置 | 该主机上的单一仓库副本（未在文件系统其它位置散落文件） |
| depot_tools | CIPD 引导，`bootstrap-2@3.11.8.chromium.35_bin`；`DEPOT_TOOLS_UPDATE=0` |
| GN | `buildtools/linux64/gn` 2616（4df39f484f1f） |
| 构建模式 | `use_siso = false`，普通 ninja/autoninja（本地无 RBE，`.sisoenv` 只由 Google 内部后端生成） |
| 产物 | `builds/engine/arm64-release/libcem_engine.so`，120,719,944 B，sha256 `dd0177ca7f28b109353d61d48f7fd6ce3b0e77d246a6696e8c32a8270af577ba`（2026-12-08 重编，含状态阶梯 27 符号）。旧 25 符号产物 sha256 `0bc0e2030b4e65cf730b642d7e898b6cc3e3c3c963b27387c4065968cff52643` |
| ELF build-id | 旧产物 `faaf06e5233755167e0d4b540a7ffadaf39f2735`；2026-12-08 重编后见本机 `readelf -n` 输出 |
| 编译期 build id | `CEM_ENGINE_BUILD_ID = "fa13198b7e63e04f"`（gen_build_id.py 生成） |
| 完整构建耗时 | 约 75 分钟，51285 个目标，0 个编译失败直到链接（2026-12-07 首构）；2026-12-08 增量重编 `BUILD_RC=0` |
| 机器可读记录 | `artifacts/engine-build-report.json`（源码 pin、主机事实、产物摘要、设备冒烟、限制） |

### 7.2 `gn gen` / 链接的九类修复（每一类都是实测踩出来的）

| # | 现象/断言 | 根因 | 修复 |
|---|---|---|---|
| 1 | `SDK release 28 not recognized` | M159 移除了编号 SDK，只接受 `public`（映射 SDK 37.2） | `android_sdk_release = "public"` |
| 2 | `assert(!is_android \|\| is_desktop_android)`（searchbox，经 new_tab_page 引入） | M159 把 webui 测试目标锁定在台面/平板形态；Thorium 用 `is_desktop_android_thorium` 表示"手机形态 + 桌面级扩展" | `build_engine.py` 幂等地把 searchbox/composebox 的断言放宽为 `is_desktop_android_thorium` |
| 3 | 试过 `enable_webui_ntp=false` → `assert(enable_webui_ntp)`（browser_tests→new_tab_page） | NTP 不能关；`chrome/browser/extensions:browser_tests` 依赖它 | 保持 `enable_webui_ntp = true`，改走 #2 |
| 4 | `Could not find .sisoenv` | siso 需要 Google RBE 的配置文件 | `use_siso = false` |
| 5 | GN 三元运算符语法错误 | GN 没有 `?:` | 预计算 `_cem_is_official` |
| 6 | `args.gn` 中 `dcheck_always_on` 重复 | 模板与覆盖列表重复 | `write_args()` 用 dict 去重 |
| 7 | 参考运行时资产块报 `Unknown function`（`exists()` 与 `file_exists()` 各踩一次） | **GN 2616 没有任何文件存在性函数**：`gn help exists` / `gn help file_exists` 都答 "No help" | `stage_reference_extension.py` 无条件写出 `.gni`（无夹具时写空列表），GN 无条件 `import`；`android_assets` 对空 `renaming_sources` 生成空 `group`，dep 始终有效 |
| 8 | 参考 APK 的 `gn gen` 报 `Unresolved dependencies`：`//chrome/android:validate_expectations` 需要一批 `*_validate_android_manifest` / `*_validate_proguard_config` 目标 | `chrome/android/expectations/expectations.gni` 里 `enable_manifest_verification` **漏了 `is_official_build`**（同文件上一行的 `enable_libs_and_assets_verification` 有这个条件）。非 official + arm64 + stable 时它仍为 true，而 `expected_android_manifest` 只在 official bundle 目标里传入，验证目标因此不存在 | `build_engine.py` 幂等地给该公式补上 `is_official_build &&`（`gate_manifest_verification()`，带标记、精确匹配、公式变了则只警告不猜）。参考 APK 的包名与 `android:debuggable` 本就不可能匹配官方期望清单，跳过不丢信号；对 `is_official_build=true` 的引擎构建是 no-op |
| 9 | 链接报 `mold: error: unknown command line option: -z force-bti`（`libchromium_android_linker.so`） | 上游两个开关的组合缺陷：`use_mold` 在 `!is_official_build && host linux && android && arm64` 时**默认开启**（`compiler.gni`），把链接器从 lld 换成 mold；而 `lld_branch_target_hardening`（`build/config/android/BUILD.gn`）只看 `use_lld` 就发出 `-Wl,-z,force-bti`。本树 mold 2.41.0 对该选项只报 warning，但每次链接都带 `-Wl,--fatal-warnings`，警告因而致命。Google CI 不构建这个组合 | args 层 `use_mold = false`（它是 `declare_args`，可覆盖）。`use_lld = true` 已设，三处 `use_lld \|\| use_mold` 的编译条件结果不变，只有链接命令行变化，已编译目标全部复用；BTI 加固保留。**不用** `arm_control_flow_integrity = "none"` 绕开——那会关掉 BTI |

另有一处根目标：Chromium 的根 `BUILD.gn` 没有 `group("default")`，`gn gen` 会评估其中每个目标，包括引擎不链接的测试目标。`build_engine.py` 幂等追加 `group("default") { deps = [ "//engine:cem_engine_all" ] }`，让 ninja 入口明确指向引擎。

### 7.3 链接阶段的两个真实缺陷

| 缺陷 | 现象 | 根因 | 修复 |
|---|---|---|---|
| JNI Zero 多路复用常量缺失 | `ld.lld: error: undefined symbol: jni_zero::internal::kCbnIdx_*`（数百条） | `enable_jni_multiplexing` 默认 true，`kCbnIdx_*` / class-index 表定义在 app 的 **final JNI 注册单元**里；普通 `shared_library` 不会链入它 | 引擎 `deps` 增加 `//chrome/android:libchrome__jni_registration_source_set`（复用 libchrome 的同一注册表，避免生成第二份可能不一致的常量） |
| 导出符号全为 hidden | 链接成功后 `.dynsym` 只有 427 条且全部 `UND`，0 个 `cem_*`——`dlsym` 会全部失败 | Chromium 默认 `-fvisibility=hidden`，`extern "C"` 也继承；version script 只能过滤、**不能提升** hidden 符号 | `cem_engine_api.h` 增加 `CEM_EXPORT`（`__attribute__((visibility("default")))`），声明带默认可见性，定义继承 |
| 命名空间未限定 | `error: use of undeclared identifier 'kIdSlots'` / `'ThreadIdBuffer'` | `extern "C"` 函数在全局作用域，`kIdSlots`/`ThreadIdBuffer` 在 `namespace cem` | 加 `cem::` 限定 |

修复后实测：`readelf --dyn-syms` 输出 **25 个 `FUNC GLOBAL DEFAULT` 的 `cem_*` 符号**，与 `cem_engine.map` 完全一致（`verify_exports.py` 25 符号三方一致）。包括：

```
cem_engine_abi_version / cem_engine_build_id / cem_host_bind_at_runtime / cem_host_probe
cem_engine_init / cem_engine_shutdown / cem_host_last_error
cem_profile_create / cem_profile_destroy / cem_profile_get_pref_service
cem_extension_registry_get / _get_ids / _install_unpacked / _uninstall / _set_enabled
cem_extension_action_get / _click / _popup_show / _popup_close
cem_webui_register_bindings / cem_webui_get_extension_page_url
cem_mojom_register_interfaces / cem_messages_init
cem_resource_load_pak / cem_resource_get_by_id
```

### 7.4 构建流程脚本（本地辅助，不入库）

`builds/remote/` 下的五个脚本只做编排，不改变任何源码或判定：

| 脚本 | 作用 |
|---|---|
| `bootstrap_depot_tools.sh` | 绝对路径 CIPD 引导；`DEPOT_TOOLS_UPDATE=0` |
| `sync_chromium_full.sh` | 走代理全量同步 Chromium 159（43 GiB） |
| `build_engine_remote.sh` | 探测 → 应用最小扩展补丁 → `--gen` → `--build` |
| `stage_and_rebuild2.sh` | 重推工作树后 `--gen` + `--build`（增量） |
| `push_tree.py` | 把工作树（非 git 历史）打包上传，跳过 .git/upstream/artifacts/builds |

### 7.5 真机冒烟：引擎在独立 Android 进程中加载并初始化（2026-12-08 复跑）

这是引擎第一次在真实 Android 进程里被 `dlopen`，也是第一次跑通 C ABI 的初始化/参数校验路径。宿主是 `dev.cem.smoke`，其源码与可复现构建脚本已入库（`tests/engine-smoke/`，`build_smoke_apk.py`），不再是“不入库的一次性 APK”。通过 `System.loadLibrary("engine_smoke")` 加载一个 JNI 探针，探针再 `dlopen("libcem_engine.so")` 并逐项调用。

**2026-12-08 复跑结果：断言式探针全部通过（21 项检查，0 失败）**，引擎为 Linux 主机重编的 27 符号新产物（`sha256 dd0177ca…577ba`，`build_id fa13198b7e63e04f`），日志来自真实 logcat。表后保留 2026-12-07 旧版探针的输出（只会打印、导出列表手写 25 项）作为历史证据。

2026-12-08 逐项结果（`artifacts/engine-smoke-logcat.txt`）：

| 检查 | 结果 |
|---|---|
| 设备上的引擎 sha256 | `dd0177ca7f28b109353d61d48f7fd6ce3b0e77d246a6696e8c32a8270af577ba`，与构建主机产物一致 |
| 导出解析 | **27/27**（列表由 `cem_engine.map` 生成） |
| `cem_engine_get_state()` 初始化前 | `0` = `library_loaded`（未 init 前不得声称更高） |
| `cem_engine_get_state(NULL)` | `1` = `CEM_ERR_INVALID_ARGUMENT` |
| `cem_engine_init(有效 config)` | `0` = `CEM_OK` |
| `cem_engine_get_state()` init 后 | **`2` = `cem_initialized`**（没有 Profile，故不得前进到扩展系统就绪） |
| 二次 `cem_engine_init` | `3` = `CEM_ERR_ALREADY_INITIALIZED` |
| `cem_profile_create(NULL, 0, &h)` | `1` = `CEM_ERR_INVALID_ARGUMENT` |
| `cem_engine_shutdown()` ×2 | 两次均 `0`（幂等） |
| `cem_engine_get_state()` shutdown 后 | **`0` = `library_loaded`**（不残留过期状态） |
| `bind(非空)` → `probe(alloc/free)` | `0` / `0`：已安装能力报可用 |
| `probe(post_task)` 绑定后 | `5`：仍未绑定的能力如实报缺 |
| `bind(NULL)` → `probe(alloc)` | `5`：清空确实发生（旧探针无法区分“清空”与“从未有”） |
| `probe("bogus_capability")` | `1`，`last_error` = `unknown capability: bogus_capability` |
| `filesdir_dlopen` | `ok`：`filesDir` 下的 `.so` 可执行，`extractEngine()` 设计在 targetSdk 36 成立 |

旧版探针（2026-12-07）的输出，作为历史证据保留：

| 检查 | 结果 |
|---|---|
| 设备上的引擎 sha256 | `0bc0e2030b4e65cf730b642d7e898b6cc3e3c3c963b27387c4065968cff52643`，与构建主机产物一致 |
| `dlopen` | 成功（引擎放在 APK 的 `lib/arm64/`，`apk_data_file` 标签） |
| 导出解析 | **25/25**（旧探针手写列表；现由 map 生成，当前 map 为 27 项） |
| `cem_engine_abi_version()` | `1` |
| `cem_engine_build_id()` | `fa13198b7e63e04f`（与构建期常量一致） |
| `cem_host_bind_at_runtime(NULL)` | `0`（旧探针：只证明空绑定被接受。现探针先绑非空再绑 NULL，才能证明“清空”） |
| `cem_host_probe(alloc/free/post_task/feature_enabled)` | 全部 `5` = `CEM_ERR_UNSUPPORTED`：未绑定能力如实报缺，而不是“看起来可用” |
| `cem_host_probe("bogus_capability")` | `1`，`cem_host_last_error()` = `unknown capability: bogus_capability` |
| `cem_engine_init(有效 config)` | `0` = `CEM_OK` |
| 二次 `cem_engine_init` | `3` = `CEM_ERR_ALREADY_INITIALIZED` |
| `cem_profile_create(NULL, 0, &h)` | `1` = `CEM_ERR_INVALID_ARGUMENT` |
| `cem_engine_shutdown()` | `0` = `CEM_OK` |
| `cem_engine_get_state()` | 新增，旧探针未覆盖：init 后应停在 `cem_initialized`，shutdown 后回到 `library_loaded`，真机尚未验证 |

两条 SELinux 事实（都是实测，不是推测）：

1. `/data/local/tmp` 下的 `.so` **不能**被 `untrusted_app` 执行：`avc: denied { execute } ... tcontext=u:object_r:shell_data_file:s0`，`dlopen` 报 `couldn't map ... Permission denied`。早期探针放在这里时加载失败，这就是为什么最终把库放进 APK 的 `lib/arm64/`。
2. app 私有数据目录（`/data/user/0/dev.cem.smoke/files/`）下的 `.so` **可以** `dlopen`：同一测试进程对同一引擎文件的 `filesdir_dlopen=ok`。因此 `NativeLoader.extractEngine()` 解压到 `filesDir` 再加载的设计在这台设备上可行——但尚未在官方 Chrome 进程里验证过。

**仍然没有证明的事**：引擎没有在官方 Chrome 进程里加载过；`cem_profile_create` 在真实 Profile 上会 fail-closed（引擎内无 `ExtensionsBrowserClient`）；`install_unpacked` 未在设备上执行过。冒烟宿主只是证明“产物可加载、可初始化、参数校验正确”，不是扩展功能验收。

原始日志：`artifacts/engine-smoke-logcat.txt`。

### 7.6 引擎初始化状态阶梯（已重编并在真机验证）

一个布尔量 `initialized` 无法区分“已加载但未初始化”“Chromium 运行时起了但扩展系统没起”“扩展注册了但没运行”。把 `cem_engine_init` 返回 `0` 当成“扩展在跑”正是这条阶梯要杜绝的错误。

新增 `cem_engine_state` 枚举与两个导出（`cem_engine_get_state`、`cem_engine_state_name`）。每一级只在对应条件**被观测到**时才推进，绝不由前一次调用成功推断：

| 阶梯 | 何时推进 | 依据 |
|---|---|---|
| `library_loaded` | 起始值 | 能执行到这段代码即符号可达 |
| `abi_verified` | `cem_engine_init` 内 ABI 校验通过 | 调用方 ABI 与本二进制一致 |
| `cem_initialized` | `cem_engine_init` 内拷贝完 config | CEM 包装器单例存在；**不涉及 Chromium** |
| `chromium_runtime_initialized` | `cem_profile_create` 在 UI 线程上成功 | 宿主浏览器线程及其服务是活的 |
| `extension_system_ready` | `cem_profile_create` 通过 `ExtensionsBrowserClient::Get()` 非空检查 | 宿主编译进了扩展系统 |
| `extension_registered` | `get_ids` 看到 registry 非空 | 至少一个扩展真的进了 registry |
| `extension_running` | **尚未由本 ABI 观测** | 证明 service worker/内容脚本执行需要宿主信号（渲染页、runtime message）；不由安装成功推进 |

`cem_engine_init` 只推进到 `cem_initialized`；试图让它在 init 内宣称扩展系统就绪会被 `verify_engine_ladder.py` 判为错误（这正是阶梯存在的理由）。`shutdown` 把阶梯重置回 `library_loaded`，避免调用方漏看 shutdown 后读到过期的“扩展已就绪”。

验证：`tools/build/verify_engine_ladder.py` 把这两个新函数**用 NDK 真实编译**（最小桩替代三个 Chromium 符号），并静态断言阶梯只在可观测处推进。该检查已入 `run_tests.py`。**2026-12-08 已在 Linux 主机整编生效**：新引擎（27 符号，`sha256 dd0177ca…`）在真机上验证了 `0 → 2 → 0` 的阶梯，见 §7.5；`verify_exports.py --check-so` 对新产物报 27 符号一致。

---

## 8. 扩展验收驱动（静态完成，§13 第三方扩展验收的准备）

`loader/lsposed/src/main/java/org/cem/loader/acceptance/AcceptanceHarness.java` 实现了"安装一个真实 unpacked 扩展并验证它在 registry 中"的完整静态链路：

1. 从模块 APK 的 `assets/acceptance/fixture/` 解出夹具（manifest v3 + 一个无副作用 content script）；
2. 取 `getCanonicalPath()`（`/data/user/0/...` 是 `/data/data/...` 的符号链接，引擎按规范路径哈希），用 `ExtensionIds.idForPath` **先算出 Chromium 会分配的 id**；
3. `ProfileResolver.resolveRegularProfile` 结构化解析：`ProfileManager` 的静态无参 `Profile` 工厂（158/159 实测都为 `b()Profile`，R8 后名字可变，因此按形状解析）→ 确认 `Profile` 实现 `BrowserContextHandle` → 调接口的 `()J` 访问器拿 host `BrowserContext*`；
4. `NativeLoader.installUnpackedExtension(ptr, path)` → `NativeLoader.listExtensions(ptr)`，要求预算出的 id 出现在列表里；
5. 输出一行 `CEM ACCEPTANCE PASSED/FAILED: stage=... evidence=...`。

默认不运行：只有 `setprop debug.cem.acceptance 1` 才启用，且必须在引擎 `load()` 成功之后由 `BrowserProcessHook` 触发。这样验收永远不会在用户设备上自行写扩展，也不可能对着一个从未初始化的引擎报告结果。

**本轮同时修复的解析器缺陷**（静态验收的前提）：

| 缺陷 | 现象 | 根因 | 修复 |
|---|---|---|---|
| `HostDex.methodsOf` 丢弃所有零参方法 | `Profile` 只列出 3 个方法（缺 `a()J`、`isOffTheRecord()` 等），`ProfileManager.b()` 也不可见 | `proto_id.params_off == 0` 表示"无参数"，旧代码把它当偏移读 `data[0]`（dex 魔数），解出非法 count 返回 null | 显式判断 `paramsOff == 0` 返回 `"()" + ret`；`tests/HostDexTest.java` 增加跨 dex 聚合断言（158 与 ChromePublic 159 两份真实 APK 上） |
| `HostDex` 无接口/访问标志信息 | 验收驱动无法在结构上区分静态工厂与实例访问器 | 只解析了 method_ids | 新增 `interfacesOf()`（`class_def.interfaces_off`）与 `declaredMethods()`（`class_data` + access flags）；实测 158 与 ChromePublic 159 都能解析出 `Profile implements BrowserContextHandle` 和 `ProfileManager.b()Profile`（`access=0x9`，static） |

静态验证命令（无需设备）：

```
javac -d out .../HostDex.java tests/HostDexTest.java
java -cp out HostDexTest artifacts/chrome-apks/base.apk artifacts/chrome-apks/split_chrome.apk \
     artifacts/prebuilt/chrome-public-159.0.8154.58/ChromePublic_arm64.apk
# 输出: [split_chrome.apk] isIncognito=ZJ#133 isDestroyed=ZJ#130 (313 J/N methods)
#       [ChromePublic_arm64.apk] isIncognito=ZJ#-1 isDestroyed=ZJ#128 (337 J/N methods)
#       OK
```

括号里的数是**该文件内**的 J/N 方法数，与 `artifacts.lock` 的 `measured.jn_methods` 口径不同：lock 的 340 是整个 `base.apk`（158）的数，337 对应 `ChromePublic_arm64.apk`（159）；`split_chrome.apk` 只是分片，313 不是全量。`HostDexTest` 现在对传入的 `base.apk`/`ChromePublic_arm64.apk` 同时断言 lock 里的计数，所以两个口径都成为可执行事实。

---

## 9. 离线完成 / 待真机（2026-12-08）

手机已断开。本轮在没有设备的情况下完成了源码、工具与静态验证；下表把"已落地"与"必须上机/上 Linux 主机才能继续"分开，避免把"代码写了"读成"功能验证过"。

### 9.1 本轮已落地（本地可验证）

| 项 | 产物 | 验证方式 |
|---|---|---|
| HostDex `const/4` vs `const/high16` 解码、35c/3rc 参数计数 | `HostDex.java` | `tests/HostDexTest.java`：21 条合成 dex 断言 + 4 份真实 APK |
| 引擎清单与原子替换 | `EngineManifest.java`、`NativeLoader.extractEngine` | `tests/EngineManifestTest.java`（JVM 上跑篡改/截断/路径穿越） |
| 载荷报告键名一致性 | `NativeLoader.verifyEngineIdentity` 读 `engine_build` | `run_tests.py` 的 `report key contract` 静态断言 |
| 初始化状态阶梯 | `cem_engine_api.h`/`.cc`/`.map`/`EngineExports.json` | `verify_engine_ladder.py` 用 NDK 真实编译新函数 + 断言推进位置 |
| 冒烟宿主入库、断言化、真实路径 | `tests/engine-smoke/` | `build_smoke_apk.py` 本地完整构建并 apksigner verify：`smoke-signed.apk` 115.2 MiB |
| 参考运行时引导补丁 | `apply_reference_runtime_patch.py`、`stage_reference_extension.py` | 在真实 159 树上应用/回退往返一致；`verify_reference_bootstrap.py` 编译注入的 Java + 断言调用点在 `initCommandLine` 之后 |
| Thorium 最小扩展栈 | 已在本地 159 树应用 10 个补丁 | `apply_patches.py --probe` 10/10 ready，`--apply` 成功 |

`python tests/run_tests.py`：**0 failure**；`python tools/build/build_module.py --debug` 构建并验签成功。

### 9.2 Linux 主机（2026-12-08 已完成 1–3）

1. `builds/remote/build_engine_remote.sh` 在构建主机跑通：probe 10/10 → apply 10/10 → stage 夹具 → 引导补丁 → `gn gen` 成功 → `autoninja cem_engine_all` 成功（`BUILD_RC=0`）。产物 `libcem_engine.so` 120,719,944 B，`sha256 dd0177ca…577ba`。
   注意：该脚本只构建**引擎 .so**（`//engine:cem_engine_all`），不构建完整 Chrome APK。参考运行时 APK（`chrome_public_apk`，带扩展系统与引导补丁）需另行 `autoninja -C out/arm64 chrome_public_apk`，与引擎产物同源但目标不同。
2. `gen_engine_manifest.py` 生成 `engine/manifest.properties`（`build_id fa13198b7e63e04f`），`build_module.py --debug` 打包带引擎的模块 APK 115.5 MiB，APK 内引擎哈希与清单逐字节一致。
3. `verify_exports.py --check-so` 对新产物报 27 符号一致。

本轮 `gn gen` 暴露并修复了三处：补丁栈幂等（见 §7.2 #7）、GN 无文件存在性函数（同条），以及参考 APK 上 `enable_manifest_verification` 缺少 `is_official_build` 条件导致的悬空依赖（§7.2 #8）。

### 9.3 真机（2026-12-08 已完成 1–2；2026-12-09 已完成 3–4）

1. **已完成**：新 smoke APK 安装运行，21 项断言全 `ok`，`CEM-SMOKE RESULT: PASS`，含 27/27 导出、`state_before_init=0` / `state_after_init=2` / `state_after_shutdown=0`、先绑非空再绑 NULL 的 `probe(alloc)=5`、`filesdir_dlopen=ok`（逐项见 §7.5）。
2. **已完成**：`artifacts/engine-smoke-logcat.txt` 已替换为本次真实 logcat（26 行，未手写）。
3. **已完成（2026-12-09）**：参考运行时 APK 构建成功
   （`build_engine.py --target chrome_public_apk --args-template
   engine/configs/cem_reference_apk.args.gn --out-name reference-apk-arm64 -j6 -l8`，
   `BUILD_RC=0`）。产物 `Thorium_Public_arm64.apk`，373,245,989 B，
   sha256 `414e30f44f893ce3dc5dfdd5e764dc9ff60f4c91841d2ac4b11220d159b6c3ad`。
   已验证：包名 `org.cem.reference`、版本 `159.0.8154.58`、
   `android:debuggable=true`、`assets/cem-reference/extensions/hello/`
   三个文件齐全、`classes.dex` 含 bootstrap 字符串。构建过程见 §7.2 #9
   （mold 修复）与并发上限（`-j6 -l8`，一次内存耗尽后的强制重启）。
4. **已完成（2026-12-09）**：参考运行时验收在真机跑通 **Seeded** 级
   （`tests/reference-acceptance/run_acceptance.py`）：
   ```
   [OK] flags written via run-as (2 switch line(s))
   [OK] org.cem.reference/ChromeTabbedActivity is resumed
   [OK] bootstrap appended 3 switch(es)
   [OK] switch count covers the flags file (2 line(s)) plus at least one --load-extension
   [OK] chromium did not log 'Extensions are disabled'
   [OK] org.cem.reference is still running after the evidence was read
   ```
   设备上的旁证：`files/cem/extensions/hello/` 下有从 APK 资产解出的
   `manifest.json`/`background.js`/`content.js`，flags 文件两行内容正确。
   原始日志 `artifacts/reference-acceptance-logcat.txt`（2026-12-09 20:39
   本次重跑直接由 `adb logcat -d -s cr_CEM` 落盘，2 行，未手工整理）。

   **三个实测缺陷**（都在验收脚本，不是产品代码）：
   - logcat tag 是 `cr_CEM` 而非 `CEM`（`org.chromium.base.Log` 加 `cr_`
     前缀）。按 `CEM` 过滤匹配不到任何东西，把正常工作的 bootstrap 读成
     "从未运行"。这是本轮最危险的假阴性。
   - `run-as` 写入必须走 `/data/data/<pkg>` 真实路径；`/data/user/0/<pkg>`
     是符号链接，`runas_app` 域经符号链接重定向写入返回 EACCES，而失败信息
     伪装成 debuggable APK 回归。
   - bootstrap 在 `attachBaseContext` 中每进程只跑一次；进程已存在时
     `am start` 不会重跑它，`logcat -c` 又刚清空，于是正常构建被读成没跑。
     启动前必须 `am force-stop` 保证冷启动。

   **边界不变**：以上只证明 `--load-extension` 被追加到一个真实存在的浏览器
   窗口。**扩展是否进入 registry、内容脚本是否执行，仍未被声称**——那需要
   宿主侧信号，`run_acceptance.py` 不提供。

   **本轮审计（5 个假设逐条对真实树核查，4 成立 1 破）**：
   - `--load-extension` 仍被 `extension_service.cc` 消费、品牌门对本构建不触发（成立）；
   - `android_assets` 的 destination 是相对 `assets/` 的 zip 路径，不能再带 `assets/` 前缀（成立）；
   - bootstrap 在 `attachBaseContext` 中 `initCommandLine` 之后追加，早于 native 库加载与 FeatureList 快照，时序足够（成立）；
   - `is_desktop_android_thorium=true` 下扩展系统确实被编译并创建，`ENABLE_EXTENSIONS=false` 不等于扩展系统关闭（成立）；
   - 夹具是合法 MV3，所用 API/权限在 desktop_android 上可用（成立）。
   - **破**：全新安装首次启动会进入 FRE，`AsyncInitializationActivity` 中止目标 Activity——进程与 bootstrap 行都在，但浏览器窗口从未出现，`--load-extension` 从未被读取。这正是"日志显示了却没测到任何东西"的假阳性。修复：flags 文件增加 `--disable-fre`（`checkIfFirstRunIsNecessary()` 的第一个判定），并把启动判据从"pid 存在"改为"`ChromeTabbedActivity` 已 resumed"；证据评估同时检查开关数与 `Extensions are disabled` 负信号。

**边界不变**：上述任何一步失败都按失败记录，不使用"代码已写好"代替设备实测；`extension_running` 在拿到宿主信号前不会被任何一方声称。
