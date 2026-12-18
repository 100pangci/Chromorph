# Chromorph 发行操作手册

目标 `v0.1.0-alpha.1`，**当前不可发行**。本地工具不会创建 Git 标签、上传附件或公开发布。尚未接入 GitHub Actions 发行工作流；现有 `runtime-build.yml` 的 release 构建不是正式发行。不要把其 artifacts 改名上传。

## 版本与源代码

产品版本只改根 `version.json`，用 `python tools/build/version.py --code-for 0.1.0-alpha.1` 计算校验字段。版本序为 `alpha.N < beta.N < rc.N < stable < 下一 patch`，稳定版无后缀，阶段内序号 1–127。Android code 按 major/minor/patch/stage/N 分配 5/7/10/2/7 位，超限拒绝。Tag 严格为 `v` 加 versionName；禁止移动已发布标签或复用版本号。`upstream.lock`、`ExtensionRuntimeInfo.PROTOCOL_VERSION`、各 JSON schema 独立演进。升级必须保持包名和证书不变；位序测试不代表完成真机覆盖安装。

上游 watch → 审核同步 PR → 补丁、来源、架构和兼容性检查 → 合并 main → 维护者确认发行。现有同步需手动触发，不能以锁更新作为发行授权。宿主能力回归时保留上一已验证标签，报告失败矩阵和证据，不挪用历史真机结果。

## 专用构建机

- 使用独占 Linux x86_64 环境、完整 git 历史、可信 `origin/main` 和标签，按 `upstream.lock` 准备 CPU、内存、磁盘、JDK、SDK、NDK。安装 GNU readelf。同步 Chromium 的 DEPS、depot_tools 和其他锁定检出，按既有同步工具准备 `chromorph-production`，不直接修改上游文件。运行 `python tools/sync/verify_upstream.py` 和 `python tools/sync/apply_patches.py --verify-applied --stack chromorph-production`。
- 专用 Runner 不接收任意分支、fork、PR 和普通构建，不与其他任务共享可写缓存；仅标签命名规则不能保护密钥。使用受限的 runner group、受保护 tag、环境审批和无凭据检出。普通任务只读，未来 Draft 上传任务单独授权 `contents: write`。禁止启用付费资源。现有自托管工作流未全部具备这些隔离，不能直接挂生产凭据。
- `runner.py` 在源码检出上加互斥锁。缓存标识包含 Chromium 提交、锁、展开后的补丁及内容、GN 模板、ABI 和实际工具版本；只在成功结束后写标记。失败、切换锁或标记不符时使用新工作区，先保留错误记录，不自动删除或强制复用。该锁不能约束不调用此工具的任务。编译前检查本地空间，另须核对容器配额和依赖缓存；未自动验证所有 DEPS 子检出与 depot_tools 历史，禁止跨信任域恢复缓存。

## 本地候选包

从仓库根目录执行。每次使用 `artifacts/` 下新的输出目录。先无密钥演练，演练不会被正式复验接受：

```sh
python tests/run_tests.py --verbose
python tests/test_signing.py
python -m tools.release.package --tag v0.1.0-alpha.1 --out artifacts/rehearsal-1 --dry-run
```

正式候选需完成[签名初始化](SIGNING.md)、确认干净检出和指向当前提交的已审核标签。**在前置条件满足前不要创建标签**。不经手动签名或手工改 pin：

```sh
python -m tools.release.package --tag v0.1.0-alpha.1 --out artifacts/candidate-1
python -m tools.release.check --verify artifacts/candidate-1
```

`ChromorphExtensionRuntime-arm64.apk` 先签名，再从最终字节生成 pin，最后构建并签名 `Chromorph-LSPosed-arm64.apk`。`build-manifest.json` 记录实际 APK、ELF、IPC、GN、工具链和门禁；`provenance.json` 是本地来源记录，**不是独立签名的证明**。`SHA256SUMS` 覆盖除自身外的固定文件集合。`LICENSE`、`NOTICE`、`THIRD-PARTY.txt` 和 `SOURCE.txt` 不替代[二进制许可证审查](LICENSE_COMPLIANCE.md)。在确认准确 BOM、对应源码可获得性及 LGPL 重链接材料前保持 `licenses/SOURCES.json` 的 `binary_redistribution.status=incomplete`。`RELEASE-NOTES.md` 是候选说明，人工复核后才能使用。

## 真机验收和公开门禁

仅在隔离测试设备安装候选包，按[安装指南](INSTALLATION.md)记录实际结果，不使用验收 APK 替换。复制 `compatibility.json` 到候选目录外，保留 tag 和双 SHA-256；按 `tools/release/evidence.py` 的 22 项逐项填写 `device_verified`、`partial`、`static`、`untested` 或 `incompatible`。新旧配对两种方向均须测试；在测试升级前创建可识别的扩展数据，升级后核对保留，强制停止两个进程后复验。检查错误日志 `BUILD_MISMATCH`，不能出现 Chrome 崩溃循环。设备调试后锁屏。严禁记录解锁凭据、序列号、账户和原始浏览历史。

`environment` 仅填字符串 `android`、`abi`、`chrome`（四段版本）、`chrome_elf_build_id`。`report` 为本仓库固定 40 位提交的 `artifacts/` 脱敏报告链接；须人工核实链接、每项操作和原始证据。状态全通过才能写 `status=device_verified`。在受信任标签检出中：

```sh
python -m tools.release.check --verify artifacts/candidate-1 --evidence artifacts/device-result.json --out artifacts/approved-1
python -m tools.release.check --verify artifacts/approved-1 --public
```

这只生成新目录并执行本地检查，**不代表批准或执行公开发布**。Alpha、Beta 和 RC 只能作为 Pre-release。未获维护者最终批准，不得公开。构建或签名变化必须重测；不覆盖已公开版本。

## 更新

`python -m tools.release.check --updates stable` 或 `--updates prerelease` 查询 GitHub Releases 最近 100 项；后者也包含稳定版。只返回更高版本、渠道一致且附件完整的官方链接，`null` 表示此页无可用候选。无后台网络、遥测、安装或 Chrome UI。下载后核对双证书、摘要、兼容性记录及安装说明；目标 Chrome/Android 或宿主 Build ID 未匹配时视为未验证。更新失败时停用模块、保留数据，恢复匹配的一对 APK，勿强制降级。
