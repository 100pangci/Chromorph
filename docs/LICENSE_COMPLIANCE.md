# 许可证与二进制分发义务调研

**调研日期**：2026-12-18
**范围**：本仓库的许可证记录、实际构建出的扩展运行时 APK 与 LSPosed Loader APK 中可观察到的第三方组件，以及公开分发二进制前需要补齐的材料。
**性质**：工程与合规材料清单，不是法律意见；商业发布或许可证解释应由负责发布的主体确认。

## 1. 结论摘要

1. **项目自身**以 **GPL-3.0-or-later** 发布，根目录 `LICENSE` 是 GPLv3 全文。公开分发 APK 属于 GPLv3 意义上的目标代码分发，必须同时满足 GPLv3 的对应源码、许可证文本、版权与修改声明等义务；如设备被认定为 GPLv3 的 User Product，还需评估 GPLv3 的安装信息（Installation Information）要求。
2. **源码仓库里的第三方记录只覆盖直接上游来源**：`NOTICE` 与 `licenses/SOURCES.json` 目前只列 Chromium、Thorium、Xposed API、Titanium、Vanadium 五项。它们没有覆盖编译进运行时 APK 的 Chromium 第三方依赖、FFmpeg、ICU、Skia、HarfBuzz、FreeType、数据库/压缩库、AndroidX、Kotlin 以及 Java/Android 运行库等。
3. **实际 APK 中没有发现随包许可证/归属材料**：检查生产运行时 APK 条目，没有 `LICENSE`、`NOTICE`、`credits` 或 `about_credits` 条目；Loader APK 同样没有随包许可证文本。Chromium 构建输出中虽然生成了约 9.3 MB 的 `about_credits.html`（本地检查到 755 个 product 条目），但它**没有被打包进 APK**，而且应按本项目的实际 GN 闭包和依赖版本重新生成，不能直接当作最终清单。
4. **FFmpeg 是特别需要注意的组件**：运行时构建参数启用了 `media_use_ffmpeg=true`、`media_use_libvpx=true`、`proprietary_codecs=true` 和 `ffmpeg_branding="Chrome"`，FFmpeg 被静态链接进单一运行时 `.so`。FFmpeg 通常以 LGPL-2.1-or-later 为主（具体启用的组件需按构建配置核实），LGPL 对静态链接和可替换/重链接、对应源码、许可证文本及反向工程调试权有额外要求。当前分发材料未体现这些义务。
5. **当前状态：尚不具备直接公开分发二进制的完整材料。** 在补齐逐 APK 的第三方 BOM、许可证与版权文本、Chromium credits / NOTICE、GPLv3 对应源码提供方式以及 LGPL/FFmpeg 合规方案之前，不应把现有 APK 当作已满足分发义务的发布物。仓库中的源码自身可以继续按 GPL-3.0-or-later 分发。

## 2. 仓库已有什么

### 2.1 项目许可证与现有记录

| 文件 | 现状 | 评价 |
|---|---|---|
| `LICENSE` | GNU GPL v3 全文（GPL-3.0-or-later） | 项目自身许可证文本已存在 |
| `NOTICE` | 项目版权与 GPL 声明；列五项第三方项目；商标声明 | 只覆盖直接上游项目；没有运行时第三方 BOM；未说明二进制分发材料缺口 |
| `licenses/SOURCES.json` | 五个 source 条目：Chromium、Thorium、Titanium、Vanadium、Xposed API；`release_policy.required_attribution` 也只列这五项 | 面向源码/补丁同步的索引，不能代表 APK 内全部第三方组件 |
| `licenses/` 文本 | `BSD-3-Clause.txt`、`Apache-2.0.txt`、`GPL-2.0.txt` | 缺少 ICU/Unicode、FFmpeg/LGPL、HarfBuzz、Skia、FreeType、zlib、libpng 等大量随运行时分发的许可证文本或统一 notices 汇总 |
| `provenance/upstream-provenance.json` | 记录本仓库对上游派生组件/移植资源的来源和适配关系 | 是来源证明，不是完整的第三方许可证 bill of materials |
| `patches/vendor/thorium/` | 从 Thorium 引入的补丁，BSD-3-Clause；一项凭证已脱敏并注明 | 补丁再分发需要保留版权与许可证声明 |

现有 CI 只会检查 `LICENSE`、`NOTICE` 非空，`licenses/SOURCES.json` 可解析，以及每个 source 的 `license_file` 存在；`tools/sync/verify_upstream.py` 也只核对锁文件与五项上游许可证。**这些检查不能证明二进制分发合规。**

### 2.2 实际 APK 内容检查

检查对象为本地构建的生产运行时与 release Loader（`builds/` 下产物，不入库），结果是事实记录，不是发布清单：

- **运行时 APK（约 213 MB）**：包含 `lib/arm64-v8a/libchromorph_extension_runtime_apk.so`（约 177 MB）、`classes.dex` / `classes2.dex` / `classes3.dex`（合计约 23.7 MB）、`assets/icudtl.dat`（9,121,744 B）、`assets/snapshot_blob_64.bin`、`assets/chromorph_extension_runtime.pak`、`assets/chromorph_strings_*.pak`、`assets/engine-host/acl.properties` 等；**没有任何随包 `LICENSE` / `NOTICE` / credits / about_credits 条目**。
- **原生库可观察到的组件**：ICU 78、V8、Skia、HarfBuzz、FreeType、SQLite、LevelDB、Abseil、protobuf、BoringSSL/OpenSSL 相关实现、FFmpeg（`avcodec_*` / `avformat_*`）、Opus、libjpeg-turbo 等字符串与符号。列名来自二进制探测，不是完整清单；最终应以 GN 许可证闭包和实际链接输入交叉核对。
- **DEX 可观察到的组件**：Chromium Java 层、AndroidX（core、appcompat、fragment、recyclerview、privacysandbox 等）、Kotlin 标准库/协程/序列化以及 Android/系统提供的类。部分 Android 类只是平台引用，不应误列为随包分发的库；需通过编译依赖闭包区分。
- **构建参数**：`engine/configs/cem_extension_runtime.args.gn` 中 `media_use_ffmpeg=true`、`media_use_libvpx=true`、`proprietary_codecs=true`、`ffmpeg_branding="Chrome"`、`enable_extensions_core=true`、`debuggable_apks=false`、`enable_rust=true` 等。
- **Loader APK**：同样没有随包 `LICENSE` / `NOTICE` 文本；包含移植的上游扩展 UI 资源（例如上游安装对话框布局 XML 带有 Chromium Authors 版权头）和 Java 派生代码。`loader/lsposed/third_party/api-82.jar` 是仓库中提交的 Xposed API 编译期 jar；发布前还需确认 Loader APK 没有嵌入不属于它的 Xposed 实现类，并在需要时附 Apache-2.0 声明与文本。

### 2.3 Chromium 生成的 credits 不是已交付材料

在本地 Chromium 构建输出目录中可以找到 `gen/components/resources/about_credits.html`（约 9.3 MB，检查到 755 个 product 条目），内容包含 Abseil、AndroidX、BoringSSL、FFmpeg、FreeType、HarfBuzz、ICU 等项目。它说明 Chromium 的许可证工具链能够生成详尽 credits，但：

1. 它不在 APK 或发布包的可见材料中；
2. 它是针对 Chromium 构建树生成的，未必等于 `chromorph_extension_runtime_apk` 与 Loader 的实际依赖闭包；
3. 单纯把上游大文件复制进仓库并不自动满足每项许可证的文本保留、源码提供或 LGPL 要求。

发布流程应根据实际目标（运行时与 Loader 分别）重新生成并审核 credits/BOM，将所需材料随 APK、发布包和在线文档一并交付。

## 3. 各类许可证义务

| 组件/类别 | 许可证（以源码包内 LICENSE 为准） | 二进制分发时的核心义务 | 当前缺口 |
|---|---|---|---|
| Chromorph 自身 | GPL-3.0-or-later | 提供对应源码（含作为目标代码分发时生成、安装、运行所需的构建脚本/配置/补丁/接口定义等）；附 GPL 全文；保留版权/修改声明；不得增加禁止用户行使 GPL 权利的额外限制；评估 User Product 的安装信息要求 | 尚无发布时对应源码包与书面提供方式；`NOTICE` 未说明完整发布材料 |
| Chromium 及其第三方组件 | Chromium 为 BSD-3-Clause；其第三方组件各自不同（BSD、MIT、Apache-2.0、Unicode、ISC 风格、zlib/libpng 等） | 在文档/随包材料中重制版权、条件和免责声明；按各项许可证保留 notices 与许可证文本；部分许可证要求源码或修改说明 | APK 和发布包内无 credits/NOTICE/许可证文本；`licenses/SOURCES.json` 未列出这些二进制组件 |
| Thorium 补丁与派生 | BSD-3-Clause | 保留版权声明、条件和免责声明；补丁再分发需保留声明 | 现有 `BSD-3-Clause.txt` 与补丁来源记录已存在，但需纳入统一发布材料 |
| FFmpeg / libvpx / Opus / 编解码相关 | FFmpeg 通常 LGPL-2.1-or-later（需按配置确认是否启用 GPL 部分）；其他组件各有许可 | 提供 LGPL 全文与对应源码；若静态链接，按 LGPL 要求提供使接收者能够用修改后的库重新链接的适当材料（例如目标文件或等效方式）；不得禁止为调试修改而进行反向工程；确认实际启用的配置和组件许可 | 当前静态链入 `.so`，无 LGPL 文本、源码或重链接材料；未记录实际 configure/GN 配置与启用组件清单 |
| ICU | Unicode License V3 | 保留版权与许可声明；通常需随分发提供 Unicode 许可文本 | 未有对应文本/notices 条目 |
| Abseil、protobuf、AndroidX、Kotlin 等 | Apache-2.0（以各自源码为准） | 附 Apache-2.0 文本；保留版权/归属 notices；如修改文件需标明；保留任何 NOTICE 文件内容 | 仓库有 `Apache-2.0.txt`，但未逐项列出 APK 内组件及 NOTICE 汇总 |
| HarfBuzz、Skia、FreeType、libjpeg-turbo、SQLite、LevelDB 等 | 各自许可证（MIT/BSD/公共领域等，需逐项确认） | 保留相应版权、条件和免责声明；部分项目要求附带许可证文本 | 未纳入 BOM/随包 notices |
| Xposed API | Apache-2.0 | 编译期依赖；如分发 jar 或嵌入类，附许可证、保留 notices/修改声明；如未嵌入 APK，确认构建产物确实不含其实现 | `NOTICE`/`SOURCES.json` 声称仅编译期使用且未嵌入，发布前需对最终 APK 复核 |
| Titanium / Vanadium | GPL-2.0（仅参考） | 现有记录声明仅参考、未复制代码，因此无直接二进制分发义务；如后续实际复制代码，需要重新评估 GPL-2.0 兼容性与源码义务 | 保持记录与实际代码一致；不要在不说明来源的情况下复制 |
| 商标 | 不适用 copyright | 保留 Chromium/Google Chrome/Android 商标归属声明；不得暗示官方背书；不重分发 Chrome/Chromium 二进制 | `NOTICE` 已有商标声明 |

### 3.1 GPLv3 的对应源码

公开分发 APK 时，至少需要确保接收者能够按 GPLv3 获得对应源码。工程上应准备：

- 本项目全部源文件、补丁栈（包括 `patches/` 中应用的补丁）、生成脚本、GN 参数与构建说明；
- 编译目标代码所需的接口定义、资源来源说明和许可证文本；
- 明确的源码提供地址或书面要约，期限与方式符合 GPLv3；
- 不把发布材料限制为禁止再分发或不提供源码的渠道；
- 如发布物被认定为 GPLv3 §6 的 User Product，评估是否需提供安装修改后版本所需的信息（例如解锁/刷写信息；Android 上可能涉及签名与系统限制，不能想当然认为不适用）。

### 3.2 FFmpeg 与 LGPL

`media_use_ffmpeg=true` 与 `proprietary_codecs=true` 意味着运行时可能带有 FFmpeg 及特定编解码支持。发布前必须：

1. 从实际构建配置（GN args、FFmpeg config headers、链接输入）确认启用的功能和对应许可证是 LGPL-2.1-or-later 还是含 GPL 组件；
2. 如果按 LGPL 分发，附 LGPL 全文和对应 FFmpeg 源码，并为静态链接场景准备符合 LGPL 的重链接材料/方式；
3. 保留允许用户为调试修改库而进行反向工程的条款，不得在最终用户协议中禁止；
4. 另行评估 H.264/AAC 等编解码的专利许可问题；开源许可证不自动授予专利许可；
5. 不要仅凭“Chromium 上游也这样发”推断本项目已满足义务；上游 Chrome 可能有自己的许可与商业安排，不能自动覆盖独立项目。

## 4. 发布前必须补齐的清单

在当前打包与发布流程之外，以下事项需要在允许公开分发前完成并留档：

- [ ] 为 `org.chromorph.extension_runtime` 和 `org.cem.loader` 分别生成机器可读的第三方组件 BOM，来源为实际 GN/Java 编译依赖闭包，并与 APK 内容核对；
- [ ] 根据 BOM 收集每个组件的许可证全文、版权声明和 NOTICE，生成可随包、随发布包和在线访问的 notices/credits；
- [ ] 将许可证与归属材料纳入 APK assets 或明确的随包文档，并在 README/应用内可见位置提供入口；不要把 `about_credits.html` 只留在构建目录；
- [ ] 更新 `NOTICE` 与 `licenses/SOURCES.json`，准确区分“仓库源码/补丁”与“二进制 APK 内第三方组件”，保留向后兼容的现有 schema 字段并补充分发包 BOM 的索引；
- [ ] 准备 GPLv3 对应源码包/源码地址及许可证文本，覆盖本项目、补丁、构建配置和必要的第三方源码提供义务；
- [ ] 完成 FFmpeg/LGPL 的配置核查、许可证文本、源码与重链接方案；评估编解码专利；
- [ ] 复核最终 Loader APK 不含未声明的 Xposed 实现类，以及其移植的 Chromium UI 资源保留版权声明与相应许可证；
- [ ] 检查发布包不含测试驱动、验收 ACL APK、签名私钥、设备数据或调试凭据；
- [ ] 由发布负责人复核 `docs/RELEASE.md` 与 `docs/SIGNING.md`（由发布负责人单独维护）中的发布步骤与本清单一致。

## 5. 尚未完成与边界

- 本次调研只做了仓库文件检查、APK 条目/字符串检查和构建参数阅读，**没有**运行完整的 Chromium GN 许可证闭包工具，也没有逐类反编译所有 DEX 或确认每个第三方组件的准确版本与许可证；
- 没有对 Android 系统库（由设备提供、不随 APK 分发）与真正打包进 APK 的 AndroidX/Jetifier 等依赖做最终分类；
- 没有提供或修改任何打包脚本、工作流、`docs/RELEASE.md` 或 `docs/SIGNING.md`；
- 在补齐上述材料并完成发布前审查前，当前二进制只能视为研究构建，不应标记为已完成许可证合规分发。
