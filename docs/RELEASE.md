# Chromorph 发行操作手册

目标 `v0.9.0-alpha.1`，**当前不可发行**。`release.yml` 只创建草稿，不创建 Git 标签或公开发布。尚未在正式环境运行；现有 `runtime-build.yml` 的 release 构建不是正式发行。不要把其 artifacts 改名上传。

## 版本与源代码

产品版本只改根 `version.json`，用 `python tools/build/version.py --code-for 0.9.0-alpha.1` 计算校验字段。版本序为 `alpha.N < beta.N < rc.N < stable < 下一 patch`，稳定版无后缀，阶段内序号 1–127。Android code 按 major/minor/patch/stage/N 分配 5/7/10/2/7 位，超限拒绝。Tag 严格为 `v` 加 versionName；禁止移动已发布标签或复用版本号。`upstream.lock`、`ExtensionRuntimeInfo.PROTOCOL_VERSION`、各 JSON schema 独立演进。升级必须保持包名和证书不变；位序测试不代表完成真机覆盖安装。

上游 watch → 审核同步 PR → 补丁、来源、架构和兼容性检查 → 合并 main → 维护者确认发行。现有同步需手动触发，不能以锁更新作为发行授权。宿主能力回归时保留上一已验证标签，报告失败矩阵和证据，不挪用历史真机结果。

## 专用构建机

- 使用独占 Linux x86_64 环境、完整 git 历史、可信 `origin/main` 和标签，按 `upstream.lock` 准备 CPU、内存、磁盘、JDK、SDK、NDK。安装 GNU readelf。同步 Chromium 的 DEPS、depot_tools 和其他锁定检出，按既有同步工具准备 `chromorph-production`，不直接修改上游文件。运行 `python tools/sync/verify_upstream.py` 和 `python tools/sync/apply_patches.py --verify-applied --stack chromorph-production`。
- 专用 Runner 不接收任意分支、fork、PR 和普通构建，不与其他任务共享可写缓存；仅标签命名规则不能保护密钥。使用受限的 runner group、受保护 tag、环境审批和无凭据检出。普通任务只读，未来 Draft 上传任务单独授权 `contents: write`。禁止启用付费资源。现有自托管工作流未全部具备这些隔离，不能直接挂生产凭据。
- `runner.py` 在源码检出上加互斥锁。缓存标识包含 Chromium 提交、锁、展开后的补丁及内容、GN 模板、ABI、实际工具版本以及 `engine`、`loader`、`tools` 和 `version.json` 的 Git 树条目；只在成功结束后写标记。失败或切换锁时，已标记的发行缓存移到同级 `invalid-cache-*` 保留诊断，重新生成；未知缓存拒绝复用且不删除。该锁不能约束不调用此工具的任务。编译前检查本地空间，另须核对容器配额和依赖缓存；未自动验证所有 DEPS 子检出与 depot_tools 历史，禁止跨信任域恢复缓存。

### 全量与增量的资源预检

默认全量路径在首次构建、输入变化或缓存不完整时，仍要求 8 核、64 GB 内存和 300 GB 可用空间。只有专用工作区上次成功、身份匹配且 Ninja 文件与 Runtime APK 齐全，才自动选用 `upstream.lock` 的 `incremental_apk` 配置。该配置只覆盖 Runtime 的 Java、资源和 APK 打包。GN 生成后先运行 Ninja 预演，计划超过 64 步、涉及原生编译、链接或出现未知步骤时停止。需要在满足全量条件的独立空工作区重建。不要手工写入成功标记。

增量要求 8 核、16 GB 物理内存、至少 8 GB 当前可用内存。物理内存按宿主计算，可用量取宿主 `MemAvailable` 与可见 cgroup v2 各级剩余配额中的最小值，不计交换空间，不额外加回可回收缓存。无法确认统一层级时拒绝增量构建。可用量不足 12 GB 时 Ninja 单路执行，否则最多两路。磁盘预算为 12 GB 加现有 Runtime APK 大小的八倍，向上取整到 GB。这些是保守的调度预算，仍需预留其他服务和文件系统配额的余量。签名、架构、来源、版本、最终双包绑定及审批要求保持不变。

本机可使用已有开发工作区测量整条无密钥流程。该命令会更新开发构建输出，禁止与其他编译同时执行。它拒绝 GitHub Actions 和正式签名模式，不创建发行缓存标记，输出不得上传为发行制品。

```bash
python3 -m tools.release.package --dry-run --local-profile --tag v0.9.0-alpha.1 --out artifacts/local-profile-1
```

## 本机主动拉取的隔离演练

个人公开仓库使用 `ci/isolated_builder.py` 在受控主机主动查询固定仓库的 GitHub API。它不注册 Actions Runner，不监听工作流队列，不解析 PR、评论或远程命令。控制脚本应从经过审核的提交安装在专用检出之外。控制端只执行固定的 GitHub 只读查询，沙箱不挂载其配置。不能将该目录用作其他 Actions 作业的工作区。

在 Linux x86_64 上安装 Bubblewrap、systemd 用户服务和 GitHub CLI。准备私有的 `0700` 目录 `$BUILDER`。在其中将受保护 `main` 的完整干净检出置于 `project/`。使用锁定版本的独立 `project/upstream/`，按生产补丁栈准备，禁止复用外部可写 Git 对象、未审核的依赖或开发构建输出。`project/builds/` 首次必须为空。设置 `JAVA_HOME` 与 `ANDROID_SDK_ROOT` 指向经过验证的专用工具链。指定经过审核的完整提交和该提交在 `main` 上 push 触发的 CI 运行编号。

```bash
python3 -I ci/isolated_builder.py probe --root "$BUILDER" --commit "$COMMIT" --run "$CI_RUN"
python3 -I ci/isolated_builder.py initialize --root "$BUILDER" --commit "$COMMIT" --run "$CI_RUN"
python3 -I ci/isolated_builder.py reuse --root "$BUILDER" --commit "$COMMIT" --run "$CI_RUN" --receipt-sha256 "$RECEIPT_SHA256"
```

控制端在运行前后核对受保护分支的 PR、禁止强推和删除规则、仓库、工作流 Git blob、事件、提交、尝试编号和四项矩阵。工作流改动后必须单独复核控制器中的 `CI_BLOB`。构建进程没有外网、个人主目录、设备、签名凭据或宿主代理。联网集成测试依赖同一提交的 GitHub CI。隔离依赖 Linux 内核命名空间，只执行审核过的代码，不用于运行不可信 PR。沙箱只写专属上游、构建和证据目录以及临时文件。

`probe` 检查来源、工具链、补丁和隔离，不能初始化缓存。`initialize` 仅在无密钥断网沙箱内使用 `package --dry-run --isolated-bootstrap`。只允许空输出目录，严格检查锁定工具链。根据 47,503 步冷编译实测（约 2 小时 27 分钟，systemd 内存峰值 12 GiB，最终构建目录约 11 GiB），专用预检要求 8 核、32 GB 物理内存、13 GB 可用内存和 64 GB 空闲磁盘，Ninja 最多 5 路。控制器设置 16 GiB 内存硬上限、禁止交换、650% CPU 配额。资源预算是针对当前源码的保守估算，最终目录大小不能代替磁盘峰值。普通全量及正式签名入口不使用这个配置。

必须同时具备控制端成功记录和检出内的成功标记才能 `reuse`。控制端把缓存内的路径、模式、文件内容和内部符号链接绑定到 `verified-run.json`，成功后打印记录摘要。每次复用都要独立保管并传入上次摘要，禁止从待验证的目录自行取值。若需迁移，从受控源完整同步 `project/builds/engine/extension-apk-arm64/`，保留模式、内部链接和时间戳，并通过独立可信通道传递控制端记录和摘要。目标机仍需相同提交、独立验证的上游检出和锁定工具链。不能仅复制标记。构建或复验失败后，控制器将构建目录移到 `failed-*`，保留现场，后续从空目录重新初始化。断电等无法完成清理的情况使用新私有目录。禁止挂载个人密钥或把实验目录作为初始化输入。这条路径不能签名、上传、创建标签或代替 `release.yml` 的环境审批。生产 Runner 未就绪时保持 `CHROMORPH_RELEASE_READY` 未设置。

## Actions 配置与重试

1. 先合并审核过的发行分支，保护 `main` 和 `v*` 标签（限制创建、更新、删除和绕过权限）。标签必须指向 `origin/main` 历史中的提交。普通 push、PR 和同步 PR 不进入发行作业。禁止将生产 Runner 直接暴露给公开仓库任意工作流；必须在平台或外部调度层限制为批准的工作流和受保护 ref，无法做到时不要注册。标签只是路由，不是访问控制。
2. 发行构建使用 `self-hosted, linux, x64, chromorph-chromium, chromorph-release`，仅限受控专用机。常规矩阵、同步和开发构建使用另一个 `chromorph-general` 标签，历史参考使用 `chromorph-reference`，不得混用。检出前准备受信任的锁定源码、补丁、工具链和独立的 `builds/`，禁止将其他任务的工作区传入。需要 Python ≥3.11、GnuPG、GNU tar。工作流结束时清理本次候选目录与密文；异常断电等情况仍须由专机管理器销毁临时工作区及密钥挂载，缓存只能保留审批的输入和增量对象。
3. 建立 `release-rehearsal`（无密钥）、`release-signing`、`release-draft`。后两者只允许受保护的 `v*` 标签，签名和草稿作业各需一次人工审批。指定审批人可以批准自己触发的工作流，管理员不能跳过审批。审批草稿不代表批准公开发行。签名环境按 [SIGNING.md](SIGNING.md) 配置同名路径/别名变量和密码 Secrets。两端用相同独立随机 `CHROMORPH_TRANSFER_KEY` 环境 Secret（至少 32 位、无换行），不能复用签名密码。公开仓库的 Actions Artifact 仅传加密归档，保留 3 天；摘要通过作业输出独立传递。确认限制已生效后才设仓库变量 `CHROMORPH_RELEASE_READY=true`。
4. 在 `main` 上手动执行 dry-run，默认开启；只在完成审核、签名准备和演练后才允许维护者创建受保护版本标签。推送该标签或手动选择该标签并取消 dry-run 进入正式构建。仅 `draft` 作业有内容写入权限，解密后由独立宿主的 Android SDK 复验双包，再向上传步骤提供令牌。失败时优先重跑失败作业以使用原构建附件；对已存在草稿仅补齐缺失附件，现有摘要不同、缺失或已公开均停止，不能覆盖。若中断遗留 `starter` 空附件，人工确认仍为草稿并只移除失败占位后重试。不同构建尝试的元数据会变化，不要将两次构建混在同一草稿。
5. 草稿不代表可发布。完成下方真机、许可证和人工复核后，还需单独批准首发；没有任何自动公开步骤。

## 本地候选包

从仓库根目录执行。每次使用 `artifacts/` 下新的输出目录。先无密钥演练，演练不会被正式复验接受：

```sh
python tests/run_tests.py --verbose
python tests/test_signing.py
python -m tools.release.package --tag v0.9.0-alpha.1 --out artifacts/rehearsal-1 --dry-run
```

正式候选需完成[签名初始化](SIGNING.md)、确认干净检出和指向当前提交的已审核标签。**在前置条件满足前不要创建标签**。不经手动签名或手工改 pin：

```sh
python -m tools.release.package --tag v0.9.0-alpha.1 --out artifacts/candidate-1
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
