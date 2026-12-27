# 安装指南

**目标发行版本（尚未发布）：`0.9.0-alpha.1`**。发布后将通过 [GitHub Releases](https://github.com/100pangci/Chromorph/releases) 提供发布包、`SHA256SUMS` 和发布说明；发布流程与校验方法见 [RELEASE.md](RELEASE.md)，签名与证书校验见 [SIGNING.md](SIGNING.md)。**当前尚未完成正式构建与发行静态配对校验，尚未创建 `v0.9.0-alpha.1` tag，也没有可下载的 GitHub Releases 制品；请先按第 2 节从锁定源码自行构建。**

> **保留数据升级前请核对两份 APK。** `0.9.0-alpha.1` 的早期开发构建恢复扩展时会崩溃。修复后的同版本开发双包已完成[真机覆盖复验](../artifacts/official-chrome-phase86-in-place-upgrade.json)。按包分别核验新旧证书，核对配对摘要，安装后按第 4 节验证。证书不一致时停止覆盖，保留原数据。

本文说明如何在已 root、安装 LSPosed 的 Android 设备上安装并配对 Chromorph 的研究原型制品。计划中的发布包应包含 `ChromorphExtensionRuntime-arm64.apk`、`Chromorph-LSPosed-arm64.apk`、`build-manifest.json`、`compatibility.json`、`LICENSE`、`NOTICE`、`THIRD-PARTY.txt`、`SOURCE.txt`、`provenance.json`、`RELEASE-NOTES.md` 和 `SHA256SUMS`（当前尚无下载包）；发布后从 Releases 下载时先按 [SIGNING.md](SIGNING.md) 与 [RELEASE.md](RELEASE.md) 校验，再安装。

> 这是研究原型，不是生产级浏览器扩展平台。先阅读[兼容性矩阵](COMPATIBILITY.md)和[已知限制](../README.md#guide-5)。官方 Chrome 仍是唯一的完整浏览器；Chromorph 不重打包、不替换官方 Chrome 的签名或包名。

## 1. 已测试环境

| 项目 | 已验证或锁定值 | 说明 |
|---|---|---|
| 目标发行版本 | `0.9.0-alpha.1`（versionCode 4718593） | 仅开发签名双包完成覆盖复验，正式签名双包待验证 |
| 设备 | Android 17 / SDK 37，arm64-v8a | 此前真机基线；运行时 APK `minSdk 29`、`targetSdk 37`；只构建了 arm64 |
| 宿主 | 官方 Google Chrome `com.android.chrome`，Phase 9.7 真机实测 `159.0.8154.107` | `upstream.lock` 锁定源码 `159.0.8154.58`。当轮对 157 和 158 只做了静态比较，未验证跨版本升级，见[宿主矩阵](HOST_MATRIX.md) |
| 框架 | 可用的 root + LSPosed（真机记录使用 LSPosed 2.2.2） | 模块 scope 只应勾选 `com.android.chrome` |
| Loader | `org.cem.loader`，release 构建 | 必须嵌入与当前运行时同一构建的 `host.properties` |
| 扩展运行时 | `org.chromorph.extension_runtime`，Service-only、不可调试 | ACL 仅允许官方 Chrome 包名和签名；没有 launcher Activity |

**不要在生产设备上安装以下制品：**

- `tests/ipc-driver/build_driver_apk.py` 生成的 `dev.cem.ipcdriver` 测试驱动；
- `build_extension_apk.py --acceptance` 或 `--debuggable` 生成的验收版运行时；
- 任何旧阶段、来源不明或与 loader 不是同一次构建产物配对的运行时 APK。

验收版为了设备测试会携带额外调用方 ACL 并可能开启可调试性，不属于生产制品。[STATUS 的纪律说明](STATUS.md#1-阶段完成度)将两者分开记录。

## 2. 构建配对制品

目前尚无 GitHub Releases 下载包，请按本节自行构建（正式发布后若从 Releases 获取，可跳过本节）。工具链路径只从环境变量读取；需要 Linux、完整 Chromium 检出、Android SDK 与 JDK；在 Windows 上只能构建 LSPosed 模块。构建脚本会启动 Java，结束后应确认没有残留 Java 进程。

```bash
python chromorph.py sync-upstream
python tests/run_tests.py

# 生产扩展运行时（arm64）；正式发布使用 --production-signing，见 docs/RELEASE.md
python tools/build/build_extension_apk.py --jobs 8

# 绑定该运行时 pin 的 release LSPosed 模块
export ANDROID_SDK_ROOT=/path/to/android-sdk
export JAVA_HOME=/path/to/jdk-21
python tools/build/build_loader_native.py --abis arm64-v8a
python tools/build/build_host_probe.py --abis arm64-v8a
python tools/build/build_module.py --release --arm64-only \
  --engine-host-pin builds/engine/extension-apk-arm64/host.properties

# 静态与架构门禁
python tools/analysis/architecture_gates.py --strict
python tools/sync/gen_provenance.py --check
```

正式发行应遵循 [RELEASE.md](RELEASE.md) 与 [SIGNING.md](SIGNING.md)：使用 `--production-signing` 并通过环境变量提供生产密钥材料（不要把密钥或密码写入仓库、命令行或日志）；`--production-signing` 会拒绝缺失变量、调试 keystore 或调试证书。此处不重复发布流水线的完整命令。

常见输出位置（版本来自根目录 `version.json`，当前为 `0.9.0-alpha.1`）：

- 运行时（开发签名构建）：`builds/engine/extension-apk-arm64/apks/ChromorphExtensionRuntime.apk`
- 运行时（生产签名构建）：`builds/engine/extension-apk-arm64/apks/production/ChromorphExtensionRuntime.apk`
- Loader：`builds/cem-module/cem-loader-0.9.0-alpha.1-release.apk`
- 运行时 pin：`builds/engine/extension-apk-arm64/host.properties`

`host.properties` 记录运行时包名、Service action、签名证书 SHA-256、`engine_build_id`、`protocol_version` 与最终运行时 APK 的 `runtime_sha256`，构建模块时作为 `assets/engine/host.properties` 嵌入 loader。`0.9.0-alpha.1` 的构建脚本为 staged `ENGINE_BUILD_ID` 追加产品版本（形式为 `chromorph-extension-runtime-g5-159-0.9.0-alpha.1`），并写入供发行静态校验核对最终 APK 的 `runtime_sha256`；正式签名双包仍待构建和验证。**不要手工编辑 pin 去匹配一个不配对的 APK。** 如使用了自定义发布密钥或独立构建目录，应通过构建系统的参数重新生成两边，并保留构建清单与摘要。

构建完成后，至少核对：

```bash
# 检查签名证书（与 pin 中的 signer_sha256 对照）
apksigner verify --print-certs build-dir/ChromorphExtensionRuntime.apk
apksigner verify --print-certs builds/cem-module/cem-loader-0.9.0-alpha.1-release.apk

# 确认 loader 内嵌的 pin 与本次构建输出一致（含 runtime_sha256）
unzip -p builds/cem-module/cem-loader-0.9.0-alpha.1-release.apk \
  assets/engine/host.properties | \
  diff -u builds/engine/extension-apk-arm64/host.properties -
sha256sum build-dir/ChromorphExtensionRuntime.apk
```

还应从构建清单或本地产物摘要确认两件事：运行时不是验收构建，且 loader 与本运行时来自同一次构建。历史构建中运行时 APK 约 213 MB，loader 约 0.7 MB；尺寸只作经验判断，不能替代签名与构建来源核对。

### 为什么必须手工确认配对

运行期握手只校验运行时**包名、签名、`engine_build_id` 与协议版本**，不读取 `host.properties` 的 `runtime_sha256`，也没有独立校验运行时 APK 的 `versionCode` 或构建风味。`0.9.0-alpha.1` 的构建脚本让 build id 追加产品版本，并由发行静态校验（`tools/release/apk.py`）核对 `runtime_sha256` 与最终 APK。开发签名双包已通过此检查。**设备运行时仍不校验 APK 摘要。**仍需注意：

- 同签名的验收版运行时若使用相同版本号/build id，仍可能通过运行期握手；发行静态校验只能拦截被收入发布流程的错误配对；
- 同签名的旧版本若 build id 只有旧后缀，会在新 loader 上触发 `BUILD_MISMATCH`；但不要依赖这一现象替代安装前核对；
- 握手通过后若缺少能力，通常表现为能力不可用、界面无入口或请求失败，而不是明确的“装错版本”。

因此安装前的人工配对检查是当前版本的必需步骤，不是可选的健壮性建议。相关代码边界和后续缺口见[运行时错配与身份边界](architecture/phase8-extension-runtime.md#运行时错配与身份边界)。

## 3. 安装与启用

以下命令中的设备序列号按需用 `-s <serial>` 指定。

1. **确认官方 Chrome 正常。** 使用从 Play 商店安装的官方 Chrome；不要在重打包或修改签名的 Chrome 上操作。
2. **安装扩展运行时。**

   ```bash
   adb install -r builds/engine/extension-apk-arm64/apks/ChromorphExtensionRuntime.apk
   ```

   若使用生产签名构建，路径为 `builds/engine/extension-apk-arm64/apks/production/ChromorphExtensionRuntime.apk`；若从 GitHub Releases 下载，文件名为 `ChromorphExtensionRuntime-arm64.apk`。

3. **安装 Loader 模块。**

   ```bash
   adb install -r builds/cem-module/cem-loader-0.9.0-alpha.1-release.apk
   ```

   Release 包内文件名为 `Chromorph-LSPosed-arm64.apk`。

4. **在 LSPosed 管理器中启用模块。** 打开 LSPosed，启用 `Chromorph`（包名 `org.cem.loader`），作用域只勾选 `com.android.chrome`。不要给其他应用授权该模块。修改作用域后，按 LSPosed 提示让配置生效；重新启动 Chrome 进程即可，通常不需要重启设备。
5. **冷启动官方 Chrome。**

   ```bash
   adb shell am force-stop com.android.chrome
   adb shell am start -n com.android.chrome/org.chromium.chrome.browser.ChromeTabbedActivity
   ```

   或直接在桌面点击 Chrome 图标。每次更新 loader、更新运行时或更换扩展运行时版本后，都要先 `am force-stop com.android.chrome` 再启动，确保新进程重新绑定和握手。

6. **确认宿主入口出现。** 在 Chrome 工具栏看到扩展入口或扩展菜单；菜单中应有“安装或更新 CRX 扩展程序”和“管理扩展程序”。若没有，先按第 5 节排查。
7. **安装本地 CRX3。** 把同意使用的签名 CRX3 放到设备可访问的位置（例如下载目录）。打开 Chrome 扩展菜单，选择“安装或更新 CRX 扩展程序”，在系统文件选择器中选择该文件，核对名称、版本、扩展 ID 与权限提示后确认。只有通过上游 `CrxInstaller` 校验和用户确认的包才会被安装。
8. **管理扩展。** 从扩展菜单进入“管理扩展程序”；管理页在官方 Chrome 标签内由独立运行时的真实扩展页面承载，可以停用、启用、授权和移除。权限被拒绝或新增权限未获授权时，扩展会按 Chromium 语义保持停用，需在管理页重新授权。
9. **更新本地扩展。** 用同一签名密钥签发新版本 CRX3，通过同一入口选择文件；确认框会显示已安装版本与 ID。降级会被拒绝；新增权限需要重新确认。

## 4. 基本验证

在设备上执行以下检查，确认链路真实工作，而不是只验证 APK 能安装：

- 用 `adb logcat -d | grep 'CEM'` 查看宿主挂载日志，应能看到 host attachment、握手和 session 信息；完整兼容报告位于 `/data/user/0/com.android.chrome/files/cem/compatibility.json`（读取通常需要 root）。
- 扩展菜单能显示真实 registry 中的扩展；安装本地 CRX3 后，扩展出现在管理页和工具栏/扩展菜单中。
- 在普通 HTTPS 标签中检查 Stylus 的样式和 Dark Reader 的动态主题。另有 [Violentmonkey 和 uBlock Origin Lite 的原包记录](COMPATIBILITY.md#第三方原包实测)。四者都只验证了列明的功能。若遇到问题，记录 Chrome 与扩展版本、两份 APK 的摘要、冷启动或重载后的差异。
- 冷启动后重新检查已安装扩展仍在、启停与权限状态保持；重启后旧文档消息不应被新文档接收。

[Phase 9.7 的连续 5 次恢复](../artifacts/official-chrome-phase97-host.json)发生在同一 Chrome 版本中，期间每次都重新建立了会话。它与单次连接持续失败时的重试上限是两件事。更换 APK 后仍须按第 3 节重启 Chrome。

## 5. 故障排查

| 现象 | 可能原因 | 处理 |
|---|---|---|
| 扩展菜单入口不出现 | LSPosed 未启用模块、scope 不含 `com.android.chrome`、Chrome 未冷启动，或 loader 没有内嵌 pin | 核对 LSPosed 启用状态与作用域；确认 loader 由 `--engine-host-pin` 构建；force-stop Chrome 后重开；查看 `CEM` 日志 |
| 扩展菜单出现但安装、管理或内容脚本报“engine not attached”/请求失败 | 运行时未安装、运行时被停用、签名与 pin 不符、ACL 拒绝、握手超时，或运行时版本不对 | 确认已安装**生产**运行时且签名与 pin 中 `signer_sha256` 一致；核对 loader 与运行时来自同一构建；查看 `CEM` 日志与 `compatibility.json`；force-stop Chrome 后重试 |
| 安装运行时后界面仍偶发失败，重启 Chrome 才好 | [连接逻辑](../loader/lsposed/src/main/java/org/cem/loader/engine/HostAttachment.java)在首次尝试后最多再试 3 次，间隔 2、5、15 秒。连续失败耗尽次数后需重启 Chrome 进程 | 不要等待无限重试；修复配对或权限问题后 force-stop Chrome 重启进程 |
| 明明装的是运行时，却缺少功能或 API 行为异常 | 可能装了旧 Phase 运行时或验收版；当前握手无法通过 APK 摘要区分两者 | 先按第 2 节核对构建与证书。证书一致且允许覆盖时，使用配对的生产 APK 覆盖后重启 Chrome。卸载运行时会删除扩展数据，证书不一致时请先保留原安装 |
| 日志出现 `BUILD_MISMATCH`、`VERSION_MISMATCH`、`AUTH_DENIED` 或 ACL 拒绝 | loader pin 与运行时 build id/协议不一致，或调用方不在生产 ACL | 重新构建并安装配对的 loader 与运行时；不要把测试驱动或验收 ACL 带到生产设备 |
| 更新 Chrome 后部分能力不可用 | 官方 Chrome 版本变化，loader 以 `GenericChromeAdapter` 进行能力探测；不匹配的能力 fail-closed | 查看 `compatibility.json` 中各能力状态与日志；不要假定新版本兼容，等待重新验收或适配 |
| 弹窗或管理页输入、无障碍异常 | 仅部分 RemotePage 输入/无障碍路径经过真机验收；运行时页面内部 DOM 不进入宿主无障碍树 | 参考[兼容性矩阵](COMPATIBILITY.md)与 Phase 8.2/8.3 记录，按已知边界处理，不要绕过权限或改用自绘 UI |
| 安装 CRX 被拒绝或更新后停用 | CRX 签名/ID 不符、选择器取消、尝试降级，或新增权限未确认 | 核对 CRX 来源与签名；使用同密钥签出的更高版本；在确认框或管理页明确授予所需权限 |

日志示例（以设备实际输出为准）：

```bash
adb logcat -c
adb shell am force-stop com.android.chrome
adb shell am start -n com.android.chrome/org.chromium.chrome.browser.ChromeTabbedActivity
adb logcat -d | grep -E 'CEM|chromorph' | tail -n 200
```

若设备已 root，可查看兼容报告：

```bash
adb shell su -c 'cat /data/user/0/com.android.chrome/files/cem/compatibility.json'
```

## 6. 卸载与恢复

1. 先停止 Chrome：`adb shell am force-stop com.android.chrome`。
2. 在 LSPosed 管理器中停用 Chromorph 模块并移除 `com.android.chrome` 作用域。
3. 卸载 Loader 与运行时：

   ```bash
   adb uninstall org.cem.loader
   adb uninstall org.chromorph.extension_runtime
   ```

4. 启动官方 Chrome，确认浏览器恢复原来的无扩展行为。扩展数据位于运行时自己的包私有数据目录，卸载运行时即清除；如只需移除某个扩展，可在管理页移除，或在确认无需保留数据后清除运行时数据。

测试期间使用过的测试驱动、验收版 APK、输入法/无障碍测试工具应一并卸载，避免把验收 ACL、调试套接字或测试状态留在设备上。

## 7. 安全与设备纪律

- 不要安装、分发或提交验收版 APK、测试驱动、构建密钥、设备解锁凭据、账号信息或包含这些内容的日志。
- 每次真机调试结束后锁屏；不要把解锁凭据写入文件、命令行历史、日志或证据。
- 构建或测试工具启动 Java 后确认所有相关 Java 进程都已退出，再结束操作。
- 当前没有商店一键安装、后台自动检查更新或批量更新；需更新本地 CRX 或任何一侧 APK 时，按本文手工配对并冷启动验证。
- 许可证与分发材料尚未补齐前，不要把当前构建产物当作可公开分发的二进制发布；详见[许可证与分发义务](LICENSE_COMPLIANCE.md)。
