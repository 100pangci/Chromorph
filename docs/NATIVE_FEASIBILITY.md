# Native 可行性判定

> **历史基线（2026-12-18 标注）**：本文主要是 Phase 2–5（2026-12-06 至 12-09）的路线判定与实测记录；除明确标注为后续更新的句子外，关于“生产 IPC/宿主嫁接尚未实现”“官方 Chrome 尚无扩展能力”等表述均指当时状态。当前生产形态是独立扩展运行时 `org.chromorph.extension_runtime` + 鉴权 IPC，Phase 8 的真机结论见[STATUS](STATUS.md)、[兼容性矩阵](COMPATIBILITY.md)与[Phase 8 架构](architecture/phase8-extension-runtime.md)。本文对独立 `.so` / C++ 导出 / JNI 面的否决与边界仍然有效。

本文回答项目最关键的问题：**原生扩展引擎能否作为独立共享库接入官方 Chrome？**

结论必须由证据支撑，而不是由愿望支撑。下面先给出判定方法，再列出当前已知的证据与缺口。

---

## 1. 判定方法

### 1.1 三个必须同时成立的条件

引擎作为 `libcem_engine.so` 被宿主进程 `dlopen`，需要：

| # | 条件 | 判据 |
|---|---|---|
| A | 宿主导出引擎所需的 C++ 符号 | `llvm-readelf --dyn-syms libmonochrome.so` 中能找到，且类型/签名匹配 |
| B | 引擎与宿主使用同一套运行时 | 同一分配器、同一 `base::` 单例、同一 Mojo 实现、同一 V8 snapshot |
| C | 引擎不会重复初始化宿主已有的全局状态 | 引擎不构造 `BrowserProcess`、不重建 `FeatureList`、不重复注册 Mojo |

任何一条不成立，"独立共享库"路线即不可行，必须改用别的形态（见第 4 节）。

### 1.2 为什么 A 大概率不成立

官方 Chrome 发布构建使用：

- **ThinLTO**：跨编译单元内联后，大量函数不再作为独立符号存在；
- **`--gc-sections` + version script**：未列入导出表的符号被剥离；
- **`symbol_level=0`**（发布配置）：调试符号不保留；
- **hidden visibility**：Chromium 的 `//build/config` 默认把非 `BASE_EXPORT` 符号设为 hidden。

结果是：`base::CommandLine::ForCurrentProcess()`、`extensions::ExtensionRegistry::Get()` 这类函数在 `libmonochrome.so` 中**通常不存在**。

这不是可以通过"找到偏移量再调用"绕过的问题：

- 偏移量在每次 Chrome 更新后变化；
- 内联后的函数没有稳定入口；
- 强制调用未导出地址属于未定义行为，且会破坏 CFI。

`loader/native/host_symbols.cpp` 的设计因此是：**只尝试 `dlsym`，找不到就记录缺口**。代码中没有任何"硬编码地址"分支，这是刻意的。

### 1.3 条件 B 的具体含义

即使符号存在，引擎也不能安全使用它，除非：

- **分配器一致**：引擎 `new` 出来的对象若由宿主 `delete`，必须走同一个 `operator new/delete`。Android 上 `libc++_shared` 通常由进程级共享，这一条较可能成立。
- **单例一致**：`base::FeatureList::GetInstance()` 返回的必须是宿主那一个。引擎若自带一份 `base`，会得到第二个实例，导致字段试验状态不一致。
- **Mojo 一致**：接口注册表是进程级的，两套 Mojo 会互相看不到对方的接口。
- **V8 snapshot 一致**：引擎与宿主必须使用同一份 snapshot，否则 V8 堆损坏。

**推论**：引擎不能"自带一份 base"，必须链接宿主的那一份。而宿主的那一份没有导出，于是回到条件 A。

---

## 2. 当前证据（2026-12-06 已实测）

### 2.1 条件 A 已测：不成立

实测设备上的 `com.android.chrome` **158.0.8127.107** 的 `lib/arm64-v8a/libchrome.so`：

| 项 | 实测值 |
|---|---|
| 大小 | 207,227,464 字节 |
| SHA-256 | `538a21c5d15e5c21ee99b760d2482217c37e445799001a63b1914c731b3e301f` |
| build-id | `12bc2fc5eb8176410e9dff1799a0dc9304705c30` |
| 已定义动态符号 | **353**（`Java_*` 350 + C 辅助 3） |
| 已定义 C++ mangled 符号 | **0** |
| `.symtab` / `.strtab` | 不存在 |

引擎所需的三个代表符号全部 ABSENT。**条件 A 由实测 ELF 否决。**

真机运行时探测独立复现：`native probe: 0/13 resolved; host is missing 4/4 required symbols`。

### 2.2 条件 B/C 无需再测

条件 A 不成立时，B（同一运行时）和 C（不重复初始化）不可能满足——没有可绑定的符号就没有共享运行时。验证顺序到此为止，符合"任一必需符号缺失即停止"的原则。

### 2.2.1 修正：条件 A 的结论只适用于「C++ 符号」，不适用于「JNI 面」

上面 1.1 把条件 A 写成"宿主导出引擎所需的 C++ 符号"，2.1 实测的也是 C++ 符号。这个结论正确，但**不能外推成"原生嫁接整体不可行"**：宿主导出的 350 个 `Java_*` 入口本身就是一份稳定、可用、由 VM 注册的原生 API。第一轮把"无 C++ 导出"读成"无原生入口"，是判定范围的错误，不是证据的错误。

**真机实测（实测设备，2026-12-06，Chrome 158.0.8127.107）**：

| 步骤 | 结果 |
|---|---|
| `dlsym(RTLD_DEFAULT, "Java_J_N_ZJ")` | 失败。模块库在 LSPosed 的独立 linker namespace（`clns-10`），看不到宿主的对象 |
| `/proc/<pid>/maps` 查 `libchrome.so` | 无该名称的映射；浏览器进程有一段 193 MiB 的 `r-xp`，来源是 `base.apk` |
| `dl_iterate_phdr` 的对象名 | 只有系统库 |
| `GetStaticMethodID(J/N, "ZJ", "(IJ)Z")` | **成功**。VM 解析描述符，签名不符会返回 null，因此这一步本身校验了 mux 名与签名一致 |
| `CallStaticBooleanMethod(J/N.ZJ, switch=133, handle)` | 成功，返回 `false`（普通标签页） |
| 读 ArtMethod 第 2 个字得到注册函数指针 | `0x77453f6be4`，落在宿主可执行映射 `0x773e081000-0x774a1b4000` 内 |
| 直接调用该指针 | 返回 `false`，与 VM 中介调用一致 |
| 隐身标签页同一调用 | Java `true`、VM `true`、直接指针 `true`，函数指针相同 |

结论升级为：

- **对象访问**：成立。原生代码可以用宿主自己产出的 `long` 句柄读到真实对象的状态。
- **ABI**：成立。mux 名 + 描述符由 VM 按本次构建校验；函数指针是从 VM 的注册表读出的，不是从 orderfile 或 `.eh_frame_hdr` 推断的。
- **生命周期**：**部分成立，且这是目前最硬的边界**。158 宿主的存活登记表 `GetAllocatedWebContentsAndroids()` 是函数内 `static base::NoDestructor<std::unordered_set<...>>`（不是文件级），无导出符号；`~WebContentsAndroid()` 会从表中移除。159 源码树中该登记表已被删除，因此原生侧无论用哪个版本都无法独立判断句柄是否仍有效，安全规则只能是"弱引用持有 Java 对象，弱引用清空后停止使用句柄"。
- **仍不成立**：任何**非 JNI**（纯 C++）宿主组件仍无导出。扩展系统若要通过 C++ 直接接入 `Profile`/`ExtensionRegistry`，条件 A 依旧否决，1.1-1.3 的推理不受影响。

这就是"路线 A2（版本化原生接口移植）"与"路线 A（直接复用宿主 C++ 组件）"的分界：**JNI 面可复用，C++ 面不可复用**。

### 2.3 其余证据

| 证据 | 来源 | 结论 |
|---|---|---|
| `enable_extensions_core=false`（手机 Android） | `extensions/buildflags/buildflags.gni` | 宿主不含扩展系统 |
| `is_desktop_android` 默认 `false` | `build/config/chrome_build.gni:37` | Android 上扩展开关只能显式 opt-in；官方 Chrome 构建用的是默认值（已由 157/158 的 dex 实测确认无扩展类） |
| GN 闭包 183 个目标 | `tools/analysis/extensions_closure.py` | **175 个 ENGINE_ONLY，2 个可复用（都只是 URL-override shim 的两半）**；动态符号表 0 个扩展 JNI 入口 |
| `ExtensionUi` 接口"始终编译" | 源码注释 | **158 实测中被 R8 剥离，该 seam 不可用** |
| stub 工厂目标存在 | `*/stub/BUILD.gn` | 上游预留替换点，但 158 产物中不存在 |
| Thorium 用独立开关实现手机+扩展 | `android-extensions-support.patch` | 唯一已知的可行构建形态 |
| 引擎构建产物 | **已构建**（Fedora 45 主机；2026-12-08 重编生效；见 STATUS §7） | `libcem_engine.so`，27 个导出（含状态阶梯），sha256 `dd0177ca…577ba`（STATUS §7.1、§7.5）；首次 25 符号产物的 build-id `faaf06e5233755167e0d4b540a7ffadaf39f2735` 仅作历史记录 |

**任务 5 的分类结果（实测，`python tools/analysis/extensions_closure.py --check` 锁定）**：

| 类别 | 数量 | 依据 |
|---|---|---|
| 可复用宿主组件 | **2**（同一组件的 Java 与 C++ 两半） | `chrome/browser/android/extensions` 的 `:java` 与 `:android`：URL-override shim，其 `android_library("java")` 不在任何扩展门控内。宿主 dex 中有 `ExtensionsUrlOverrideRegistryManager`（157、158 均已实测），没有它的 `Factory`。它**不提供** `ExtensionRegistry`、不加载扩展、不是扩展 API |
| 排除的测试目标 | 33 | `testonly = true` 与 `*_test(s)`/`test_support` 目标从不随 APK 发布，不计入分类 |
| 必须单独引擎构建 | **175** | 178 个目标被扩展门控（`enable_extensions_core` / `enable_extensions` / `enable_platform_apps` / `!is_android` 等），另有 4 个未门控但宿主中无任何证据 |
| 构建期生成，不入 APK | **6** | `generate_jni` / `grit` 目标，不参与“是否存在”的判定 |
| 需适配层适配 | **0** | 没有可供适配的宿主扩展接口 |
| ABI 或生命周期冲突 | **5 项设施** | PartitionAlloc、`base::FeatureList`、Mojo 注册表、V8 snapshot、`BrowserProcess`/`Profile` 生命周期 |

这五项冲突是"设施"而不是"目标"：即使把 175 个目标编进引擎，只要引擎与宿主在同一进程内各自持有一套上述设施，二者就必然互相破坏。这正是路线 B（独立进程 + IPC）存在的原因，也是路线 A2 无法替代路线 B 的原因——A2 只能调用宿主已有的 JNI 方法，而宿主根本没有扩展方法可调。

**GN 依赖细化（2026-12-06 修正）**：上述 183 目标之外的依赖边统计此前一直为空，原因是 `extensions_closure.py` 在剥离字符串**之后**才用正则找 `"//…"`，而剥离会把引号内容换成空格。修正后从真实 BUILD.gn 收集到的外部依赖边（前 12 名）：

| 依赖 | 引用次数 |
|---|---|
| `//base` | 189 |
| `//extensions/buildflags/buildflags.gni` | 141 |
| `//extensions/common` | 114 |
| `//content/public/browser` | 104 |
| `//extensions/browser` | 85 |
| `//extensions/common/api` | 79 |
| `//extensions/browser:browser_sources` | 67 |
| `//chrome/common/extensions/api` | 58 |
| `//chrome/browser/extensions` | 56 |
| `//chrome/browser/profiles:profile` | 48 |
| `//url` | 42 |
| `//build:chromeos_buildflags` | 39 |

依赖面的含义很直接：扩展闭包的第一大依赖是 `//base`、`//content/public/browser` 与 `//extensions/*` 本身——即各家都持有一份的基础设施与扩展实现，而不是某个可以单独复用的插件式组件。这与"5 项进程级冲突"是同一结论的两种写法。完整列表见 `artifacts/extensions-closure.json` 的 `top_external_deps`。

---

## 3. 分阶段验证计划

### 阶段 1：宿主符号实测（真机 APK，无需构建）

```bash
python tools/analysis/device_probe.py --pull-dir artifacts/chrome-apks
python tools/analysis/host_matrix.py --apk artifacts/chrome-apks/base.apk \
    --json artifacts/host-matrix.json
```

产物中的 `native[].missing` 就是条件 A 的答案。

判定：

- 若 `base::` / `extensions::` 符号缺失 → 独立共享库路线**不可行**，转阶段 2；
- 若意外齐全 → 仍需阶段 2 验证条件 B/C。

### 阶段 2：引擎构建与导出核对（Linux 主机）

```bash
python chromorph.py apply-patches -- --apply --stack cem-minimal-extensions
python chromorph.py build-engine -- --build --abi arm64
python tools/build/verify_exports.py --check-so builds/engine/arm64-release/libcem_engine.so
```

这一步产出的是**参考引擎**——一个完整的、带扩展系统的 Android Chromium。它证明"引擎本身是完整的"，但不证明"能塞进官方 Chrome"。

**已执行（2026-12-07）**：完整 Chromium 159 源码树（43 GiB）+ 10 个最小扩展补丁 + `gn gen` 成功 + `libcem_engine.so` 链接成功。产物：120,719,944 B，arm64，GNU build-id `faaf06e5233755167e0d4b540a7ffadaf39f2735`，`readelf --dyn-syms` 显示 25 个 `FUNC GLOBAL DEFAULT` 的 `cem_*` 导出，与 `cem_engine.map` 完全一致。构建过程与六类 GN 修复、两个链接缺陷见 `docs/STATUS.md` §7。阶段 3 仍未进行：独立 .so 路线已被阶段 1 否决。

### 阶段 3：进程内加载实验

只在阶段 1 的结论允许时进行：

1. 模块 `dlopen("libcem_engine.so")`；
2. 引擎 `dlsym` 宿主符号；
3. 统计成功/失败数，写入 `artifacts/engine-bind-report.json`；
4. **任一必需符号缺失即卸载并停止**，不做降级尝试。

---

## 4. 独立共享库不可行之后（实测数据已到位，需要明确取舍）

实测已确认条件 A 不成立。按侵入性从低到高：

| 方案 | 做法 | 代价 | 状态 |
|---|---|---|---|
| **A. 复用宿主 C++ 组件** | 引擎 `dlsym` 宿主的 `base::`/`extensions::` 符号并直接构造 | 无 C++ 导出，实测 0 个；不可行 | **实测否决**（2.1） |
| **A2. 版本化 JNI 接口移植** | 只经 `J/N` mux 入口调用宿主的 JNI 层；对象句柄由宿主产生，函数指针从 VM 注册表读取 | 受限于宿主已经暴露的 JNI 方法；纯 C++ 能力（扩展注册、Mojo、Profile 内部）无法触及；每版本需重新核对 mux 名、switch 号与描述符 | **已验证到对象访问 + 双极性一致**（2.2.1）；覆盖面受 JNI 面限制 |
| **B. 独立扩展运行时 + IPC + 宿主嫁接** | 扩展系统在独立运行时（参考 APK / 引擎）内完整运行；官方 Chrome 只提供浏览、账户、同步与宿主执行面；两者之间只传序列化数据与逻辑 id | 需实现生产 IPC、宿主状态同步与 CDP/宿主 UI 执行层；工作量大，但不重写扩展 API 语义 | **Phase 5.0 已采纳为正式架构**；参考运行时真机跑到 Running 级。Phase 6–8 后续已实现生产 IPC 与宿主嫁接（Phase 8 生产运行时、Loader、扩展菜单/Popup/管理页、隔离内容脚本与本地 CRX 安装）；早期 Phase 5 的“尚未实现”保留为历史。当前边界与限制见[Phase 8 架构](architecture/phase8-extension-runtime.md) |
| **C. 仅 Java 层嫁接** | 不注入 C++，把扩展 UI 指向独立扩展宿主进程 | 扩展 API 大量不适用；能力残缺 | 中，但达不到验收标准 |
| **D. 依赖未导出符号** | `dlsym` 失败后按偏移调用 | 每次更新失效；UB；破坏 CFI | **禁止** |
| **E. 宿主侧 shim 注入** | 用 LSPosed 改写宿主 PLT/GOT 指向引擎实现 | 需要精确的宿主导出表；R8/LTO 下不稳定 | 高风险，且接近方案 D 的边界 |

**A2 的准确含义**（避免被读成"40% 的 B"）：A2 不是"移植入口点"，扩展系统若真正运行，仍需要 browser 侧的实现。宿主 JNI 面里恰好包含扩展相关的入口吗？目前实测的答案是**没有**——`ExtensionUi` 系列类在 158 产物中被 R8 剥离（见 2.3）。所以 A2 能支撑的是"读取与操作宿主已经存在的对象"，不能凭空造出扩展系统。它的正确用途是**嫁接层的对象访问与状态同步**，不是替代路线 B 的引擎内核。

当前代码的行为是正确的：记录缺口、拒绝注入、不伪造。选择 B 需要一次架构决策，且工作量远大于已完成的宿主集成层。**这是 Phase 5 当时的结论；Phase 5–8 已完成该架构决策并实现独立扩展运行时、鉴权 IPC 与宿主嫁接，当前缺口不再是“未实现 IPC”，而是 Phase 8 文档记录的第三方兼容、跨进程框架、DNR 范围与运行时错配边界。**

**已具备的证据基础**：`docs/HOST_MATRIX.md` 记录了全部实测数值；`artifacts/elf-evidence.json` 与 `artifacts/hook-points.md` 是可复现的原始证据。在这些基础上做方案取舍，是数据驱动，不是猜测。

---

## 5. 与项目验收词表的关系

项目要求区分：已构建 / 已加载 / 已初始化 / 已运行 / 已通过功能验收。

| 状态 | 判定方式 | 当前 |
|---|---|---|
| 已构建 | 产物存在且 hash 记录 | 模块 APK：**是**；宿主原生探针 `.so`：**是**；引擎：**是**（`libcem_engine.so`，120,719,944 B，sha256 `dd0177ca…577ba`，27 个导出，见 STATUS §7） |
| 已加载 | `dlopen` 返回非空 | 探针 `.so`：**是**（`System.load` 成功，进程内调用）；引擎：**是，但仅在独立的冒烟宿主进程中**——`dev.cem.smoke` 通过 `System.loadLibrary` 加载并把引擎放入同一 nativeLibraryDir，`dlopen` 成功、27/27 导出可解析；**官方 Chrome 进程内仍为否**（独立 .so 路线被否决；Phase 8 的独立运行时通过 IPC，不把 `.so` 装入 Chrome） |
| 已初始化 | `cem_engine_init` 返回 `CEM_OK` 且宿主对象绑定成功 | 引擎：**冒烟宿主中为是**（`cem_engine_init=0`，二次调用=3，`shutdown=0`，见 `artifacts/engine-smoke-logcat.txt`）；**扩展宿主中为否**（无 `ExtensionsBrowserClient`，`cem_profile_create` fail-closed；这是 Phase 7 历史 EngineHost 路径的限制）；**宿主对象访问**：**是**（`J/N.ZJ` 对存活 `WebContentsImpl` 双极性读，与 Java API 一致） |
| 已运行 | 至少一个扩展在宿主中执行 content script 并回传消息 | **参考运行时：是**（2026-12-09；isolated world 执行 + `sendMessage` echo + `chrome.storage.local` 往返 + SW target，见 `docs/STATUS.md` §8.2）；**官方 Chrome 的早期无扩展系统状态**：Phase 8 生产栈现已通过独立运行时在官方 Chrome 主文档运行隔离内容脚本并回传消息（G5/G8、Phase 8.3），详见[STATUS](STATUS.md)与[兼容性矩阵](COMPATIBILITY.md) |
| 已验收 | Web Store 安装、popup、SW、DNR 全链路 | **历史结论：否**。Phase 8 已完成签名 CRX3 本地安装/更新、扩展菜单/Popup/管理页、SW/storage、隔离内容脚本与主文档第三方部分兼容验收；仍**未**完成 CWS 商店一键安装/自动更新、完整全部能力、通知/上下文菜单、动态 DNR 与完整第三方验收。详见[兼容性矩阵](COMPATIBILITY.md) |

注意"宿主对象访问 = 是"只覆盖 A2 的对象层，不要把这一行读成"引擎已初始化"。

`tools/build/verify_exports.py` 与 `tools/analysis/host_matrix.py` 的产物是升级这些状态的**唯一依据**。
