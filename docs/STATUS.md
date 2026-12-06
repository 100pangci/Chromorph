# CEM 2.0 状态报告

**日期**：2026-12-06
**目标宿主**：`com.android.chrome` 159.0.8154.58（锁定）
**实测宿主**：**`com.android.chrome` 158.0.8127.107**（实测设备，Android 17/SDK 37）
**Chromium**：`159.0.8154.58` @ `dddaafb376caed960222ec039fe068737c3bb2db`

> 设备上的 Chrome 是 158，锁定的检查树是 159。两者在扩展编译开关上结论一致；具体类名/方法名保留情况以 158 实测为准。这是已记录的不一致。

本报告只记录**已经发生并被验证**的事实。未完成项明确标注，不以推测代替。

---

## 1. 阶段完成度

| 阶段 | 内容 | 状态 | 证据 |
|---|---|---|---|
| Phase 1 | Upstream Import | **完成** | `upstream.lock`、四个 checkout 全部 pin 到真实 commit、`verify_upstream` 15/15 |
| Phase 2 | Native Engine Baseline | **阻塞** | 需要 Linux 构建主机（见 §5）。独立 .so 形态另被实测否决（§4） |
| Phase 3 | Host Integration | **真机验证通过** | loader 真实 dlopen、真实 JNI 探测、12 个 hook 真实安装并触发 |
| Phase 4 | Native Runtime Bootstrap | **部分成立（2026-12-06 修正）** | C++ 面仍否决：0 个 C++ 导出。**JNI 面成立**：经 `J/N` mux 入口读到了真实 `WebContentsImpl` 的 `isIncognito`，普通页 `false`、隐身页 `true`，VM 调用与直接指针调用一致。见 §3.5 |
| Phase 5 | Chrome Integration | **不可能以独立 .so 形态** | 需架构决策（见 `docs/NATIVE_FEASIBILITY.md` §4 方案 B） |
| Phase 6 | Upstream Update Verification | **工具就绪** | `gen_lock.py` 可执行一次版本迁移 |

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
| `patches/vendor/thorium/*.patch` | 165 个 Thorium 补丁（含扩展相关 11 个），逐个 sha256 见 MANIFEST |
| `patches/vendor/thorium/series.txt` | Thorium 官方 165 条序列 |
| `patches/android-extensions/thorium-android-full.stack.json` | 165 条 |
| `patches/android-extensions/cem-minimal-extensions.stack.json` | 10 条，引擎所需最小集 |
| `patches/vendor/MANIFEST.json` | 逐文件摘要 |

**真实补丁应用测试**：`tests/test_patch_application.py` 从 gitiles 抓取 Chromium 159 真实文件，应用真实 Thorium hunk，验证 token 插入与字节级还原。2/2 通过（tool=gnu-patch）。

> 本轮修正：`--revert` 曾按正序回退（后一个补丁依赖前一个，正序必然失败），已改为逆序；`--check` 曾对脏树也返回 0，现已校验 journal 与实际树状态一致。

### 2.3 构建工具链（Windows 侧）

| 工具 | 结果 |
|---|---|
| `build_loader_native.py` | **真实编译**（`llvm-strip --strip-unneeded`）：`libcem_loader.so` 350,080 B（arm64-v8a）、207,312 B（armeabi-v7a），各导出 5 个 JNI 符号 |
| `build_module.py` | **构建成功**：APK 348,851 B（2026-12-06 构建），含两个 ABI 的 `libcem_loader.so` 与 arm64 诊断用 `libcem_host_probe.so`，apksigner 验签通过 |
| `verify_exports.py` | 25 个符号三方一致（map / header / JSON） |
| `verify_jni.py` | 5 个 JNI 入口，按 Java 路径推导完整前缀比对 |
| `verify_mangling.py` | 18 个 mangled 名字经 `llvm-cxxfilt` 逐条验证 |
| `api_contract.py` | **在线 18/18** 引擎调用的上游 API 在 Chromium 159 头文件中确认 |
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

## 4. Phase 2 阻塞项

| 要求 | 当前 | 说明 |
|---|---|---|
| Linux x86_64 主机 | 无（Windows） | Chromium Android 构建不支持 Windows 宿主 |
| depot_tools / gclient / GN / Ninja | 未安装 | Windows 上可装但无法构建 Android target |
| 磁盘 | ~120 GiB 可用 | 满足 |
| 内存 | 建议 ≥64 GiB | 本机 31.7 GiB，偏低但可尝试增量构建 |

`build_engine.py --check-host` 不满足时报错并打印 Linux 侧命令，不伪造构建产物。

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

**生命周期边界（这是最硬的限制）**：宿主的存活登记表 `GetAllocatedWebContentsAndroids()` 是文件级 `static`，无导出符号，原生侧无法查询。规则只能是"弱引用持有 Java 对象；弱引用清空后停止使用 `long` 句柄"。测得 `lifetime=wired(strong-ref-kept)`，死亡转换未被强制触发（探针不拥有标签页）。

**跨版本实测（2026-12-06 补完）**：官方 Chrome 157.0.8103.78 与 158.0.8127.107 两个 arm64 构建都在同一台真机上测到同一结论——方法名 `isIncognito` 未被混淆，`J/N.ZJ` switch 号为 133，ArtMethod 第 2 个字即 VM 注册的函数指针，且该指针落在 `base.apk` 支撑的可执行映射内。157 上同一次探测同时观察到两种极性（普通标签页 `java=0/value=0`、无痕标签页 `java=1/value=1`），两条记录的函数指针同为 `0x74e9b24e74`，VM 调用与直接调用结果一致。因此 JNI 面在两个官方构建之间没有任何需要改代码的变化。

**测量过程中暴露并修掉的调度缺陷**：30 秒启动窗口在 157 上差 1 秒错过无痕标签页（16:02:26 开标签，末次尝试 16:02:25）。原打算兜底的定时 watch 又被错误地挂在 `settled`（T2 activity hook 安装成功）上，而 157 的 T2 找不到 `finishNativeInitialization`，`settled` 恒为 false，watch 从未启动。探针只依赖 `split_chrome.apk` 里的 `WebContentsImpl` 与 `J/N`，与 activity hook 无关，因此条件已解耦；证据也改为按极性分别累积，避免"只看到普通页"的探测覆盖"只看到无痕页"的探测。

**没有证明的事**：不证明能接入纯 C++ 组件（仍 0 导出），不证明引擎可初始化。跨版本可用性现在**只覆盖 JNI 面**（方法名、switch 号、ArtMethod 字索引、调用约定），不覆盖扩展系统——宿主根本没有扩展系统的 JNI 入口。

---

## 6. 未做的事（明确列出）

- **未构建原生引擎**（需要 Linux 构建主机）；
- **引擎无法以独立 .so 接入**：实测 `libchrome.so` 0 个 C++ 导出，条件 A 不成立。这不是"待做"，是"已被数据否决"，需要架构决策（`docs/NATIVE_FEASIBILITY.md` §4 方案 B）；
- **跨版本验证只完成 JNI 面**：官方 Chrome 157.0.8103.78 与 158.0.8127.107 已双双在真机上测完 `isIncognito` 的两种极性（见 §5）。这只是 JNI 面；扩展系统本身在两个构建里都不存在，所以"扩展系统跨版本可用"这一条**仍未验证**；
- 未验证任何扩展的实际加载（因为引擎无法加载）；
- `install_unpacked` 的异步回调链未接（`TODO-E1`）；
- 资源 `.pak` 的加载与 id 映射未实现（`TODO-R1`）；
- WebUI/Mojo/messages 注册未实现（现明确返回 UNSUPPORTED）；
- `cem_extension_registry_get` 的 handle 只是一个递增整数，尚无对应的 release API（当前没有调用方消费它）；
- T2 hook 错过了启动期的 `finishNativeInitialization` 调用（安装时机晚于调用）；它对后续新建的 activity 有效。

这些都不会被报告为已完成。
