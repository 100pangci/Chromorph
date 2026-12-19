# Phase 8.0 原生扩展运行时基础

## 产品与运行时边界

官方 Android Google Chrome 负责普通网页、标签页、工具栏、账户、同步和更新。Chromorph Loader 在已验证的官方 Chrome 制品上提供宿主适配。独立扩展运行时逐步承接上游扩展安装、持久化、规则、事件、MV3 Worker 和扩展页面。宿主与扩展运行时通过经过鉴权的 Binder 交换逻辑 ID、代次及结构化数据。每个进程各自负责 allocator、FeatureList、Mojo 和对象销毁。

| 制品角色 | 构建入口 | 当前验证范围 |
|---|---|---|
| `OFFICIAL_CHROME_LOADER` | `tools/build/build_module.py` | Phase 7 官方 Chrome M158 验收为历史基线；Phase 8.6 在官方 Chrome 159.0.8154.107 上完成生产版本地安装、更新、权限确认与双原包复验 |
| `PRODUCTION_EXTENSION_RUNTIME` | `//engine/extension_runtime:runtime_artifacts` | Android ARM64 原生 manifest、ID、声明权限和资源初始化 |
| `REFERENCE_RUNTIME` | 完整 Chromium 的 `chrome_public_apk`，参考 APK 与 Phase 7 EngineHost 分别保留其构建形态 | 历史基线：参考运行时 45/45 required、DNR 与 Tabs 13/13；Phase 7 官方 Chrome M1–M9 使用完整 EngineHost 验证 |
| `NATIVE_SMOKE_HOST` | `//engine/extension_runtime:chromorph_extension_runtime_smoke` | Android shell 进程通过 `dlopen` 调用唯一 C ABI。`libcem_engine.so` 的历史冒烟宿主仍可作对照 |
| `SERVICE_ONLY_RUNTIME_APK`（NATIVE_SMOKE_HOST 变体） | `//engine/extension_apk:chromorph_extension_runtime_apk` | 无 Activity 的 Service-only APK；真实 BrowserContext、ExtensionSystem、Registry、javaless sandboxed renderer、MV3 Service Worker、storage 与 DNR。G3 真机 14/14，G4 真机 19/19，G5 官方 Chrome M2–M9 102/102 + M3b 5/5，静态 15/15；Phase 8.6 生产版在真机完成本地 CRX3 安装、确认、更新、权限重授权与管理 |
| `TEST_DRIVER` | `tests/run_extension_runtime_smoke.py`、`tests/run_extension_apk_smoke.py`、`tests/run_extension_g4_smoke.py` 及既有 `tests/*-acceptance/` | 新驱动验证当前独立制品，既有驱动保留参考行为合同 |

当前生产目标已完成**原生 manifest 核心**并封装为 Service-only APK（G3），并在 G4 接入真实无 JVM 的 sandboxed extension renderer、MV3 Service Worker、`storage.local` 与 declarativeNetRequest 静态规则：G3 真机 14/14、G4 真机 19/19，静态证据 15/15。官方 Chrome Loader、扩展消息、页面承载、UI 嫁接、隔离内容脚本与本地安装/更新已在 G5–G8 及 Phase 8.2–8.6 完成真机闭环；Phase 8.6 已提供文件选择器和上游权限/更新确认 UI，商店一键安装、CWS 下载后端与自动更新仍未接入。目标版本 `0.9.0-alpha.1` 的开发签名双包已完成[真机覆盖复验](#phase-86-原生库与内核版本修复)。正式签名构建、发行配对与发布尚未完成。运行时与本机 APK 的配对/错配边界见下方同名章节；Phase 7 完整 EngineHost 继续承担历史基线的角色。 [Phase 7 架构与证据](engine-host-graft.md)

### 嫁接形态

| 形态 | 现有证据 | 运行边界 |
|---|---|---|
| A，宿主进程内组件 | 官方 `libchrome.so` 的历史 ELF 检查为零个直接可链接的 C++ 导出。新 ARM64 库初始化独立进程全局状态 | 适配层仅使用已验证宿主接口。需要单独测量符号隔离、allocator、JNI、CFI、线程及生命周期，才能增加独立 native 组件 |
| B，独立扩展运行时 | 当前 `.so` 在单独 Android 进程使用真实 upstream loader 解析 manifest | 独立分支继续承接扩展 BrowserContext、持久化和 renderer，经过 Binder 调用官方宿主能力 |
| C，混合式 | Phase 7 已验证 Loader、Binder 和官方 Chrome 的标签事件等宿主能力。Phase 8 已建立独立核心链接边界 | 以形态 C 为后续集成方向。宿主内运行 UI 和轻量能力，形态 B 提供独立扩展运行时 |

[宿主 ABI 证据](../NATIVE_FEASIBILITY.md) · [历史扩展行为基线](../../artifacts/reference-acceptance.json) · [历史 DNR 与 Tabs 基线](../../artifacts/reference-acceptance-pocs.json)

## 源码与依赖闭包

Chromorph 基线为 `5fd83f205d061d8e3cdb6ef8771b79d8610aa057`。Chromium M159 为 `159.0.8154.58`，提交 `dddaafb376caed960222ec039fe068737c3bb2db`。本机复用了已有 Android 构建树，其中包含此前应用的 Chromium／Thorium 补丁。Thorium 锁定提交为 `95f35c9152e0f8ee83f9d9d795a6aa59663377e4`。 [上游锁](../../upstream.lock)

| 类别 | 已复核的主要边界 | 处理方向 |
|---|---|---|
| A · 扩展核心 | `extensions/common`、API 生成、`ExtensionRegistry`、`ExtensionRegistrar`、`CompositeMatcher`、`CrxInstaller` | 直接保留上游对象和行为。G3 确立 common 层与 registry；G4 接入 registrar 生命周期、Service Worker 与静态规则引擎；G5 接入真实消息通道与 DNR 求值；动态规则与 CRX 安装继续到 G6–G8 |
| B · 必要基础设施 | `base`、ICU、资源、`PrefService`、ValueStore、Mojo、Content、Blink、V8 | G4 已接入扩展专用 BrowserContext、javaless renderer 与 Service Worker，并完成真实链接与真机启动测量；普通网页渲染与宿主 UI 仍不在当前闭包运行路径 |
| C · 宿主委派 | 官方 Chrome `TabModel`、工具栏、窗口、导航、文档、普通网页网络、下载 | 沿用 `CapabilityRegistry`、`CapabilityResolver`、`HostObjectRegistry`。逐个对象和调用定义身份、访问权限、所有者与失效条件 |
| D · 浏览器产品 | `ChromeBrowserMainParts`、BrowserProcess、普通 Activity、账户、同步、首页与浏览器产品服务 | 生产 GN 门禁禁止 Chrome Android、Chrome Browser、Content Shell 和历史 EngineHost 目标进入闭包 |
| E · 需要适配 | `ChromeExtensionSystem::Shared`、`ChromeExtensionsBrowserClient`、`ChromeExtensionsClient`、Android 菜单和 Extensions WebUI | 按具体接缝处理。当前复用 `chrome/common/extensions` 提供真实 manifest handler、schema 和权限定义。浏览器侧 embedder、UI 数据源与管理页控制器另行抽取 |

不同目标的 GN 闭包包含主工具链、宿主编译工具、生成动作、资源和测试相关元数据，目标数量反映依赖规模。Ninja 链接节点显示实际传给链接规则的对象与 archive。LLD map 可继续验证哪些对象有可加载段保留。参考 ELF 符号提供具体组件的存在证据。四种数据分别记录，便于追查 GN 依赖、编译、链接和运行之间的区别。参考版本的原始 LLD map 缺失，因此参考侧使用同 Build ID 的未剥离 ELF 和 Ninja 链接输入。

参考配置下，`chrome_public_apk` 有 30,415 个传递目标，`libchrome` 有 20,605 个，旧 `cem_engine` 有 17,349 个，`content_shell_lib` 有 15,235 个。`extensions/common:common` 有 7,396 个，`extensions/browser:browser_sources` 有 13,839 个，`extensions/renderer:renderer` 有 9,569 个。生产目标有 7,461 个传递目标，完整浏览器产品目标命中数为 0。参考和生产 ELF 的 Ninja 显式对象及静态库输入分别为 19,195 和 7,857。生产 map 中有 1,044 个对象文件或 archive 成员保留了可加载段。`extensions/components` 下各自拥有子目录目标，本轮检查了 `javascript_dialog_extensions_client`。 [闭包摘要](../../artifacts/phase8-extension-runtime-closure.json) · [分类源数据](../../tools/analysis/extension_runtime_dependencies.json)

### BrowserContext 的具体接缝

1. `NativeEngineRuntime.java` 的 `ChromeBrowserInitializer.handleSynchronousStartup()` 与 `ProfileManager.getLastUsedRegularProfile()` 是历史 EngineHost 对完整 Chrome 产品的启动依赖。独立目标拥有自己的 GN 根、库、资源和主线程入口。 [历史启动路径](../../engine/chromium/java/src/org/cem/enginehost/NativeEngineRuntime.java)
2. `extensions/browser/extension_system.cc` 中的 `ExtensionSystem::Get()` 通过 `ExtensionsBrowserClient` 提供的 `ExtensionSystemProvider` 取实例。独立实现应建立每个扩展 BrowserContext 的唯一工厂并控制 ready 时机。
3. `extensions/browser/extension_registry_factory.cc` 的 `GetBrowserContextToUse()` 依赖 `ExtensionsBrowserClient::GetContextRedirectedToOriginal()`。在创建原生 Registry 之前，必须发布支持上下文身份和生命周期的 client。常驻上下文的实现与宿主无痕策略需要各自明确。
4. `chrome/browser/extensions/chrome_extension_system.cc` 的 `Shared::InitPrefs()` 和 `Shared::Init()` 结合 Chrome Profile、安装策略、更新组件、管理策略和注册器。独立 embedder 应复用其真实 keyed services，按需持有 `PrefService`、`StateStore`、`ManagementPolicy` 和 `ExtensionRegistrarDelegate`。存储根属于独立扩展进程。
5. `content/shell/browser/shell_browser_context.cc` 提供 Content 启动和析构顺序参考，尤其是 `NotifyWillBeDestroyed()`、keyed service Shutdown 与 `ShutdownStoragePartitions()`。独立生产扩展运行时使用自己的 Content embedder。
6. 结合 `ProcessManager`、`ServiceWorkerTaskQueue`、`EventRouter`、`ExtensionFunctionDispatcher`、`MessageService` 和 `RulesetManager` 形成顺序可测的启动链。扩展 Origin、资源授权、代码缓存及 API bindings 通过 ContentClient、ExtensionsRendererClient 和扩展 renderer 分别接入。

### 已验证的启动链

`ChromorphInspectManifest` 在独立 native 进程内装载 ICU 与上游 GRIT 数据，发布 `CommandLine`、`FeatureList`、URL scheme 和 `ChromeExtensionsClient`，随后调用 `extensions::file_util::LoadExtension`。结果只返回扩展 ID、manifest 版本、是否声明 storage 和显式主机权限数量。unpacked 输入路径与资源包由运行时所属进程控制。读取结果可用于安装前检查，正式安装还需 CRX3 签名、ID 核验、用户确认和持久化。当前 C ABI 按主线程、整个进程生命周期使用，资源文件来自同一 GN 构建。 [实现](../../engine/extension_runtime/extension_runtime.cc) · [ABI](../../engine/extension_runtime/extension_runtime.h)

真机负例发现了两个先前隐藏在 Chrome 启动链中的依赖。缺失 manifest 会请求扩展 locale 的 `IDS_EXTENSION_MANIFEST_UNREADABLE`。更高的 `minimum_chrome_version` 会读取当前 Android 包版本并使用 `IDS_PRODUCT_NAME` 形成拒绝信息。前者通过打包上游扩展字符串解决，后者在无 JVM 的独立进程中将生成的 `CHROME_VERSION_STRING` 交给上游 `apk_info::Set()`，保留 Chrome 自身的版本检查。带 JVM 的未来 APK 路径应提供真实包身份。 [真机结果](../../artifacts/phase8-extension-runtime-smoke.json)

## G3 服务级扩展运行时 APK（真机通过）

`//engine/extension_apk:chromorph_extension_runtime_apk` 把独立原生核心封装为 Service-only Android 应用：没有 Activity、Launcher 或浏览器窗口。`ExtensionRuntimeApplication` 只初始化 `LibraryLoader`、`PathUtils` 私有数据目录和 `NetworkChangeNotifier`；`ExtensionRuntimeService` 以前台服务锚定进程，同步启动 Content browser 进程，然后调用 JNI `NativeStart`。Java 侧写入一个无 background 的最小 MV3 样例（`manifest_version` 3、`name` `Chromorph G3 Smoke`、`version` `1.0.0`、`storage` 权限）。原生侧建立真实 `PrefService`、`ChromorphBrowserContext`、扩展 keyed services 与 `ExtensionSystem`，通过 `ChromorphExtensionLoader` 把 unpacked 扩展注册进真实 `ExtensionRegistry`。`dumpsys activity service` 输出结构化状态 JSON（扩展 ID、路径、版本、location、enabled、pid），`Preferences` 落在 `app_chromorph_extension_runtime/extension_profile/Preferences`。

构建于 2026-12-12 完成。APK 206,008,468 B（debug 构建）；`lib/arm64-v8a/libchromorph_extension_runtime_apk.so` 172,886,600 B（已剥离），未剥离 ELF 约 486 MB，另有 41 MB LLD map，Build ID `526f7014b522370a`；合并资源包 229,799 B；`assets/icudtl.dat` 9,121,744 B；`assets/snapshot_blob_64.bin` 76,081 B。APK 使用 v2 签名（证书 SHA-256 `32a2fc74d731105859e5a85df16d95f102d85b22099b8064c5d8915c61dad1e0`），包名 `org.chromorph.extension_runtime`，minSdk 29、targetSdk 37；aapt2 与合并清单均无 Activity。GN 闭包有 17,763 条依赖边、15,957 个唯一目标，浏览器产品目标命中 0，`//extensions/browser:browser`、`//extensions/common:common`、`//content/public/app:app` 和 `//third_party/blink/public:blink` 均在闭包内。真机 smoke 14/14 通过（Android 16 / SDK 37、arm64、型号 arm64 真机）：安装、Service 启动、扩展字段、进程存活、Preferences 落盘、force-stop 重启、稳定 ID 与重启后持久化全部通过。 [构建清单](../../artifacts/phase8-extension-apk-build.json) · [静态证据](../../artifacts/phase8-extension-apk-static.json) · [冒烟证据](../../artifacts/phase8-extension-apk-smoke.json)

静态证据工具 `tools/analysis/extension_apk_static.py` 覆盖 15 项检查：包名、清单无 Activity、二进制清单中的 Application 类、Service 组件、exported、`foregroundServiceType` 与 `extractNativeLibs=false`、单一 arm64 `.so` 以 stored 方式打包且 ZIP 数据偏移 16 KB 对齐、三个 assets、三个 DEX 中的运行时类与 `J/N` mux 类、APK v2 签名、ELF Build ID、16 KB 段对齐、`JNI_OnLoad`、三个 JNI 服务方法、未剥离 ELF 无 Chrome 产品类符号、自研运行时符号存在、闭包无浏览器产品目标、四个关键扩展与内容目标。当前 15/15 通过。APK 内三个 DEX 分别为 9,891,340 B、9,926,212 B 和 2,723,132 B；`.so` 的数据偏移为 31,981,568 B（0x1E80000），三个 LOAD 段对齐分别为 16,384、16,384 和 65,536 B。未剥离 ELF 共 744,776 个符号，`ChromeBrowserMainParts`、`ChromeContentBrowserClient`、`ProfileImpl`、`BrowserProcessImpl` 与 `ChromeExtensionsBrowserClient` 命中均为 0；`ChromorphExtensionsBrowserClient`、`ExtensionBrowserClient` 和 `ExtensionRegistrar` 分别命中 58、13 和 72 次。证据可按同一命令重复生成。

实现期间修复的接缝：

1. `@JNINamespace` 必须写 C++ 命名空间分隔符 `org::chromorph::extension_runtime`；点号形式会生成非法的 JNI 头文件。
2. keyed service 工厂创建前必须调用 `SetMainContext()`；否则 `GetContextRedirectedToOriginal()` 返回空，`ExtensionPrefs`、`ExtensionRegistry` 和 `ExtensionRegistrar` 全部缺失。
3. `BrowserContext` 必须 `MarkBrowserContextLive()`，与 `Profile` 生命周期一致，才能创建 keyed services 并平衡销毁检查。
4. `NativeStop` 在 context 销毁后调用 `ClearMainContext()`，避免悬挂指针。
5. 最小 APK 不包含浏览器 Java，JNI registration 需要 `remove_uncalled_jni = true` 删除未被 dex 调用的绑定。
6. 直接调用 ninja 时 `android_static_analysis` 必须为 `off`，否则静态分析动作因缺少 `AUTONINJA_BUILD_ID` 失败。
7. Android UI 线程由 Java Looper 驱动，`MessagePumpAndroid::Run()` 是 `NOTREACHED`；`NativeStart` 不能嵌套 `base::RunLoop().Run()` 等待 Preferences 落盘。改为 `CommitPendingWrite` 异步回调发布 `ready`，并用 generation 阻止 stop 后旧回调覆盖状态。
8. `content_main_dex_java` 只覆盖子进程最小集；浏览器进程启动会经 JNI 调用 content、media capture、device 和 UI Java。Java 闭包必须使用 `//content/public/android:content_java`，并补上 `//components/variations:variations_associated_data` 提供的 JNI 实现。
9. `content_java` 带入 Google Play Services 的 `GoogleApiActivity`。运行时不用 GMS，通过 manifest merger 的 `tools:node="remove"` 保持 Service-only 清单。
10. 冒烟脚本必须按 Chromium Preferences 的嵌套结构读取 `extensions.settings.<id>`；扁平点号键 `"extensions.settings"` 会误报持久化失败。

真机验证已于 2026-12-12 完成：`tests/run_extension_apk_smoke.py` 在 Android 16（SDK 37）arm64 设备上 14/14 通过。首次启动与 force-stop 重启后的状态 JSON 均包含相同的扩展 ID、名称、版本、manifest 版本、location、enabled 与 PID；Preferences 写入 `app_chromorph_extension_runtime/extension_profile/Preferences` 的 `extensions.settings.<id>`，重启后仍存在；脚本结束时 force-stop 并锁屏。G3 样例刻意不含 background page，最小 manifest-only 加载路径不创建 renderer、Service Worker 或 GPU 子进程。

**独立语义审查**：扩展语义、APK 打包和内容层启动链三个维度分别只读审查，逐条对抗验证。共 19 项发现：1 项 confirmed、7 项 uncertain、11 项 refuted。扩展语义与 APK 打包的 8 项证伪中，6 项对应修复前代码，2 项为 nit 或自述无缺陷；内容层启动链未确认 G3 最小加载路径的新阻断。Preferences 异步落盘补丁另行做了独立审查，未发现线程、生命周期或状态竞态问题。完整发现、上游调用点和裁决见 [审查证据](../../artifacts/phase8-extension-semantic-review.json)。

**G3 阶段登记的 G4 边界（G4 已全部关闭）**：

1. `ChromorphExtensionsBrowserClient::CreateExtensionHostDelegate()` 与 `GetProcessManagerDelegate()` 曾返回 nullptr。G4 已提供 `ChromorphExtensionHostDelegate` 与 `ChromorphProcessManagerDelegate`，后台宿主创建路径不再解引用空委托。
2. 合并清单曾只声明 `ExtensionRuntimeService`。G4 已补齐 `NativeOnlySandboxedProcessService0/1`（`nativeService=true`、app zygote 与 native 入口属性）、`SandboxedProcessService0/1`、`PrivilegedProcessService0..4`、`NUM_PRIVILEGED_SERVICES=5` 及 application 级 `zygotePreloadName`／`zygotePreloadNativeLib`。
3. `AddAdditionalSchemes()` 只注册 content scheme 的问题已处理：`chrome-native`、`chrome-search`、`web-distiller`、`android-app` 及对应分类已按上游 scheme 表注册。
4. `IsHandledURL()` 曾只承认 `chrome-extension://`。G4 的实现覆盖 extension/http/https/ws/wss/file/data/blob/filesystem/about/chrome-native/chrome-search/chrome-distiller/android-app/content。
5. `PreSandboxStartup()` 的缺口已补：浏览器进程在 `BasicStartupComplete()` 初始化 `Compositor`，`PreSandboxStartup()` 初始化 crash keys 与 ResourceBundle。

**G3 剩余风险**：资源包缺失时 `CHECK_GE` 会终止进程（上游 Shell 有磁盘 pak 兜底且仅 DCHECK）；`BrowserMainRunner::Initialize()` 返回错误后 release 构建仍按成功返回。这两条异常路径在本次真机正常启动中未触发，仍需故障注入验证。两参数 `startForeground()` 在本次 Android 16 设备上被系统允许（logcat 记录 `Background started FGS: Allowed`），但不同 ROM 的后台启动限制仍需多设备验证。

## G4 扩展原生能力（真机通过）

G4 在 G3 的同一 Service-only APK 内把扩展系统推进到真实运行路径：扩展 Service Worker 在独立的无 JVM sandboxed renderer（javaless renderer）中执行，通过真实的 `ProcessManager`、`ServiceWorkerTaskQueue`、`StorageFrontend`、`RulesMonitorService` 与 `ExtensionFunctionDispatcher` 和浏览器进程通信。没有引入 Activity、浏览器窗口、WebView 或第二套浏览器产品。

运行时结构：

1. **清单与进程**：application 声明 `android:zygotePreloadName="org.chromium.content_public.app.ZygotePreload"` 与 `android:zygotePreloadNativeLib="libchromorph_extension_runtime_apk.so"`；声明 `NativeOnlySandboxedProcessService0/1`（`nativeService=true`、`PROPERTY_NATIVE_SERVICE_LIBRARY_NAME`/`FUNCTION_NAME`、index 0 `useAppZygote`）、`SandboxedProcessService0/1`、`PrivilegedProcessService0..4` 与 `NUM_PRIVILEGED_SERVICES=5`。javaless renderer 不执行 `JNI_OnLoad`，入口是 app zygote 预加载库和系统调用的 `NativeChildProcessService_onCreate`；`extension_library_loader.cc` 提供强符号 `NativeInitializationHook`，在其中执行 `OnJNIOnLoadInit()` 并安装 `ExtensionMainDelegate`。
2. **Renderer**：`ChromorphContentRendererClient` 在 `RenderThreadStarted` 中先安装 `CoreExtensionsRendererAPIProvider` 再调用基类；`RenderFrameCreated` 为每个帧建立独立 `service_manager::BinderRegistry`；四个 Service Worker 生命周期回调转发到 `Dispatcher`。`ChromorphExtensionsRendererClient` 覆写 isolated world 范围。
3. **资源传递**：sandboxed renderer 无权读取 APK asset；浏览器在 `GetAdditionalMappedFilesForChildProcess` 中把 pak fd 作为 `kExtensionRuntimePakDescriptor` 传给子进程，V8 snapshot 与 ICU 由 content 自行传递。
4. **浏览器接缝**：`ExtensionBrowserClient` 提供四个非网络 loader factory、完整 `IsHandledURL` scheme 集合、`ExtensionWebContentsObserver`，并通过 `SiteInstanceGotProcessAndSite` 把扩展进程写入 `ProcessMap`；`DoesSiteRequireDedicatedProcess` 与 `IsSuitableHost` 保证扩展专用进程且不被其他主体复用。`ExposeInterfacesToRenderer`、`RegisterAssociatedInterfaceBindersForServiceWorker` 与 `RegisterAssociatedInterfaceBindersForRenderFrameHost` 注册 `RendererHost`、`ServiceWorkerHost`、`EventRouter`、`WebRequestHost` 以及扩展 frame 的 `LocalFrameHost` 关联接口。
5. **安装语义**：`ChromorphExtensionLoader` 在 `AddNewOrUpdatedExtension` 前执行上游 `InstallIndexHelper::IndexAndPersistRulesOnInstall`、`PermissionsUpdater::InitializePermissions()` 与 `GrantActivePermissions()`，并把返回的 `ruleset_install_prefs` 交给 registrar，与 `UnpackedInstaller` 的安装路径一致。
6. **委托**：`ChromorphWebstorePrivateAPIDelegate`（缺失时 `webstore_private_api.cc` 会空指针崩溃）、`ChromorphExtensionsAPIClient`、`ChromorphExtensionHostDelegate`、`ChromorphProcessManagerDelegate` 与无策略的 `ChromorphExtensionManagementClient`。

最终构建于 2026-12-12 完成：APK 209,203,348 B，sha256 `4fe600adfe1f9ed34c7c77e3799604b6ff8afdf0571dc15648147d5651600772`；`lib/arm64-v8a/libchromorph_extension_runtime_apk.so` 175,966,792 B（已剥离），sha256 `a4a3368f3f9c5b399cceef6378a0f440b577bca6146e6fc846403f3f067bc841`，Build ID `8a606651b47de771`，未剥离 ELF 约 493 MB。未剥离 ELF 共 758,841 个定义符号，`ChromeBrowserMainParts`、`ChromeContentBrowserClient`、`ProfileImpl`、`BrowserProcessImpl`、`ChromeExtensionsBrowserClient` 命中均为 0；`ChromorphExtensionsBrowserClient`、`ExtensionBrowserClient`、`ExtensionRegistrar`、`CoreExtensionsRendererAPIProvider`、`ExtensionsRendererClient` 分别命中 59、29、75、9、39 次。GN 闭包有 17,766 条依赖边、15,960 个唯一目标，浏览器产品目标命中 0；`//extensions/browser:browser`、`//extensions/renderer:renderer`、`//content/public/renderer:renderer` 均在闭包内。静态证据 15/15 通过。

真机 smoke 19/19 通过（Android 16 / SDK 37、arm64、arm64 真机）：

- MV3 Service Worker：`ProcessManager::GetServiceWorkersForExtension()` 观察到运行中的 worker（`render_process_id=2`、`thread_id=1`），脚本真实执行并向 `storage.local` 写入 `g4_sw_starts` 与 `g4_install_nonce`。
- Storage：最终证据首启 `g4_sw_starts=17`（同一 profile 已跨多轮运行保留），force-stop 重启后为 18，nonce 保持不变，证明跨进程重启持久化。
- DNR：`RulesMonitorService` 加载 manifest 声明的静态规则集 `g4_static_rules`（`ruleset_id=1`、`rule_count=2`、`regex_rule_count=0`），与 `rule_resources` 一致；重启后规则仍在。
- 重启后扩展 ID、DNR 规则与 storage 保持一致；脚本结束 force-stop 并锁屏。
- 同一最终 APK 上复跑 G3 最小路径冒烟，14/14 通过。该次运行记录在 `phase8-extension-apk-smoke.json`，因此该文件现在对应累计 G4 APK 的 G3 路径回归；G3 专用构建的历史制品仍由 `phase8-extension-apk-build.json` 记录。

G4 期间修复的阻断：

1. **SW API 无响应**：浏览器未实现 `RegisterAssociatedInterfaceBindersForServiceWorker`，renderer 的 `ServiceWorkerHost` 关联接口请求无人应答，`DidInitializeServiceWorkerContext` 从未到达浏览器，SW 虽已注册却无法被跟踪或调用 API。补齐 `RendererHost`/`ServiceWorkerHost`/`EventRouter`/`WebRequestHost` 绑定后恢复。
2. **`worker_count=0`**：`ServiceWorkerHost::DidInitializeServiceWorkerContext` 要求 `ProcessMap::Contains(extension_id, process_id)`；只有 Chrome 的 `SiteInstanceGotProcessAndSite` 会插入该记录，而本 embedder 缺失。补齐后 worker 被 `ProcessManager` 跟踪，并触发 `ActivateExtensionInProcess`。
3. **`dnr_rulesets=[]`**：直接 `file_util::LoadExtension` 绕过了 `UnpackedInstaller` 的安装期索引，`RulesMonitorService::OnExtensionLoaded` 找不到静态规则 checksum 而跳过。补齐 `IndexAndPersistRulesOnInstall` 与 `ruleset_install_prefs` 后规则集真实加载。
4. **启动崩溃（权限）**：`PermissionsUpdater::ApplyPolicyHostRestrictions` 解引用空的 `ExtensionManagementClient`。提供无策略实现后恢复。
5. **首次 G4 启动崩溃（webstore）**：`webstore_private_api.cc` 的 `PendingApprovalsShutdownNotifierFactory` 依赖空 `WebstorePrivateAPIDelegate`；提供最小 delegate 后恢复。
6. **子进程清单**：G3 清单只声明主 Service；按 content shell 清单补齐 app zygote 与 native sandboxed／privileged 服务。
7. **测试驱动误报**：G4 smoke 的 aapt2 清单检查曾使用旧语法，误报 `native_services=0`；改为 `aapt2 dump xmltree --file AndroidManifest.xml <apk>` 后确认真实条目存在。

独立复核后的加固（同日完成，最终制品 `4fe600ad…`）：

1. **多扩展进程隔离**：补齐 `DoesSiteRequireDedicatedProcess` 与 `IsSuitableHost`，语义对齐 `ChromeContentBrowserClientExtensionsPart`。每个启用扩展获得专用进程，且扩展进程不会被非扩展主体复用；避免两个扩展共享 renderer 时 `ProcessMap` 只能记录其中一个、第二个扩展的 SW 初始化被 `ServiceWorkerHost` 丢弃。该缺陷需要多扩展夹具才能真机触发，当前由上游语义比对和独立对抗复核确认。
2. **扩展 frame 的 `LocalFrameHost`**：在 `RegisterAssociatedInterfaceBindersForRenderFrameHost` 中按 Chrome 的绑定方式注册 `ExtensionWebContentsObserver::BindLocalFrameHost`。仅有 `ExtensionWebContentsObserver` 实例并不会自动提供该关联接口；缺失时扩展页面的 `chrome.storage`/`chrome.runtime` 请求无法到达 `ExtensionFrameHost`。G6–G7 扩展页面路径的前置接线。
3. **Web Store API 空指针面**：无 sign-in 栈时 `WebstorePrivateAPIDelegate::GetIdentityManager()` 返回 nullptr，无安装流程时 `GetExtensionAllowlist()` 返回 nullptr，而上游 `getBrowserLogin` 与 `beginInstallWithManifest3` 都会无空值检查地解引用。新增后置 API provider 覆盖整个 `webstorePrivate` 函数面，统一返回明确错误；当前运行时仍不提供 Web Store 安装或账户能力。

上述三项未改变 G4 的既有可观测行为：最终 APK 复跑 G4 19/19、G3 路径 14/14、静态 15/15。多扩展隔离与扩展页面 API 尚无真机夹具，属于 G5 的验收内容。

尚未覆盖：扩展上下文之间的消息、动态 DNR 规则、事件唤醒调度、CRX3 第三方安装、Popup／管理页与官方 Chrome 宿主对接。这些属于 G5–G8 的验收范围。 [构建清单](../../artifacts/phase8-extension-g4-build.json) · [静态证据](../../artifacts/phase8-extension-g4-static.json) · [真机证据](../../artifacts/phase8-extension-g4-smoke.json)

复现：

```bash
python tools/build/build_extension_apk.py --jobs 6
python tools/analysis/extension_apk_static.py \
  --output artifacts/phase8-extension-g4-static.json
python tests/run_extension_g4_smoke.py \
  --serial <serial> --json artifacts/phase8-extension-g4-smoke.json
# 仅从现有制品刷新构建清单
python tools/build/build_extension_apk.py --manifest-only
```

## 上游 Android 扩展 UI 的移植接缝

Chromium M159 已有 Desktop Android 扩展 UI。其编译受 `enable_extensions_core` 控制；上游 `ToolbarManager` 以 tablet 工具栏装配该 UI。本机验证过的 Thorium phone 形态增加 `toolbar_phone.xml` 的扩展容器，并调整 `ToolbarManager`、`ToolbarPhone` 与桥接生命周期。官方 Chrome 158 制品检查缺少这些扩展桥和扩展 UI 类，因此 Loader 需要供给上游移植类、资源和数据源适配。 [宿主制品矩阵](../../artifacts/HOST_MATRIX_CHROME_158.md) · [20 个上游文件的 commit、blob、哈希和补丁路径](../../artifacts/phase8-extension-ui-sources.json)

| 能力 | 已确认的上游结构 | 移植接缝 |
|---|---|---|
| 工具栏与菜单 | `ExtensionsToolbarCoordinatorImpl`、`ExtensionsMenuCoordinator`、`ExtensionActionListMediator` 和 `extensions_menu*.xml` | 保留 coordinator、mediator、binder、布局与主题；通过宿主 Provider 发现可挂载容器，并将当前 tab 与扩展状态从独立运行时交给上游模型 |
| 图标、badge 与 pin | `ExtensionActionIconUtil` 显示图标；`IconWithBadgeImageSource` 在原生侧合成 badge；`ToolbarActionsModel` 与 `ExtensionPrefs` 管理 pin | 提供真实扩展状态及按 tab 区分的数据；保留上游模型和权限边界 |
| Popup | Android `ExtensionActionPopup` 负责容器，`extension_action_popup_contents.cc` 负责扩展内容与生命周期 | 已按此分工在 G7 实现：宿主窗口持锚点与 Surface/输入，运行时真实 `WebContents` 渲染 manifest popup；已验证 Origin、触摸、auto-resize、`window.close` 与 storage，IME/无障碍仍待补 |
| 安装确认 | `ExtensionInstallDialogBridge`、`extension_install_dialog_view_android.cc` 和 `extension_install_dialog.xml` | 宿主承载上游确认 UI，运行时保存经过签名、ID 与授权检查的结果 |
| 管理页 | `chrome_web_ui_configs.cc` 注册控制器，`ExtensionsUI`、`developerPrivate` 和 `chrome/browser/resources/extensions` 联动 | 已在中间层承载：运行时以真实 WebContents 提供上游 Thorium M159 页面与 `developerPrivate`，loader 让 Chrome 标签真实导航到 `chrome://extensions` 并把页面绘制在内容区；地址栏与历史保持 Chrome 原生。入口与深链见 G7 宿主入口小节。Thorium `app.ts` 的 opt-in 引导作为独立补丁来源记录 |

上游 Java、布局和字符串适合按原路径进行来源追踪。上游 C++ 模型依赖 Profile、当前标签和 JNI，优先把依赖替换收束在数据访问边界。官方宿主界面的运行时分析和 UI 实际移植仍属 G6–G7。

### G6 工具栏入口与扩展菜单的宿主嫁接

官方 Chrome 158 制品不包含任何扩展 UI 类或 JNI 桥（见 `artifacts/HOST_MATRIX_CHROME_158.md`），因此上游 `ExtensionsToolbarCoordinatorImpl`/`ExtensionsMenuMediator` 无法直接链接。G6 的接缝实现遵循「保留上游视图层与布局结构，只替换数据供给」：

- **入口定位**：Loader 在 framework `Activity.onCreate` 后于主线程重试（400 ms × 10）遍历 decor view，以资源条目名 `toolbar_buttons` 特征匹配宿主按钮条，不命名任何混淆类或字段。匹配结果记录为 `container=id=toolbar_buttons children=4`。
- **入口视图**：追加 `ImageButton`，图标为上游 M159 `chrome_extension.xml` 矢量（复制时保留 BSD 版权头），尺寸读宿主 `toolbar_button_width`（回退 48 dp），content description 使用上游扩展按钮语义。按钮以私有 tag 保证幂等。
- **菜单**：`cem_extensions_menu.xml`/`cem_extensions_menu_item.xml` 按 M159 `extensions_menu.xml`/`extensions_menu_item.xml` 的头部/分隔线/列表/零状态结构移植；行数据由 `ExtensionsDataSource` 提供，实现经鉴权 IPC 调用 `engine.extension.list`，读取真实 `ExtensionRegistry`。
- **模块资源边界**：模块资源 ID 不属于宿主资源表。首次实现直接以宿主 `Context.getString`/`setImageResource` 解析，导致 `Resources$NotFoundException` 杀死宿主进程；现所有模块资源（图标、字符串、布局）均经模块包 Context（`createPackageContext("org.cem.loader")`）解析，注入路径整体包在 try-catch 内。
- **菜单管理**：每行右侧开关调用运行时已有的 `engine.extension.enable/disable`；成功或失败后都以 `engine.extension.list` 重新读取真实状态，失败时开关回弹而不是保留错误状态。真机闭环为禁用→`enabled` 计数 3→2→重新启用→恢复。
- **action 数据面**：把 M159 上游 `extension_action_api.{h,cc}` 移植到 `engine/extension_apk/`，由 `ChromorphActionAPIProvider` 注册 `action`/`browserAction`/`pageAction`。JNI `engine.extension.action` 的 `op=get` 直接读取真实 `ExtensionAction`（badge 文本/颜色、title、popup、显隐），图标经 `ExtensionActionIconFactory` 生成 PNG；`op=click` 经 `DispatchExtensionEventJson` 派发 `action.onClicked`。
- **action 视图**：`ExtensionActionButtons` 在菜单入口之后注入真实 action 按钮，使用运行时生成的 PNG 图标；badge 为 14 dp 高 TextView（11 sp、4 dp 圆角、默认 `0xFF0B57D0`），3 秒轮询 `engine.extension.action`，无 popup 时点击直接回传运行时。内联数量按宿主实测可用宽度动态计算，超出部分由扩展菜单行承载（见 G7 溢出切片）。
- **IPC 会话边界**：Android 对同一 Service 的多个并发 bind 客户端只调用一次 `onBind`。原 `EngineBinder` 只允许一个 UID 注册，验收驱动先连接后 loader 的注册被拒；现 `EngineIpcService.RouterBinder` 按 `Binder.getCallingUid()` 为每个 UID 维护独立 `EngineBinder`/`IpcPeer` 会话，每次注册都重新走 ACL，其余事务无会话时返回 `STATUS_NOT_REGISTERED`。注销事务同时校验客户端注册时提交的 callback binder 身份，旧连接的 teardown 不会清空同 UID 新连接刚建立的会话。
- **验收**：`run_g6_extensions_ui.py` 通过无障碍树定位入口与开关（content description / class，不依赖固定坐标），点击后要求菜单行数与 engine registry 探针一致，并验证开关状态反转、刷新计数与恢复，保存截图与完整日志。真机 12/12 通过，M2 回归 19/19。 [G6 验收](../../artifacts/official-chrome-g6-extensions-ui.json) · [截图](../../artifacts/official-chrome-g6-extensions-ui.png)
- **action 验收**：`run_g6_action_badge.py` 先经驱动卸载同名残留 action 夹具，再安装内置 `action-badge` 夹具；要求真实 icon、badge `G6` 与无障碍节点可见，点击后运行时 badge 变为 `G6+`、worker 记录 `clicks=1`、宿主实时刷新，最后清理卸载。真机 17/17 通过。 [G6 action 验收](../../artifacts/official-chrome-g6-action-badge.json) · [截图](../../artifacts/official-chrome-g6-action-badge.png)

尚未覆盖：菜单的 toggle/站点权限/页脚、`ExtensionsMenuMediator` 与 coordinator 的完整移植、管理入口与 `chrome://extensions`（G7）。

### G7 扩展 action popup 的跨进程承载

Popup 采用「宿主窗口 + 运行时 renderer」的分工，保持官方 Chrome 是唯一窗口系统、运行时只服务扩展子系统：

- **运行时原生半部**：`engine/extension_apk/chromorph_popup.{h,cc}` 创建真实 `content::WebContents`（`CreateParams(context)`，非隐藏），装入运行时 `WindowAndroid` 的 `ui::ViewAndroid`，以 `cc::slim::SolidColorLayer` 为根、WebContents 图层为子，`content::Compositor` 经 `SetSurface(android.view.Surface)` 输出到宿主窗口。`RenderFrameCreated`/`RenderFrameHostChanged` 镜像上游 `ExtensionActionPopupContents` 调用 `EnableAutoResize({25,25},{800,600})`，`ResizeDueToAutoResize` 记录 preferred size；`CloseContents`（`window.close()`）、`AddNewContents`（显式拒绝新窗口）、`DidFinishLoad`、`WebContentsDestroyed` 均实现。析构顺序为 observer/delegate 解绑、断 Surface、移除图层、销毁 compositor、移除 ViewAndroid、销毁 WebContents。
- **JNI 与 Java 半部**：`ExtensionRuntimeService` 新增 `nativePopupCreate/WebContents/Load/AttachSurface/DetachSurface/Resize/State/Destroy`；`ExtensionPopupController` 在 UI 线程创建 `WindowAndroid`、安装 `ViewAndroidDelegate` 与 `WebContents.setDelegates`，并按 Binder 请求转发。宿主容器使用最小 `FrameLayout` 而非 `ContentView`，`accessDelegate=null` 由上游替换为 `EmptyInternalAccessDelegate`；popup 从不进入本进程窗口，像素只来自 compositor Surface，从而避免把 embedder_support 的 optimization_guide JNI 闭包引入 APK。
- **IPC**：`BinderIpcTransport` 新增 `CODE_ATTACH_SURFACE` 与 `CODE_POPUP_INPUT`；`EngineBinder` 在既有的每 UID 鉴权后解析 `Surface`/`MotionEvent`/`KeyEvent` 并调用 `PopupSink`，拒绝路径返回 typed status。输入按 touch/key/generic-motion 分类转发到真实 `EventForwarder`，MotionEvent 在运行时消费后 recycle。
- **Loader 半部**：`ExtensionPopupWindow` 移植上游 `ExtensionActionPopup` 的生命周期：异步 `openPopup` → 运行时返回 popup id/url/size → `PopupWindow` 内 `SurfaceView` 的 holder 回调 attach/detach → 120 ms 轮询 `state` → `loaded` 后才 `showAsDropDown`；窗口以 action 按钮为锚水平居中并夹在 decor 内，初始 25 dp，按 auto-resize 尺寸 dip→px 并封顶，elevation 读宿主 `extension_action_popup_elevation`（回退 6 dp）。外部点击、返回键/Escape、再次点击同一 action、`window.close()`、20 s 加载超时都走同一幂等 `close()`。`ExtensionActionButtons` 在 popup 打开期间延迟重建按钮条，避免 detach 锚点；action 消失（卸载/禁用）时先关 popup 再重建。
- **数据来源**：popup URL 取真实 `ExtensionActionManager::GetExtensionAction` → `GetPopupUrl(kDefaultTabId)`，并校验 `chrome-extension://<extension-id>/`；不接受调用方 URL，不重实现扩展 API。页面由运行时 `ExtensionsRendererClient` 安装真实扩展绑定，`chrome.storage.local` 直接落在运行时 profile 的 `Local Extension Settings/<id>`。
- **验收**：新增夹具 `tests/fixtures/extensions/action-popup` 与驱动阶段 `ActionPopupActivity`/`ActionPopupCleanupActivity`。真机 9/9：`has_popup` 与 URL、popup 渲染截图、页面自证 `opens=2`、触摸 `clicks=2`、GROW 缩放 `grows=1`、CLOSE 后宿主窗口消失 `closes=1`、清理阶段读回 storage 并卸载。静态 15/15；GN 闭包 17,810 边/16,004 目标/浏览器产品目标 0。 [G7 验收](../../artifacts/phase8-extension-g7-popup.json) · [静态](../../artifacts/phase8-extension-g7-popup-static.json) · [渲染截图](../../artifacts/g7-popup-render.png)

尚未覆盖：popup 内 `window.open`/链接的宿主标签承载（当前显式拒绝）、键盘 IME/无障碍节点（Surface 内容不进入宿主 a11y 树）、多标签级 action popup 状态、`chrome://extensions` 管理页与 developerPrivate、Content Script 隔离世界与扩展消息通道。

### G7 工具栏 action 溢出与扩展菜单执行

官方 Chrome 手机工具栏已含 home、新建标签、登录 stub、tab switcher、菜单等固定按钮，扩展 action 不能无限内联；上游 `ExtensionActionListMediator.fitActionsWithinWidth` 也只绘制 `availableWidth / toolbar_button_width` 个。嫁接层没有 `ToolbarLayout` 的 width-consumer 链，因此按同一语义从真实视图树求容量：

- **容量**：遍历 `toolbar_buttons` 的直接子视图，跳过本切片注入的 action 与 GONE 的宿主 stub，累加其余子视图实测宽度（含 margin）；以屏幕宽度减去左侧 home 按钮、该累加值和 `MIN_URL_WIDTH_DP` 得到 action 预算，再除以宿主 `toolbar_button_width`。宿主增加/删除按钮、横竖屏或不同密度都会自动改变容量，不硬编码设备或 action 数。
- **数据**：`engine.extension.list` 的每项新增 `has_action`/`has_popup`，由运行时 `ExtensionActionManager::GetExtensionAction` 返回的真实 `ExtensionAction` 得出。Loader 只对 `has_action=true` 的扩展请求 `action op=get`，不再逐个探测没有 manifest action 的扩展。
- **溢出**：超出容量的 action 不创建视图，保留在扩展菜单。菜单行按上游 `ExtensionsMenuMediator` 的主区域语义执行该 action：`has_popup=true` 关闭菜单并打开同一个运行时 popup，锚点优先用仍内联的按钮，否则用扩展入口；无 popup 时经 `engine.extension.action op=click` 派发真实 `action.onClicked`。
- **验收**：4 个 action 夹具下 `capacity=1`、`hidden=3`；视图树中 URL `[271,616]`（345 px 可视）、home `[0,162]`、`+` `[616,792]`、扩展入口 `[792,954]`、内联 action `[954,1116]`、tab switcher `[1116,1278]`、menu `[1278,1440]`，无重叠；菜单 popup 行打开真实 popup 并经页面 GROW 放大、`window.close()` 关闭，observer 行返回 `ok=true`。 [G7 溢出证据](../../artifacts/phase8-extension-g7-toolbar-overflow.json) · [布局截图](../../artifacts/g7-toolbar-overflow.png) · [菜单截图](../../artifacts/g7-extensions-overflow-menu.png)

尚未覆盖：action 的固定/取消固定与拖拽顺序（上游由 `ToolbarActionsModel`/`ExtensionPrefs` 管理，当前顺序取 registry 安装顺序）、溢出菜单的站点权限/页脚、`chrome://extensions` 管理页。

### G7 chrome://extensions 宿主入口与上游管理页承载

官方 Chrome 158 没有扩展 WebUI：标签导航到 `chrome://extensions/` 会提交 `ERR_INVALID_URL`，但 omnibox 与标签历史保留真实 URL。Phase 8.1 的最终架构不是 Activity 根覆盖层，而是宿主自己的标签 `NativePage`：

- **真实宿主标签生命周期**：loader 在 `TabDelegateFactory.createNativePage` 的结构接缝返回代理，`TabImpl.loadUrl` 把 `chrome://extensions` 重写为宿主注册的 `chrome-native://extensions`，Chrome 随即以它自己的标签导航、地址栏、标题、导航条目、缩略图、冻结/恢复与销毁流程承载页面。运行时上游 `ExtensionsUI` 的真实 `WebContents` 作为该标签的 `NativePage` 内容渲染进标签的 `TextureView`；没有 Activity 根覆盖层、`PopupWindow`、`setZOrderMediaOverlay`，也没有第二套浏览器。此前的同窗口 `SurfaceView` 覆盖层已整体删除，仅作为历史记录保留在 [承载证据](../../artifacts/phase8-chrome-extensions-tabhost/README.md)。
- **菜单入口与页面身份**：扩展菜单「管理扩展程序」调用宿主真实 `TabCreator.createNewTab`（`LoadUrlParams` + `FROM_CHROME_UI`），每个管理标签都是独立的宿主标签与独立运行时页面；`?id=` 详情由上游页面自己的路由器渲染。运行时页面之间、页面与宿主之间只交换逻辑 pageId、标签/文档身份与 `NavigationEntry` 唯一 id。
- **导航身份与 fail-closed**：`NavigationMirror` 以运行时 `NavigationEntry::GetUniqueID` 对齐宿主条目——pushState 产生新条目、replaceState 原地更新、reload 重绑当前条目、宿主历史遍历复用原映射；被替换索引的旧映射会删除，乱序/迟到提交按代次丢弃。官方 Chrome 158 的 `TabImpl` 体系没有 5 参 navigation-commit Java 方法，loader 明确记录 `entry identity disabled`，不以 URL 相等或首个候选替代；`NativePageSemantics` 对 reload/download/notifyHidingWithBack/destroy 同形状槽位报告 `refusing to choose`，受影响能力显式不可用，其余能力继续工作。
- **返回与恢复语义**：Back／Escape 完全交给 Chrome 自己的标签与历史栈；宿主销毁页面代理后运行时页面按 pageId 保留，供同一标签再次显示时复用，迟到页面创建响应按文档身份丢弃。
- **验收**：Phase 8.1 最终生产制品在官方 Chrome 158 / Android 17 上真机 11/11：菜单「管理扩展程序」打开真实标签内容区、运行时条目身份 `entry=2/8`、两个管理标签拥有不同运行时 pageId、Back 销毁代理并保留运行时页面、commit 身份与 NativePage 槽位 fail-closed、页面始终在官方 Chrome 内（`resumed=com.android.chrome`）。[G7 导航验收](../../artifacts/official-chrome-g7-navigation.json)。边界：运行时页面由独立 renderer 绘制，宿主无障碍树只暴露页面容器与工具栏，页面内卡片/路由点击无法由宿主 a11y 驱动；`replaceState` 按上游语义不产生宿主新条目；软键盘 IME、无障碍语义与文本选择需在下一阶段建立统一的 RemotePage 交互边界。

### G8 签名 CRX3 安装、运行与重启恢复

G8 把安装路径从 unpacked 目录扩展到真实 CRX3：运行时经上游 `CrxInstaller::CreateSilent`（`OffStoreInstallAllowedFromSettingsPage`）安装，CRX3 头解析、RSA 签名校验、扩展 ID 派生和 `SandboxedUnpacker` 全部由上游完成；unzip 在 utility 进程执行，运行时新增 `ChromorphContentUtilityClient` 注册 `unzip::UnzipperImpl`，并打包 `components_strings` 资源。安装目录为 `Extensions/<id>/<version>`，location 为 `kInternal`；成功回调先 `PrefService::CommitPendingWrite` 再发布 IPC 结果，保证 force-stop 后 `RestoreInstalledCrx` 能从 prefs 重建扩展；manifest 缺失时回退读取安装目录的 `manifest.json`，统一经 `extensions::Extension::Create` 重建（不依赖仅测试可用的 blocking scope）。卸载与启用/禁用成功后同样提交 prefs。sandbox 错误按 `CrxInstallError::type()` 选择 `sandbox_failure_detail()`，不再对 sandbox 错误调用仅适用于非 sandbox 的 `detail()`。

验收（`run_g8_crx_install.py` + `CrxInstallActivity`/`CrxRestoreActivity`，真机 19/19）：签名 CRX3 安装、ID/name/version 与 registry 一致、MV3 worker 经真实 `MessageService` 回应外部消息、worker 写 `storage.local` 并经 `StorageFrontend` 读回、篡改包被 `CRX_SIGNATURE_VERIFICATION_FAILED`（`sandbox_failure_detail=18`）拒绝且不破坏有效安装、重启后从 prefs 恢复为 enabled、卸载后 `NOT_FOUND`。同一构建回归 M2–M9 102/102 + M3b 5/5 + G6 action/badge 17/17；静态 15/15；GN 闭包 17,771 边／15,965 目标／浏览器产品目标 0；生产 ACL 拒绝验收驱动 4/4，生产 APK 上 M9 9/9。边界：G8 当时的夹具由测试密钥签名，不是 CWS 包；当时安装确认 UI 与 CWS 下载/更新后端未覆盖（安装确认与本地手动更新已在 Phase 8.6 补齐，CWS 后端仍未覆盖）。Popup 与管理页已在 G7 实现并完成真机复验。 [G8 验收](../../artifacts/phase8-extension-g8-crx-install.json) · [构建清单](../../artifacts/phase8-extension-g8-build.json) · [静态证据](../../artifacts/phase8-extension-g8-static.json) · [生产静态](../../artifacts/phase8-extension-g8-production-static.json) · [生产 M9](../../artifacts/phase8-extension-g8-production-m9.json)

## Phase 8.1 宿主集成合同（2026-12-13）

本轮把 Phase 7/8 的宿主适配从“按需补丁”收敛为可检查的合同。所有跨进程对象仍是逻辑 ID、代次与结构化数据；Chrome 是标签、文档与导航状态的唯一权威，运行时是扩展注册、权限、安装与生命周期的唯一权威。

### 宿主上下文（`HostTabContext`）

| 字段 | 语义 |
| --- | --- |
| `profileId` / `hostTabId` / `logicalId` / `tabGeneration` | 标签身份；宿主标签 ID 可复用，逻辑 ID 与代次区分新旧标签 |
| `navigationEntryIndex` / generation | 已提交导航条目位置与代次；无法可靠发现时为 `UNKNOWN_INDEX` |
| `documentGeneration` / `sessionId` / `sessionGeneration` | 文档代次与运行时会话身份；运行时重启后旧请求按会话代次丢弃 |
| URL / Origin / active / visible | 宿主已提交状态；不用于身份比较 |

- 请求必须携带发出时的上下文；`HostPageBridge` 以 profile+标签+逻辑 ID+代次+文档身份匹配，迟到或跨文档请求返回 `document` 错误。
- 标签移除时 `HostTabBridge` 显式调用 `HostPageBridge.onTabRemoved`；注入表的 value（injector→WebContents）不再作为 `WeakHashMap` 的弱 key，避免 value 反向强引用 key 导致标签对象永不回收。
- `ExtensionActionButtons` 与 `ExtensionsMenuBridge` 捕获请求文档，回调时文档已变化的旧结果被丢弃并重新发起；轮询使用 3 s 起步的指数退避（上限 60 s），Activity detach 后暂停并关闭 popup。
- `ExtensionActionButtons` 的 controller 表为 `WeakHashMap<Activity, WeakReference<...>>`，Activity 销毁后不会留下强引用链。

### 导航身份（`NavigationMirror`）

- 条目身份是运行时 `NavigationEntry::GetUniqueID`；宿主侧记录 entry index/count、transition 与条目代次，绝不按 URL 搜索最近条目。
- pushState → 新条目；replaceState → 原地更新同一 entry，不新增宿主条目；reload → 重绑当前条目；ForwardBack → 复用已映射条目；新导航 → 新运行时文档，不复用被替换条目的旧 id。
- 宿主选择的导航按 transition 区分：只有遍历/刷新复用 runtime entry，新 load 传 `NONE`。历史遍历映射缺失时回退到宿主自己的提交记录，不发明映射。
- 官方 Chrome 158 无 commit Java 面：`0 commit-shaped methods` → `entry identity disabled`；`NativePageSemantics` 同形状槽位歧义 → `refusing to choose`。两者都是明确的能力不可用，日志与验收脚本断言不得出现 URL 替代或虚假镜像成功。

### 工具栏与固定

- 运行时 `engine.extension.list` 输出 `pinned` 与 `pinned_index`（`extensions.pinned_extensions` 中的位置）。安装完成按上游 `toolbar_actions_model.cc` 的默认固定分支写入 pref：`extensions.pinned_by_default` 为 true 且扩展存在真实 action、非企业策略/同步/默认安装。
- loader 只绘制固定 action，并按 `pinned_index` 排序；菜单固定/取消固定、action 点击、页面 reload 后立即刷新，轮询仅作有界兼容回退。
- pin-by-default 是持久化用户偏好：profile 中被关闭时保持关闭；验收脚本以 `pm clear` 取得新 profile 的默认值，而不是在生产代码里强制重置。

### 门禁

`tools/analysis/architecture_gates.py` 新增并永久执行五项检查（AGENTS.md 11–15）：管理页必须保持宿主 `NativePage`；导航不得使用固定时间窗口猜测；发现失败不得采用未验证候选；身份不得是 URL；权限与授权保持 fail-closed。`tests/run_tests.py` 同时运行宿主集成合同测试（重复 URL 多条目、pushState/replaceState、乱序/迟到提交、标签 ID 复用、文档隔离）。

## Phase 8.6 原生库与内核版本修复

**宿主 JNI 加载。** `NativeLoader` 和 `HostNativeProbe` 通过 `ModuleNativeLibrary` 从 LSPosed 模块 APK 读取对应 ABI 的库。在 Chrome 私有目录创建临时文件，打开写描述符，在写入第一个字节前移除写权限。复制后核对长度与 CRC，原子替换同目录的目标，再核对只读状态并调用 `System.load`。旧文件即使已经映射也不会被截断。CRC 用于检测复制错误，APK 身份由独立的安装验签确认。两次真机冷启动均测得两个文件为 `0400`，SHA-256 与模块内条目相符，Chrome 进程有对应的可执行映射。两项 WebContents 探测均恢复为 `AVAILABLE`。

**扩展恢复与版本来源。** 首次覆盖时，原生服务在恢复已安装扩展的 `minimum_chrome_version` 字段时中止。Android 的 `version_info::GetVersionNumber()` 读取 `ApkInfo` 的浏览器版本名，`base::Version` 无法解析产品版本 `0.9.0-alpha.1`。真实崩溃位置为 `minimum_chrome_version_checker.cc:43`，宿主随后报绑定超时。即使产品版本能解析为数字，也不能用它判断 Chromium 的扩展兼容性。

生产目标用上游 `process_version` 从锁定的 `//chrome/VERSION` 生成四段内核版本。主进程在 `attachBaseContext` 通过 `ApkInfo.setBrowserPackageInfo` 设置专用的浏览器信息，沿用安装包的包名、版本码和应用信息。隔离子进程沿用上游父进程传递机制。Android 安装版本、握手身份、调用方授权和上游最低版本检查保持独立。新增的 DEX 静态检查要求存在锁定的内核版本字符串，实际取值路径另由有存量扩展的真机恢复验证。[来源清单](../../provenance/upstream-provenance.json)中的 `runtime_chromium_version` 记录依赖。

**[保留数据覆盖记录](../../artifacts/official-chrome-phase86-in-place-upgrade.json)。** 两次安装都先逐包验签，再用 `adb install-multi-package -r` 同时替换，随后核对已安装 APK 摘要。第二次为同版本修复，Runtime 的原生 ELF 标识未变，两个 APK 的摘要和 Loader 中的运行时摘要均更新。两次冷启动均得到新会话、两个原始注册项和通过的必需能力报告。宿主自身的 `extensions.menu` 仍为 `UNSUPPORTED`，`extensions.webui` 仍为 `DEGRADED`。另外实测了移植菜单、弹窗、真实标签中的 NativePage、对应导航条目及两条扩展记录。管理页和编辑器首次读取无障碍树仅见容器，返回前台后读取成功，尚未验证首次附着时的可用性。

## Phase 8.6 升级前的宿主与运行时

[2026-12-19 复验](../../artifacts/official-chrome-phase86-upgrade-baseline.json)使用既有生产双包。三次冷启动均观察到 Chrome 与运行时进程更换、会话更新、服务端先提交握手再发送 HELLO_ACK，以及 ACTIVE 状态下的健康请求。最终 18 项引擎能力为 AVAILABLE，注册表恢复两项。每轮用新增目标 ID 辨认测试标签，按主框架 loaderId 核对响应和文档更换，按执行环境的 uniqueId 分别核对隔离环境。管理入口经宿主 TabCreator 新建 `chrome-native://extensions/` 标签，运行时打开 `chrome://extensions/`，原生页面附着 Surface 并匹配初始导航条目。两条扩展记录均从 Android 无障碍树复核。

**宿主能力仍不完整。** `NativeLoader.extractLoaderLibrary` 与 `HostNativeProbe` 将库写入宿主私有目录，调用 `System.load` 时文件仍可写。三次冷启动在这两条路径均报告 `Attempt to load writable file`。实测两个文件模式为 0600，字节与已装 Loader APK 中对应库一致，宿主映射中均未发现它们。宿主报告将 `webcontents.is_destroyed` 和 `webcontents.is_incognito` 标为 UNSUPPORTED，前者为必需项，故 `ok=false`。本次未改文件模式或放宽校验。报告中的 `extensions.menu` 检查宿主原有桥工厂，`extensions.webui` 记录宿主缺少原生 WebUI 配置。实际移植菜单与 NativePage 另按界面和运行时对象核对。

**文件选择器和会话中断。** 初次选包时系统退出信息为 `FREEZER / FREEZER BINDER TRANSACTION`，随后出现 Binder 发送失败和新会话。重连后一次安装得到 `Extension prompt decision: false` 和 `error_type=3, error_detail=22`，未写入安装记录。没有证据确定具体拒绝条件或与冻结的因果关系。重新冷启动两进程后，通过两次独立提示完成签名包安装。后台冻结和确认期间的断连恢复仍需单独验证。

## 2026-12-17　Phase 8.6 用户选择本地签名包

**入口和传输**　官方 Chrome 的上游扩展菜单页脚增加一个同布局的文件选择入口。Android 的 `ACTION_OPEN_DOCUMENT` 返回单个 `content:` URI。宿主只接管发起选择的 Activity 和本次随机请求码的结果。文件只读取一次，大小上限 32 MiB，在 Chrome 私有缓存计算 SHA-256。通过已鉴权的同一连接和代次按 96 KiB 分块交给运行时，收端核对偏移、总大小和摘要。运行时不接收 Android URI，宿主不接收运行时对象。Chrome 调用方不能走验收驱动的静默安装路径。

**安装和更新**　`CrxInstaller` 验证 CRX3 的签名和扩展 ID。首次安装使用 `ExtensionInstallPromptClient`，上游 `PermissionsParser` 和 `PermissionMessageProvider` 生成权限消息与细节，宿主复用 Android 安装对话框的权限容器和条目。文件头的 ID 只用于查找更新候选。上游设置页对已有包不重复询问安装意图，因此宿主在开始更新前先展示已安装实例的名称、ID、当前版本，并要求明确确认。更新只允许内部安装位置，降级检查和权限提升后的重新启用由 Chromium 处理。

**确认通道**　一次只挂起一个决定。确认事件只发布到按 Binder 调用方签名选出的官方 Chrome 会话。回复必须匹配连接、代次和一次性随机标识，原生侧在消费时核对运行时代次与 Registry 中的原实例。宿主 20 秒关闭未操作的对话框，运行时 22 秒后取消未决请求。管理页移除还要求当前可见的管理页保持不变。对话框失焦、断连、身份不匹配或未收到肯定答复都不授权操作。上游派生记录见 `android_extension_package_prompts`。

## 2026-12-17　Phase 8.5 大型内容脚本与宿主就绪

原版 Dark Reader 的两个隔离脚本大小分别为 2,181 和 371,054 字节。最初安装与 Worker 启动成功，脚本加载却因原先每组 80 KiB 限制而失败。放宽整组资源上限后，仍需区分临时兜底样式与动态主题。验收同时核对两个元素的计算背景色、动态主题标记、变量样式表、关闭后的原色以及刷新后的状态。

### 有界传输

上游资源加载器按清单顺序读取每组最多 32 个文件，原始内容合计不超过 1 MiB。JSON 数组最多 2 MiB。编码后不超过 80 KiB 的数组沿用原协议。大数组固定为不可变的 UTF-8 字节流，每次只将至多 60 KiB 编为 Base64。每次续读校验已鉴权的宿主会话、环境令牌、扩展实例、访问权限和精确的下一字节偏移。发送最后一块后释放字节流。租约、单次消息、Binder 帧上限均保持原值。

宿主逐块检查偏移、总量与长度，收齐后严格解码 UTF-8、解析完整数组、复查文件数量和原始字节上限，最后按顺序对已经过文档证明的隔离上下文执行脚本。跨块的多字节字符、错序、重复、截断和总长度变化由主机合同测试覆盖。

### 扩展 API 与冷启动

恢复的 Worker 可在握手完成、宿主绑定标签桥之前请求标签。服务启动后的前 5 秒，仅无参数的只读快照允许等待宿主就绪，首次选中已鉴权的 Chrome 后，重试必须仍是同一个 peer 和代次。创建标签和框架查询不重放。宿主不可用、代次改变或超时均返回错误。

`tabs.get` 从同一真实普通窗口快照中按 ID 取唯一标签，与 `tabs.query` 共用 URL、标题的权限检查。普通窗口可以匹配 `windowType: "normal"`。锁定版 Chromium 的 `TabsQueryFunction::MatchesTab` 将 `discarded`、`frozen`、`autoDiscardable` 三个过滤条件放在 `ENABLE_EXTENSIONS` 内。实际 Android 制品仅开 `ENABLE_EXTENSIONS_CORE`，按上游不应用这三个条件，也不返回猜测的生命周期值。调用方不能依赖这三个条件筛选标签。

`fontSettings.getFontList` 采用锁定版 Chromium 的 Android 分支，保留扩展分发器的功能和权限检查。返回上游通用字体族列表。来源见 `android_extension_font_list`。首次点击探测中见到的 `startsWith` 报错仍未定位。原包名称、ID、页面选择器与样式断言仅用于测试和记录。

### 弹窗状态与并发

三个扩展同时运行时，接收端曾在分发前因并发请求过多拒绝弹窗状态查询，导致宿主提前关闭弹窗。宿主仅为只读的 `state` 查询处理显式 `BACKPRESSURE`，在后台线程分别等待 40 和 80 毫秒，复核原连接及代次后重试，沿用同一弹窗 ID。断连、超时、鉴权错误及有副作用的请求均不重试。没有更改并发上限。新版 loader 通过三扩展回归，未确认复测期间是否再次触达上限。

## 2026-12-17　Phase 8.4 扩展文档与并发消息

`tabs.create` 使用上游生成的参数类型。目前只接受当前扩展自身的前台 `chrome-extension://` 页面。运行时检查调用扩展实例和 Origin，通过鉴权会话请求宿主。宿主在 UI 线程核对唯一普通窗口、活动 TabModel 和 opener，通过 Chrome 的 TabCreator 建立真实标签并复查对象、位置与选中状态。新反向方法与查询方法分别注册，握手后禁止修改。

地址栏中的随机路由和运行时签发的一次性票据相互独立。宿主同时校验 Tab 对象、路由、会话与代次。运行时只接受官方 Chrome 兑换，票据 15 秒后失效，消费时再次检查启用的扩展实例。NativePage 承载扩展 WebContents。主框架导航、重定向和无加载器提交均检查目标归属。`tabs.getCurrent` 结合调用方 WebContents 的绑定和实时宿主快照返回当前标签。

并发实验曾出现页面已变蓝而测试端未收到回报的情况。另一个标签的 `Fetch.enable` 超时阻塞了处理 `Fetch.requestPaused` 的工作线程。目标附加和已暂停请求现分开调度，后者仍串行走原有规则求值。复验验证了回传、刷新、开关和未匹配路径。刷新时还观察到三个无权限的空命名上下文。探针单独统计它们，检查其中没有 runtime、脚本标记或测试变量，并要求三个具有扩展身份的上下文各自独立。

同一组制品已完成公网、编辑器和并发复验。编辑器检查要求 `tabs.getCurrent` 与活动标签查询的标签、窗口一致，原网页在编辑期间隐藏。系统返回后，原调试目标必须重新可见、获得焦点且主文档加载标识不变。使用 Android 输入法时，通过真实输入连接提交文本，并核对名称、CodeMirror 内容与网页计算样式。

在单独的验收版用例中，探针连接两份签名测试扩展各自的 Service Worker，记录活动标签。重新加载同一 URL 后要求标签 ID 保持、文档 ID 更新、执行环境不复用，并从每个 Worker 向先前记录的文档 ID 调用 `tabs.sendMessage`。两次都得到接收端不存在的错误。生产版不开放扩展调试端口。[复验记录](../../artifacts/official-chrome-phase84-recheck.json)

## 2026-12-17　官方 Chrome 主文档中的隔离内容脚本

### 从提交到执行

1. `HostTabBridge` 观察实际导航提交。只有能核对当前普通标签、WebContents、提交条目和主 RenderFrameHost 的 HTTP(S) 文档可以发起准备请求。Chrome 的反向查询读取真实 TabModel。受信任会话来自签名校验，验收驱动不能调用 `engine.content.exchange`。不从 URL 或工具栏点击推断授权。
2. `chromorph_content_world.cc` 在运行时 UI 线程读取已启用的 ExtensionRegistry 项，调用 `PermissionsData::CanRunContentScriptOnPage` 和 `UserScript::MatchesDocument`。只处理清单中声明为 ISOLATED、document_start 的 JavaScript，通过 `LoadAndLocalizeResources` 读取扩展文件。每组最多 32 个文件，大小与传输规则见上方 Phase 8.5。
3. Android 发布构建可能把 Java 隔离环境参数折叠成常量。HostFrameQuery 只在主框架的该隔离环境放置一次性随机值。ContentScriptHost 用 Chrome 自身的 CDP 接口筛选目标并在非默认主框架环境查验随机值。URL 只用于缩小候选范围。每个扩展使用独立的 `Page.createIsolatedWorld`，不授予通用访问权限。在交付绑定和源文件前重新核实原 `uniqueContextId` 并删除随机值。后续求值始终指定独立环境的唯一 ID。
4. `content-transport.js` 在隔离环境内把同扩展 JSON 消息、回调和连接操作送至宿主。宿主使用签名会话、运行时代次和独立端口令牌进行有界交换。扩展身份、源 URL、标签、文档及接收范围来自受信任的原生记录。没有通过普通网页的 DOM 事件或主世界公开转发接口。
5. 生产补丁 `0005-authenticated-remote-content-ports.patch` 为 Chromium MessageService 增加原生远端主框架来源和接收端。发送方必须是绑定扩展的内容脚本，普通 renderer 的来源校验保持原样。Worker 唤醒、路由、投递和断开仍走 MessageService 与 MessagePort。反向 `tabs.sendMessage` 只允许同扩展和唯一匹配的标签、框架和可选文档。单条数据上限 48 KiB，一次最多 32 条。单次响应超时 10 秒，未续期的环境 20 秒后失效。

同文档导航沿用执行环境，更新地址时重新校验文档、同源和权限。跨文档重新匹配。每次交换重新核实扩展实例与权限，失效的端口不能向后续文档投递。一个扩展脚本加载或消息交换失败时，其余扩展分别处理。

### 框架树和验收边界

包含 iframe 的网页最初可以运行主框架脚本，但 `webNavigation.getAllFrames` 因无法确认完整树而拒绝，弹窗只剩两个不可操作的 AX 节点。现逐项核实 RenderFrameHost 的主框架、全局 ID 反查、非隐身状态及同一进程。对于多框架页面，再在已核实的 CDP 会话查询 `Page.getFrameTree`，核对主框架、加载标识、数量和父子关系。子框架标识跟随 frame，文档标识跟随 frame 和 loader。对外只传逻辑 ID。无法确认完整树、有跨进程子框架、超过 32 个框架或权限不足时仍拒绝返回。

实测只覆盖普通 HTTP 主文档、一个同进程 srcdoc 子框架的枚举及真实原包的样式往返。执行发生在提交校验后，不能保证先于网站首段脚本。子框架注入、其他 run_at 阶段、动态注册、MAIN 环境、跨扩展消息及完整 API 覆盖均未验收。交换采用轮询，多标签的耗电和延迟仍需评估。

只有显式可调试的构建启用 Android 对端校验的本地 DevTools 套接字。验收脚本在原版弹窗中提交样式数据。生产包无该入口，通过原有 Chrome 工具栏与 AX 控件完成开关。具体步骤见[复验网页样式](../COMPATIBILITY.md#复验网页样式)。[真机读数](../../artifacts/official-chrome-stylus-styles.json) · [生产静态检查](../../artifacts/phase8-extension-content-static.json)

## 2026-12-16　Chrome 159 真机验证与第三方扩展边界

[真机检查明细](../../artifacts/official-chrome-g82-159-device.json) · [制品与静态检查](../../artifacts/phase8-extension-g82-159-static.json) · [Stylus 实测](../../artifacts/official-chrome-third-party-stylus.json)

### 从安装到弹窗

原版第三方 CRX3 首先触及了原先单次 IPC 安装的大小限制。每个已鉴权的客户端现在有独立的 `CrxUpload`，只接收顺序块，每块最多 96 KiB，单包上限 32 MiB，过期时间两分钟。完成时校验传输散列，再交给上游 `CrxInstaller` 校验签名、扩展 ID 和清单。会话关闭时清理未完成的暂存文件。验收驱动从编译期嵌入的资源中读取原包。

Worker 启动时曾因 `storage.sync` 不可用而中断。GN 直接编译上游扩展存储实现，独立配置接入 `StorageFrontend`、`SyncStorageBackend` 和配额控制。`SyncValueStoreCache` 仅去掉浏览器账号同步服务的启动请求。签名夹具在两个命名空间写入同名键，强停重启后分别读回。未提供云同步。

### 只读宿主查询

- `ExtensionFunctionRegistry` 注册只读查询。运行时经当前会话反向请求一次宿主快照。服务端按 Binder UID 和签名 ACL 选择唯一官方 Chrome 客户端，回复时再核对 peer 和代次。每次最多 32 个未完成请求，2.5 秒超时，服务停止时取消。
- Loader 在主线程通过稳定 JNI 方法的签名观察真实 `TabModel` 实例。归档模型没有活动索引。多窗口、隐身、Custom Tab、恢复中、数据不一致或超出 IPC 大小限制均拒绝。冷启动早期的导航提交通过唯一匹配的当前 `WebContents` 登记标签。
- `tabs.query` 支持活动状态、固定状态、索引、当前窗口和 URL／标题筛选等子集。`windows.getCurrent` 和 `windows.getLastFocused` 仅支持可确认的单一普通窗口。URL 和标题要求同一标签、文档和已提交条目，筛选和输出共用 Chromium `PermissionsData` 权限判定。没有据此授予 `activeTab`。无法核实的过滤条件返回错误。
- 该轮 `webNavigation.getAllFrames` 只支持已核实的单框架 HTTP(S) 文档。次日增加同进程子树验证。
- `TabsHooksDelegate` 直接使用上游实现。无内容脚本接收端时，`MessageService` 断开端口。接入只读窗口和框架信息后，原版弹窗出现 35 个节点，其中 7 个支持点击。

### 真机验收口径

生产版执行导航检查，验收版执行驱动相关检查。二者的原生库哈希一致。TalkBack 开启时由另一无障碍服务对可见的 Chrome 控件执行 `ACTION_CLICK`。本轮没有评估人工触摸探索手势或语音输出。测试配置已移除，原配置和设备输入、无障碍设置已恢复。


## Phase 8.2 RemotePage 交互边界（2026-12-13）

管理页与 action popup 是两类宿主 Surface，但交互语义必须完全一致。Phase 8.2 建立单一的 `RemotePageBridge`：每个存活页面会话在宿主视图（管理页 `TextureView`、popup `SurfaceView`）上绑定一个 bridge，输入法、文本选择、无障碍与焦点只走这一条边界。

### 有界通道与状态镜像

- `RemotePageChannel` 每页只有一个 in-flight 请求：运行时按真实 `InputConnection` 的顺序执行编辑命令，宿主不能并发灌入组合更新。队列上限 24；队满时优先丢弃最旧的 `set_composing_text`，仍满则明确拒绝该操作，不无界增长。被合并或丢弃的请求都以空结果回调，调用方不会失联；被拒绝的请求同时向 IME 返回 `false`（通道关闭或队满绝不伪装成功），宿主镜像的乐观更新也只在请求被接受后应用，失败不会留下页面从未收到的文本。
- 线协议：具体 `InputConnection` 操作名放在 `ime_op`，线上 `op` 统一为 `ime_command`（`editing_command`/`selection_state`/`a11y_snapshot`/`a11y_action`/`ime_editor` 各自独立）。宿主的 IME 连接关闭（失焦、视图替换）不产生任何运行时请求——运行时的 `"close"` 只表示“销毁该 popup/页面”。
- `RemoteTextMirror` 只保存有界窗口（每侧 4096 字符）的文本、选区与组合区间，负责回答 IME 在主线程上的同步查询（`getTextBeforeCursor`、`getSelectedText`、`getExtractedText`、`getSurroundingText`、caps mode）。编辑先乐观更新以保证输入反馈不阻塞；运行时返回的 `seq` 快照是权威状态，旧 `seq` 或没有 `seq` 的响应被拒绝。
- 文档代次双端校验：每次非 same-document 提交同时递增运行时 `Session.documentGeneration` 与宿主 `mDocumentGeneration`；导航事件携带运行时代次数值，宿主按值对齐（不会因为先从响应中得知提交而重复计数）。写请求（`ime_command`/`editing_command`/`a11y_action`）携带宿主代次，运行时在**执行前**拒绝陈旧代次；每个响应携带运行时权威代次，宿主丢弃旧文档的迟到状态并从更高代次对齐。旧文档的操作不会污染新文档，错过导航事件也能自愈。
- 提交与代次的顺序屏障：`ChromorphPopup::DidFinishNavigation` 在提交回调内**同步**调用 Java，而不是投递任务；代次在同一 UI 线程、所有页面交互请求之前推进，因此提交之后到达的旧代次写请求必然被拒绝。已提交的导航是真实事件，按提交顺序全部上报，不再用“新导航已开始”的 epoch 丢弃先前提交的报告（丢弃会让运行时已推进代次而宿主从未失效旧镜像）。宿主从任意响应中看到更高代次时执行与导航事件相同的失效路径：关闭宿主 `InputConnection`、清空镜像与宿主代次、取消 ActionMode、失效 AX 并重新查询编辑器，绝不让旧文档的镜像留在新代次之下。
- 运行时的 `onInputConnectionCreated` 在显式编辑器查询期间被抑制：查询本身已经返回新状态，不再向宿主发布 `created` 事件，避免“宿主查询 → 运行时建连 → created → 宿主再查询”的无界 IPC 回环。

### IME：真实 `ImeAdapterImpl`／`InputConnection`

- 运行时 `RemotePagePeer.install` 用 `ImeAdapter.fromWebContents` 取得真实 `ImeAdapterImpl`，把它的 `InputMethodManagerWrapper` 换成结构化事件出口；`ime_editor` 通过 `focusedNodeEditable()` 与 `onCreateInputConnection(EditorInfo)` 创建/复用真实 `ThreadedInputConnection`，返回 IME 需要的 inputType/imeOptions/hint/初始选区。
- 宿主 `RemoteInputConnection` 实现平台 `InputConnection` 契约：`commitText`、`setComposingText`、`finishComposingText`、`setComposingRegion`、`deleteSurroundingText(InCodePoints)`、`setSelection`、`performEditorAction`、`sendKeyEvent`、批量编辑与光标更新全部转发到运行时真实连接；`performContextMenuAction` 的 selectAll/cut/copy/paste 走 `WebContentsImpl` 的 `selectAll/copy/cut/paste`。运行时暂不暴露的完成/纠正/内容提交显式返回 false（fail-closed）。
- 批编辑在会话层按上游语义镜像：上游 `ThreadedInputConnection.beginBatchEdit()/endBatchEdit()` 断言专用 IME 线程，不能从 UI 线程分发器调用；运行时维护相同的嵌套层数，批内抑制 `updateSelection` 事件，最外层关闭时通过真实 `ImeAdapterImpl` 请求新的文本输入状态（与上游 `endBatchEdit` 相同）。上游 `commitText("\n")` 内部的 batch 断言路径同样被替换为上游语义的等价序列：清空组合区后发送软键盘 Enter 键事件。
- 焦点链：页面的 `ImeAdapterImpl` 需要输入法时发布 `show/restart/hide` 事件；宿主先查询编辑器快照，再 `requestFocus()`，`restartInput()` 让框架用已就绪的镜像创建宿主 `InputConnection`，最后 `showSoftInput()`。软键盘绑定的是宿主视图的真实连接，编辑仍由页面自己的 `ThreadedInputConnection` 执行。
- `updateSelection` 事件携带的文本、选区与组合区间经 `seq` 快照回填镜像并调用 `InputMethodManager.updateSelection`；宿主不维护第二套编辑器，也没有隐藏 `EditText`、逐字符 JS 注入或模拟按键。编辑命令的响应只确认执行与代次，不携带 UI 线程上可能滞后的 `ThreadedInputConnection` 缓存快照；权威状态只来自适配器的真实 `updateSelection` 事件，避免陈旧快照覆盖宿主乐观镜像。

### 文本选择与原生编辑命令

- 宿主视图的手势检测器在长按后查询运行时 `SelectionPopupControllerImpl.hasSelection()/isFocusedNodeEditable()/getSelectedText()`；只有真实存在选区或焦点可编辑节点时才显示平台 `TYPE_FLOATING` ActionMode。
- ActionMode 菜单项使用 `android.R.string.selectAll/cut/copy/paste` 的本地化文本；点击后由 `WebContentsImpl` 执行真实编辑命令，和 Chrome 自身的选择菜单走同一语义。平台的浮动工具栏可能把放不下的菜单项折叠进 overflow，菜单本身始终包含完整动作。管理页与 popup 共用同一实现。

### 无障碍：`WebContentsAccessibilityImpl` 真实 AX 树

- release 运行时通过 `WebContentsAccessibilityImpl` 的平台 provider 获取根节点，用 `getChildIdsForExperiment` 遍历真实子节点并从父子边建立父索引。节点的角色、文本、动作和边界均来自上游 provider。根未就绪时返回 `pending`。
- 宿主 `AccessibilityNodeProvider` 把运行时节点 id、父子关系、角色 class、文本/描述、动作 id、状态 flags 与 bounds 映射到宿主视图；viewport 取自宿主 Surface 的物理尺寸（运行时 `ApplySize` 同样以该尺寸驱动 WebContents `OnSizeChanged`），因此 bounds 以宿主视图尺寸缩放并加屏幕偏移。绝对滚动动作的 `ACTION_ARGUMENT_SCROLL_AMOUNT_FLOAT` 经 `scroll_amount` 转发给真实 provider。`performAction` 对 click/focus/accessibility-focus/set-text/set-selection/scroll 先让宿主视图取得输入焦点，再把动作转发给真实运行时 provider；无障碍焦点事件按节点 id 发送。
- 已发布的节点集合只做原子换入：失效或禁用时替换为新集合，绝不原地 `clear()` 正在被系统无障碍交互线程遍历的 map。
- 刷新有界：仅在存在真实无障碍服务或触摸探索时运行，同一时刻最多一个快照在途，间隔 1 s；动作后 120 ms 触发一次。内容哈希覆盖节点集合、文本、描述、角色、flags、bounds 与动作，文本编辑和动态 DOM 变化会发出 `TYPE_WINDOW_CONTENT_CHANGED`。没有截图/OCR、硬编码语义或手工 DOM 重建。

### 国际化与主题

- 宿主绑定运行时服务时传入当前 `Locale` 与 `Configuration.UI_MODE_NIGHT_*`；运行时在启动原生栈前应用 `Locale.setDefault`/`LocaleList.setDefault` 与 `Configuration`，上游 WebUI 用它自己的资源与字符串渲染，不自译译文。未传 extra 时保持运行时自身系统区域与主题。

### 生命周期

- popup 关闭先 `RemotePagePeer.dispose`（关闭真实连接）、销毁 Surface 与宿主 bridge；管理页代理销毁时保留运行时页面供标签恢复复用，但 bridge、IME 连接、ActionMode 与 AX 缓存随视图释放。
- 管理页与 action popup 的每次提交主框架导航都由 `ChromorphPopup::DidFinishNavigation` 上报（真实 `NavigationEntry` 唯一 id 与 same-document/reload/replaceState 标志）；宿主用同一事件失效 IME/AX 状态，popup 只消费代次变化，管理页同时镜像宿主标签条目。
- Binder 断开或运行时死亡时，交互请求返回 `engine not attached`/明确错误；宿主不重放旧操作。文档变化、连接代次与页面 id 在提交和交付两端校验。

### 门禁

AGENTS.md 新增永久门禁 16：IME、文本选择与无障碍必须走真实 `ImeAdapterImpl`/`ThreadedInputConnection`、`WebContentsImpl` 编辑命令、`SelectionPopupControllerImpl` 与 `WebContentsAccessibilityImpl`，禁止隐藏 `EditText`、`WebView` 模拟、逐字符 JS 注入、截图/OCR 或手工 DOM 语义模型。`architecture_gates.py` 的 `remote_page_interaction_stays_native` 检查运行时来源必须使用上述真实类、loader 视图必须实现 `onCreateInputConnection` 并绑定 `RemotePageBridge`，并拒绝 WebView/EditText/JS 注入形态。

## 架构固化与上游自动同步（2026-12-13）

### 源码所有权划分

| 所有权 | 位置 | 规则 |
| --- | --- | --- |
| 上游 Chromium | `upstream/chromium/src` | 只读取；任何修改必须来自声明补丁栈 |
| Thorium 扩展补丁 | `patches/vendor/thorium` | 上游补丁文件原样保留，sha256 固定 |
| 派生／生成源码 | `engine/` 暂存目录、`provenance/`、GRIT 产物 | 构建时从本仓库复制或生成，不手改上游 |
| Chromorph 补丁 | `patches/chromorph` | 显式、最小、可逆、可复现 |
| 嫁接层 | `loader/`、`engine/extension_apk` 适配器 | 只做宿主适配、委派和跨版本发现 |

### 补丁栈

- `chromorph-production`（7）：`thorium-runtime`（3）+ `chromorph-core`（4）。
  - Thorium 仅保留 `android-extensions-support`、`allow_manifest_v2_extensions`、`android-extensions-opt-in-ui`。审计时在干净树上逐一移除其余 7 个补丁并重新构建：`gn gen` 通过，但缺少 opt-in UI 的 `IDS_EXTENSIONS_ANDROID_DISABLED_*` 字符串时 `chromorph_extensions_ui.cc` 编译失败；补齐这 3 个后，arm64 编译、链接与 APK 打包全部通过。其余 7 个只改浏览器产品 UI／品牌／DevTools 文件，不在生产闭包内。
  - `chromorph-core`：`.gn` exec_script 允许项、扩展 renderer 移除 `//chrome:resources` 依赖，以及 M159 全树 `gn gen` 会解析的两个 webui test assert。
- `chromorph-engine-build`（16）：完整 `cem-minimal-extensions`（10）+ `chromorph-core`（4）+ manifest 校验与 `//:default` 两个 reference-only 补丁。
- `chromorph-legacy`（18）：历史 reference runtime／EngineHost 集成，仅用于复现 Phase 7 制品，不得进入生产依赖。

构建脚本不再修改上游：`tools/build/*.py` 只暂存本仓库源码、写输出目录的 `args.gn`，并在构建前用 `--verify-applied` 校验补丁状态。唯一允许修改上游的入口是 `tools/sync/apply_patches.py`，它提供 journal、dry-run、冲突检测、幂等保护和干净树重建。

### 可复现性证据

在干净 pinned checkout 上应用 `chromorph-legacy` 的 18 个补丁后，333 个应修改文件的 SHA-256 与规范清单逐一一致（`fail=0`），随后恢复为 `chromorph-production` 的 7 补丁树。该结果写入 [clean-reconstruction.json](../../artifacts/clean-reconstruction.json)。生产 APK 的静态门禁同时验证：非 debuggable、ACL 仅官方 Chrome、唯一 exported 组件为鉴权 Service、0 浏览器产品目标。

### 上游监视、同步与构建工作流

| 工作流 | 触发 | 行为 |
| --- | --- | --- |
| `upstream-watch.yml` | 每日／手动 | 只读比较锁与 Chromium Android stable、Thorium main；漂移时更新单个 issue，不写锁 |
| `upstream-sync.yml` | 手动 | 在 self-hosted 大机器检出候选 tag，探测全部补丁栈；全部 clean 才写锁、更新栈 pin、重生成 provenance，并在 `upstream-sync/<tag>` 分支开 PR；冲突时不写锁、不推 main |
| `runtime-build.yml` | 手动／复用 | 从干净 pinned 树构建生产 runtime APK 与 release loader APK，校验 host pin／哈希／隔离门禁；acceptance 为独立可选 job 与独立制品 |
| `compatibility-matrix.yml` | 每周／手动 | 重新构建后输出 GN 闭包、ELF、manifest、IPC、安全、宿主接口与未知版本降级证据；可选真机 host probe |
| `native-engine-build.yml` | 手动 | 已归档为 reference-only；其 `cem_engine` 或完整 Chrome APK 不再作为生产制品 |

`synchronize` 流程永不直接推 `main`；`tools/sync/run_sync_drills.py` 对冲突检测、候选锁生成与 provenance 重建做有界演练，证据见 [upstream-sync-drills.json](../../artifacts/upstream-sync-drills.json)。

### 生产安全

- 运行时 APK 默认 `debuggable=false`；`debuggable_apks=false` 显式固定，acceptance 通过 GN 参数临时开启并单独输出。
- 生产 ACL 只含 `com.android.chrome`；`dev.cem.ipcdriver` 仅存在于 acceptance ACL。
- loader 默认 release：不打包 `assets/acceptance/**`、不编译 `AcceptanceHarness`，并对 APK 做静态门禁。
- 生产制品不包含 EngineHost 负载；`runtime-build.yml` 会显式检查 APK 条目中无 `enginehost`。

## 运行时错配与身份边界

本节记录 2026-12-18 对 Loader、运行时、宿主适配器和 IPC 代码的只读审查结论。它不改变既有真机记录，也不把尚无自动测试覆盖的缺口写成已完成。

### 当前身份链

新版 `0.9.0-alpha.1` 已从实际开发签名 APK 核对版本化握手标识 `chromorph-extension-runtime-g5-159-0.9.0-alpha.1`、协议 1 与 Runtime 摘要；以下旧版配对记录仅为历史基线。

1. **Loader pin**：构建时 `build_extension_apk.py` 写入 `host.properties`，并在构建模块时嵌入 `assets/engine/host.properties`。最初审查的 Phase 8.2–8.6 构建中字段只有 `package`、`action`、`signer_sha256`、`engine_build_id`、`protocol_version`，生产值为包名 `org.chromorph.extension_runtime`、action `org.chromorph.extension_runtime.IPC`、build id `chromorph-extension-runtime-g5-159`、协议 1。`0.1.0-alpha.1` 的构建脚本已将 staged `ENGINE_BUILD_ID` 追加产品版本（形式为 `chromorph-extension-runtime-g5-159-0.1.0-alpha.1`，versionCode `524289`），并在 `host.properties` 追加最终运行时 APK 的 `runtime_sha256`；发行静态校验 `tools/release/apk.py::inspect_pair` 已在开发签名双包上核对最终 APK 摘要与该字段。**正式签名双包仍待构建和验证。** 缺少或畸形 pin 拒绝绑定；signer 必须为 64 位十六进制。**运行期 `EngineHostConfig` 当前只解析并比较包名、action/signer、`engine_build_id` 与协议版本，不读取 `runtime_sha256`，也不在 Chrome 进程内重新哈希运行时 APK。**
2. **客户端绑定**：`EngineBridge.packagePinned()` 只确认运行时包存在且安装包签名证书摘要等于 pin；`connect()` 用显式 action 和包名绑定 Service。没有运行时版本码、APK 文件摘要、ELF Build ID 或构建风味校验。
3. **服务端鉴权**：运行时 `ExtensionRuntimeService` 与实际 `EngineIpcService`/`AuthPolicy`/`ClientAcl` 要求正确 action；对确认、安装、内容交换、文档票据等方法按 Binder calling UID 做 ACL（生产 ACL 仅 `com.android.chrome` + 签名，uid 0 拒绝，未知 UID/包/证书不符、ACL 缺失或畸形均拒绝）；每事务再次核验 UID，反向回调只接受运行时 UID。透明边界本身是 fail-closed 的。
4. **握手**：`IpcPeer` 在每帧检查协议版本；服务端依次校验 authenticator、HELLO `protocol`、HELLO `engine_build_id`、宿主 identity 结构完整性（package、version、process ABI、signer、base/split APK 摘要、native build id、versionCode、provider schema、resolver version、splits）和 resume token；客户端校验 ACK 的 `engine_build_id` 与 `session_id`。`required_capabilities` 只随 HELLO 发送，服务端没有据此拒绝；客户端也没有在 `finishAttachment` 因必需能力缺失而中止握手。
5. **宿主版本**：`HostAdapterRegistry` 对 `159.0.8154.58` 有精确 tag 的 `Chrome159StableAdapter` 声明，但其 `verified()` 为 false 且返回空能力；真机 `159.0.8154.107` 实际走 `GenericChromeAdapter`（匹配 official/beta/dev/canary 包名），hooks 仍安装、能力逐项探测并 fail-closed。宿主 identity 结构不完整会拒绝连接，但运行时不会因为宿主 Chrome 版本或 APK 摘要不在锁定的 159.0.8154.58 范围而拒绝整个 attach。

### 错配行为矩阵

| 错配场景 | 当前行为 | 结果与缺口 |
|---|---|---|
| 运行时未安装、包名错或签名与 pin 不符 | 客户端 `packagePinned()`/绑定失败；统一进入 `failed(reason)` | 不会完成握手；但仍按重试策略重复尝试，最终只有日志和 `compatibility.json` |
| 调用方不在 ACL、ACL 缺失/畸形、uid 0 | 服务端鉴权失败（`AUTH_DENIED` 或更早的绑定拒绝） | fail-closed，不泄露扩展数据；客户端不会区分确定性拒绝与暂时性失败 |
| 协议帧版本不符 | `IpcPeer` 抛 `VERSION_MISMATCH`，发 ERROR 帧并关闭 | fail-closed，但客户端再次绑定重试；没有专门提示 |
| 运行时 `engine_build_id` 不同 | 服务端或客户端抛 `BUILD_MISMATCH` | fail-closed；需要重新构建配对 loader 与运行时；当前同样经过盲重试 |
| 签名相同但运行时 APK 是旧 Phase、验收版或同签名不同构建 | 旧固定 build id 下 pin 只比签名、build id 与协议，**握手通过**；`0.1.0-alpha.1` 产品版本化 build id 使仅含旧后缀的运行时触发 `BUILD_MISMATCH`，但同版本的验收版或同 build id 不同构建仍通过 | **核心缺口仍在运行期**：loader 无法读取 APK 摘要或区分生产/验收风味；发行静态校验（尚未完成正式执行）可拦截被收入发行流程的错误配对，但不替代运行期校验 |
| 运行时能力表缺少必需项 | HELLO 携带 `required_capabilities`，但服务端不强制；客户端继续完成 attach 并把能力标为 UNSUPPORTED/DEGRADED | 只有 `ENGINE_EVENT_BROADCAST`、`ENGINE_RUNTIME_MESSAGE`、`ENGINE_EXTENSIONS_PAGE`、`ENGINE_DNR_EVALUATE` 四个桥接点按能力显式门控；其余调用方可能只在请求时收到错误 |
| 官方 Chrome 升级或换构建 | `GenericChromeAdapter` 仍安装 hooks，能力分别探测；identity 完整即可 attach | 无版本硬门禁；不匹配能力 fail-closed，但 UI 可能仅表现为缺少入口或请求失败 |
| Host identity 不完整 | 客户端仍注册宿主侧已解析能力并报告；但连接阶段因结构不完整被服务端拒绝 | 不连接到猜测的宿主；其余能力按探测结果继续工作或不支持 |
| 重复/并发连接或会话过旧 | 每 UID Binder session、session id/generation/resume 校验；旧代次请求拒绝 | 鉴权与代次语义成立；跨进程 peer/session 失败仍只通过日志和报告体现 |

### 重试与诊断

- `HostAttachment` 的 `MAX_CONNECT_ATTEMPTS = 4`：首次为 attempt 0；失败后按 `RECONNECT_BACKOFF_MS` 的前三项等待 2 秒、5 秒、15 秒再试，合计最多 4 次。失败原因无论是暂时性的运行时未就绪，还是确定性的签名/ACL/pin/build/protocol 不匹配，都会走同一重试路径。
- 每次连接/握手有 15 秒超时（`IpcPeer` 握手超时）；尝试耗尽后记录 `CEM engine reconnect exhausted ... engine capabilities remain invalidated`，并把引擎能力标为失效，**直到 Chrome 进程重启**才会重新走完整挂载流程。
- 没有用户可见的错配对话框或版本提示；诊断只落在 logcat（`CEM`）和 `/data/user/0/com.android.chrome/files/cem/compatibility.json`。
- 现有 JVM `CapabilityIpcTest` 覆盖了服务端无 authenticator → `AUTH_DENIED`、客户端/服务端 `BUILD_MISMATCH`、协议帧 `VERSION_MISMATCH`、握手能力协商和 identity 不完整拒绝。发行静态配对检查工具 `tools/release/apk.py` 已核对实测开发双包的 `runtime_sha256` 与 pin 一致。正式签名双包尚未验证。**缺少**针对“同 build id 不同 APK/Phase/验收版”的运行期错配、必需能力缺失必须拒绝、重试耗尽恢复以及设备端生产/验收运行时配对区分的自动测试。

### 使用与后续要求

在当前版本，安装、更新与排障必须按[安装指南](../INSTALLATION.md)核对同一次构建的 loader 与生产运行时，并确认没有安装验收版或测试驱动；任一侧更新后 force-stop Chrome。`0.1.0-alpha.1` 的构建脚本已准备把产品版本写入发行版 build id 并在 pin 中携带供发行静态校验的 `runtime_sha256`，；[增量构建实验](../../artifacts/release-readiness.json)已完成开发签名双包静态配对，但正式构建和真机验证仍未完成，代码层面的运行期加固方向仍未实现：让 Loader 在设备上校验 APK 摘要/版本或独立构建配对 ID、区分可重试与确定性错配、让必需能力缺失 fail-closed，并增加用户可见诊断；这些尚未实现，且 `0.1.0-alpha.1` 真机未测、当前没有可下载发行包，不应在发布说明中暗示已经解决。

## 构建与复现

使用当前 Chromium checkout 和其固定 GN、Ninja、Clang、Android SDK／NDK。对于新环境，先按项目上游同步流程准备源码和补丁。正式构建入口使用单独输出目录，原有 EngineHost 与 Reference APK 构建入口继续为历史基线服务。

当前生产构建（补丁栈必须已应用）：

```bash
python tools/sync/apply_patches.py --verify-applied --stack chromorph-production
python tools/build/build_extension_apk.py --jobs 8
python tools/build/build_module.py --release \
  --engine-host-pin builds/engine/extension-apk-arm64/host.properties
python tools/analysis/architecture_gates.py --strict
```


```bash
python tools/build/build_extension_runtime.py --gen-only --with-smoke
python tools/build/build_extension_runtime.py --with-smoke --jobs 6
python tests/run_extension_runtime_smoke.py \
  --out builds/engine/extension-runtime-arm64 \
  --json artifacts/phase8-extension-runtime-smoke.json
```

第一条生成 GN 图，已在空输出目录和增量目录分别验证。构建脚本核验 `upstream.lock` 中的 Chromium 提交，再将 `engine/extension_runtime` 暂存至上游树的同名目录。第二条编译并输出 ARM64 `.so`、PAK、ICU、LLD map、冒烟工具及哈希清单。第三条在已连接的 ARM64 Android 设备执行八项检查，删除该驱动创建的临时目录后请求休眠。连接多台设备时用 `--serial` 选测试设备。

G3／G4 Service-only APK 的构建与证据：

```bash
python tools/build/build_extension_apk.py --gen-only
python tools/build/build_extension_apk.py --jobs 6
python tools/analysis/extension_apk_static.py \
  --output artifacts/phase8-extension-g4-static.json
# 已连接设备执行，2026-12-12 G4 真机 19/19 通过：
python tests/run_extension_g4_smoke.py \
  --serial <serial> --json artifacts/phase8-extension-g4-smoke.json
# 历史 G3 最小路径，真机 14/14 通过：
python tests/run_extension_apk_smoke.py \
  --json artifacts/phase8-extension-apk-smoke.json
# 仅从现有制品刷新构建清单，不重新编译：
python tools/build/build_extension_apk.py --manifest-only
```

构建脚本把 `engine/extension_apk` 暂存到上游树，按 `engine/configs/cem_extension_runtime.args.gn` 写参数，先生成 GN 图再调度 Ninja，成功后执行 APK 静态检查并写 `extension-apk-manifest.json`。静态证据工具读取 APK、ELF、JNI 生成文件和 `gn desc --all` 输出，覆盖结构、签名、JNI 与闭包四类断言。

本机使用增量复用完成本次 ELF 和冒烟工具的真实编译及链接。对比参考输出与新目标的 Ninja 展开命令后，22,963 条相同命令已有产物，工具变化集中于生成 linker map 的宿主工具。新对象、PAK、`.so` 和冒烟程序用 Ninja 生成的命令实际执行，链接响应文件由对应 Ninja 节点和 GN 变量生成。系统 Ninja 与 Chromium 固定 Ninja 的日志格式不同，分析期间参考输出的 `.ninja_log` 丢失，参考 APK、ELF 和 `.ninja_deps` 仍在。完整 `ninja` 调度与干净目录重编另需验证。今后对缓存使用 checkout 内的 Ninja，并给不同产物配置独立输出目录。 [制品清单](../../artifacts/phase8-extension-runtime-build.json)

### 重新生成证据

```bash
src="$PWD/upstream/chromium/src"
ref="$PWD/builds/engine/reference-apk-arm64"
run="$PWD/builds/engine/extension-runtime-arm64"
gn="$src/buildtools/linux64/gn"
ninja="$src/third_party/ninja/ninja"
mkdir -p logs

"$gn" desc "$ref" '*' --format=json --root="$src" > logs/phase8-reference-gn.json
"$gn" desc "$run" '*' --format=json --root="$src" \
  --root-target=//engine/extension_runtime:runtime_artifacts \
  --root-pattern='//engine/extension_runtime:*' > logs/phase8-production-gn.json
"$ninja" -C "$ref" -t query lib.unstripped/libchrome.so > logs/phase8-reference-ninja-query.log
"$ninja" -C "$run" -t query libchromorph_extension_runtime.so > logs/phase8-production-ninja-query.log
"$ninja" -C "$ref" -t compdb cxx cc > logs/phase8-reference-compdb.json
"$ninja" -C "$run" -t compdb cxx cc > logs/phase8-production-compdb.json
nm -C --defined-only "$ref/lib.unstripped/libchrome.so" > logs/phase8-reference-elf-symbols.log

python tools/analysis/extension_runtime_closure.py \
  --reference-gn logs/phase8-reference-gn.json --runtime-gn logs/phase8-production-gn.json \
  --reference-ninja logs/phase8-reference-ninja-query.log --runtime-ninja logs/phase8-production-ninja-query.log \
  --reference-compdb logs/phase8-reference-compdb.json --runtime-compdb logs/phase8-production-compdb.json \
  --reference-elf "$ref/libchrome.so" --runtime-elf "$run/libchromorph_extension_runtime.so" \
  --reference-symbols logs/phase8-reference-elf-symbols.log \
  --runtime-map "$run/lib.unstripped/libchromorph_extension_runtime.so.map.gz" \
  --output "$run/extension-runtime-closure.json" \
  --summary artifacts/phase8-extension-runtime-closure.json
```

完整报告的 `reference_graph` 与 `production_graph` 包含每条直接边。从目标沿边走访即可恢复传递集。`dependencies` 为逐项复核的分类及所有权决策，含目标的直接依赖、传递数量、对象证据和同步影响。未来新增目标时应优先补充影响初始化、权限或产品边界的分类说明。

## 已测体积与后续性能口径

| 场景 | APK 文件大小 | APK 中 ARM64 `libchrome.so` | 原生核心制品 |
|---|---:|---:|---|
| A · 官方 Chrome 158 已抓取的两个 APK | base 230,592,792 B，split_chrome 8,409,295 B | 207,227,464 B | 无 Chromorph 独立运行时 |
| B · Phase 7 完整 EngineHost 验收构建 | 373,360,476 B | 228,002,376 B | 完整浏览器运行时与扩展系统 |
| C · Phase 8 manifest 核心 | 当前为独立 ELF、PAK 和 ICU 数据 | 生产闭包排除 `libchrome` | ELF、语言及 schema 资源、ICU 体积见制品清单 |
| D · Phase 8 G3 Service-only APK | 206,008,468 B（debug） | 172,886,600 B（已剥离；未剥离约 486 MB） | 独立 ELF，含 Content 与 Blink，无 `libchrome`；体积偏大源于 `symbol_level=1`、完整 V8／Blink 代码与 content 浏览器 Java 闭包 |
| E · Phase 8 G4 Service-only APK | 209,203,348 B（debug） | 175,966,792 B（已剥离；未剥离约 493 MB） | 在 D 的基础上加入 javaless renderer、MV3 SW、storage、DNR、关联接口与多扩展隔离；Build ID `8a606651b47de771` |
| F · Phase 8 G5 Service-only APK | 209,367,267 B（debug） | 176,032,328 B（已剥离；未剥离约 493 MB） | 生产运行时 IPC 全量接入：管理、storage、action、event、runtime.message、DNR 求值、重启恢复；官方 Chrome loader 已切换；Build ID `222013caf5d11774` |
| G · Phase 8 G8／G6 action Service-only APK | 209,957,091 B（debug；验收与生产 ACL 同尺寸） | 176,425,544 B（已剥离；未剥离约 493 MB） | 在 F 的基础上接入真实 CRX3 安装（`CrxInstaller` + utility `unzip::UnzipperImpl`）、typed sandbox 签名错误、prefs 落盘后发布与 `kInternal` 重启恢复；并移植 action API、action 图标/badge IPC 与按 UID 的 binder 会话路由；Build ID `cbeff15d544bee5c` |

表中为 APK 文件及其 ZIP 条目大小。安装占用、进程 PSS／RSS、CPU、线程数、电量、冷启动、SW、Popup、IPC 与 DNR 延迟需在 G3/G4 运行路径上用同一设备、官方 Chrome 版本和工作负载重新测量；G4 已有真实 Service、Content browser、扩展 SW renderer 与 DNR 静态规则，但仍无 Popup 或页面负载。核心制品大小与完整使用场景的占用分别记录。 [G4 构建清单](../../artifacts/phase8-extension-g4-build.json) · [历史运行时制品清单](../../artifacts/phase8-extension-runtime-build.json)

## 门禁状态与后续接入点

| 门禁 | 状态 | 下一份验收证据 |
|---|---|---|
| G1 | 两套配置的真实 GN 闭包、Ninja 链接输入、编译数据库、参考 ELF 和生产 map 已生成。25 个重点目标分类 | 新 BrowserContext、renderer 和 UI 目标加入后扩充依赖分类及初始化证据 |
| G2 | 独立 manifest 核心 ARM64 GN 目标、库、资源和冒烟程序已实际生成 | 走标准 Ninja 完整调度，接入独立应用服务构建、CI 和制品发布 |
| G3 | 原生 manifest 核心在 Android shell 成立 | 独立 Content embedder、真实 BrowserContext、ExtensionSystem 和 Registry |
| G4 | 安装、存储、MV3 SW、静态 DNR 与重启持久化真机 19/19 通过；多扩展隔离与 `LocalFrameHost` 已按上游接线，待 G5 夹具 | 扩展上下文间消息、动态规则、事件唤醒、多扩展与页面承载在 G5–G7 验收 |
| G5 | 生产运行时接入完成：官方 Chrome M2–M9 102/102 + M3b 5/5 通过（2026-12-12），生产 ACL 拒绝验收驱动 4/4；管理/storage/action/event、宿主能力、tabs、CDP、DNR 执行与页面↔SW 消息均在 `org.chromorph.extension_runtime` 上重跑 | G6–G9：上游 UI 移植、Popup/管理页、CRX3/CWS、多版本与审计；动态 DNR 与 incognito UI 分支仍待覆盖 |
| G6 | 工具栏入口与菜单管理切片真机 12/12、action 按钮与 badge 17/17 通过（2026-12-12）：官方 Chrome `toolbar_buttons` 条内呈现上游 `chrome_extension` 图标入口与真实 action 按钮，菜单以 M159 `extensions_menu` 结构移植并经 `engine.extension.list` 读取真实 registry，行内开关经 `engine.extension.enable/disable` 完成禁用→刷新→恢复，action badge/icon/click 经 `engine.extension.action` 贯通 | `ExtensionsMenuMediator`/coordinator 完整移植、管理入口；Popup 与 `chrome://extensions` 归 G7 |
| G7 | action popup 跨进程承载真机 9/9、工具栏 action 溢出与菜单执行真机通过（2026-12-12）；`chrome://extensions` 入口真机 4/4（2026-12-13），同日承载由 `PopupWindow` 改为同窗口标签内容区 `SurfaceView` 并真机 10/10（焦点保持、Chrome 菜单、入口/返回/深链、横竖屏、重启恢复、菜单开关）；后续 Phase 8.2 已补 IME/无障碍/文本选择，Phase 8.3 已补主文档 Content Script 隔离世界与消息通道 | 固定/取消固定与拖拽顺序、popup 内链接、页面内部 replaceState 与地址栏同步；子框架注入、其他 `run_at`、MAIN world、跨扩展消息等仍待覆盖 |
| G8 | 签名 CRX3 安装、运行与重启恢复真机 19/19 通过（2026-12-12）：上游 `CrxInstaller` 校验 CRX3 签名与 ID，MV3 SW 外部消息/storage、typed 签名拒绝、prefs 重建与卸载均通过；同构建 M2–M9 102/102 + M3b 5/5 + G6 action/badge 17/17，生产 ACL 4/4、生产 M9 9/9；Phase 8.6 已补本地文件选择、上游权限/更新确认与手动更新，并完成 Stylus/Dark Reader 部分兼容验收 | CWS 下载/更新后端与商店一键/自动更新，普通网页第三方样式更多站点与完整编辑器选项；动态 DNR 仍待覆盖 |
| G9 | 当前 manifest 目标已通过生产 GN 产品依赖门禁；本表不是发布就绪声明 | 应用清单、组件、进程、资源及 A/B/C 性能审计；运行时错配加固与许可证/发布材料另见本章及[许可证与分发义务](../LICENSE_COMPLIANCE.md) |

### 迁移完成功能的验收约束

- M1–M2 迁移时保留构建 ID、调用方证书、每事务 UID、连接代次和取消语义。分别验证断连、进程死亡和关键帧队列背压。
- M3–M4 使用真实 Registrar、Registry、StorageFrontend、ExtensionAction、EventRouter 和 RulesetManager。为安装、禁用、重载及卸载记录 operation ID，并将状态与完成通知绑定到同一操作。
- M5–M6 先从 `Tabs` 建立宿主接口。存活校验基于 `HostObjectRegistry`。事件投递按扩展分发，在确定无痕授权和 `tabs`／主机权限后决定 URL、标题等敏感字段。
- M7–M8 沿用有范围限制的 CDP 验收作为参考。新网络执行合同将官方 Chrome 请求身份、暂停生命周期与全局多扩展 DNR 优先级一起验证。
- M9 分别处理外部消息和扩展内容脚本。校验发送方及文档身份，撤销权限时即时失效，覆盖多扩展匹配。生产日志遵循最小披露。
- UI 接入应采用锁定的 Chromium／Thorium 源文件、GRIT 字符串、布局、资源、模型及 coordinator。将上游源码出处与适配层分开记录。Popup 和管理页以真实扩展页面生命周期和授权为验收基础。

## G5 迁移结果（2026-12-12）

生产运行时在 `engine/extension_apk/` 内直接复用上游对象，不新增 API 语义：

| IPC 方法 | 上游实现 | 验收 |
|---|---|---|
| `engine.extension.list` / `.get` | `ExtensionRegistry` | M2 19/19 |
| `engine.extension.install` / `.uninstall` / `.enable` / `.disable` / `.reload` | `UnpackedInstaller` → `ExtensionRegistrar::AddNewOrUpdatedExtension`，`ExtensionService` 禁用/启用/卸载 | M3 12/12，含重启后 `unpacked_restores_in_progress` 完成与 id 恢复 |
| 重启恢复 | recorded unpacked path 重放 `UnpackedInstaller`；delegate 覆盖 `GetDisableReasonsOnInstalled` 继承真实 prefs 禁用原因 | M3 12/12 + M3b 5/5（禁用状态跨重启保持） |
| `engine.extension.storage` | `StorageFrontend` + profile 的 `ValueStore`；`operation_results` 按 `operation_id` 保存终态 | M4 storage 10/10 |
| `engine.extension.action` | `ExtensionActionManager` + 移植的 action API；`op=get` 返回真实 badge/icon，`op=click` 派发 `action.onClicked` | M4 capabilities 12/12；G6 action/badge 17/17 |
| `engine.event.dispatch` / `.broadcast` | `EventRouter::DispatchEventToExtension` / 广播 | M4 12/12，SW 记录事件 |
| `engine.runtime.message` | `MessageService::OpenChannelToExtension`，native-app 端点 + 自定义 `MessagePort` 收集 `sendResponse`；取消/超时/淘汰经 `CloseChannel` 释放真实通道 | M9 9/9 |
| `engine.dnr.evaluate` | `CompositeMatcher` / `RulesMonitorService`；`WebRequestPermissions::CanExtensionAccessURL` 提供真实 `PageAccess` | M4 与 M8 12/12 |

实现位置：`extension_runtime_jni.cc` 的 `Native*` 入口只做请求解析、代次校验和线程切换；`NativeExtensionEngineRuntime.java` 负责 staging 解包、operation 轮询与 capability 表；`ChromorphExtensionLoader` 负责 `UnpackedInstaller` 回调。宿主 pin 仍由 `assets/engine/host.properties` 与 `host.properties` 构建注入，loader 的 hook 保持反射与特征匹配。

G5 修复三个阻断级问题：

1. `ChromorphExtensionLoader::OnExtensionInstalled` 原为空实现，`UnpackedInstaller` 完成后扩展不进入 registry。现调用 `registrar_->AddNewOrUpdatedExtension(...)`，安装、重载和重启恢复共用同一路径。
2. `MessageService` 构造时从 `ExtensionsAPIClient::Get()->GetMessagingDelegate()` 取委托，运行时未覆盖时返回 nullptr，`OpenChannelToExtension` 在 `MaybeGetTabInfo` 空指针崩溃（native tombstone，`message_service.cc:629`）。现由 `ChromorphMessagingDelegate` 提供无 tab、禁用扩展→native messaging 的显式实现。
3. 验收脚本的 LevelDB WAL 解析只接受 FULL 记录。单条 storage 写入恰好跨 32 KiB 块边界时被拆成 FIRST/LAST 片段，导致 worker 已写盘但证据读不到。现按块重组 FIRST/MIDDLE/LAST；该修复只在测试辅助层，不进入生产闭包。

独立复核后修复四个重要问题：

4. 安装与 storage 共用 `last_operation` 槽，且等待方只比对方法名。并发完成会互相覆盖，后续请求也会覆盖尚未读取的旧结果，失败的新请求还可能读到同方法的陈旧成功。现每次异步操作分配单调 `operation_id`，完成回调把终态写入有界的 `operation_results` 表，启动响应携带该 id，等待方只读取自己的条目；正在读取的结果不会被后续操作覆盖；同步的卸载/启用/重载不再写表。
5. 重启恢复把已禁用扩展当作重新安装：默认 delegate 的 `GetDisableReasonsOnInstalled` 返回空集并覆盖持久化的 `DISABLE_USER_ACTION`。现覆盖该方法，复用 `ExtensionRegistrar::GetDisableReasonsOnInstalled` 继承 prefs 原因，并按 Chrome delegate 处理 corruption 与 requirement 标志；M3b 以真实进程重启验证。
6. 消息取消、TTL 过期和 16 项容量淘汰只删除 pending 表项，不关闭 `MessageService` 已建立的通道，导致通道与 lazy keepalive 泄漏。现 pending 记录保存 opener `PortId`，在取消/过期/淘汰时于释放锁后调用 `CloseChannel`；同时按请求的 `timeout_ms` 投递真实 UI 线程超时任务，结果码为 `TIMEOUT`。
7. DNR 求值原无条件设置 `params.has_host_access[id]=true` 并传 `PageAccess::kAllowed`，绕过扩展自身 host 权限。现与 `RulesetManager::ShouldEvaluateRulesetForRequest` 及上游 `testMatchOutcome` 一致：经 `PermissionHelper` 与 `WebRequestPermissions::CanExtensionAccessURL` 计算真实 `PageAccess`，`WithHostAccess` 规则集在 denied 时不求值，block/allow 仍按上游可见性规则处理，并在结果中返回 `evaluated` 与 `page_access`。

运行边界：运行时仍无 Activity、无浏览器产品符号、闭包 0 个浏览器产品目标；扩展→native messaging 显式 DISALLOW；生产 ACL 仅含官方 Chrome。动态 DNR、incognito UI 分支、扩展菜单/Popup/管理页与第三方 CRX 未在 G5 覆盖。 [G5 生产静态证据](../../artifacts/phase8-extension-g5-production-static.json) · [M2–M9 证据](../../artifacts/official-chrome-m2.json) · [M3b 禁用跨重启](../../artifacts/official-chrome-m3-disable-restore.json)

### 发行构建的资源边界

[发行预检](../RELEASE.md#全量与增量的资源预检)只为已有完整缓存的 APK 打包调整内存、磁盘和并发预算。普通原生编译和链接仍按全量资源检查。独立的断网无密钥初始化仅允许从空目录执行，采用实测冷编译资源预算。每次打包均保留生产 GN 闭包检查和最终双 APK 身份核验。开发工作区的演练不会产生发行缓存标记，也不能证明正式签名或真机验收通过。

本机无密钥构建通过[主动拉取控制器](../RELEASE.md#本机主动拉取的隔离演练)核对受保护主分支和 GitHub CI，构建沙箱不持有 GitHub 认证信息，不接收来自 PR 的命令。该措施只保护构建环境，不改变 Chrome 与扩展服务之间的信任边界。
