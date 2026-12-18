# 预构建制品管理（`artifacts.lock`）

> `artifacts.lock` 不管理 Chromorph 产品版本。正式候选包仅按[发行流程](RELEASE.md)从最终签名 APK 提取身份；`artifacts/release-checks/` 下的本地日志、源码缓存和历史参考 APK 均不分发。

本文说明 Chromorph 如何获取、校验、比对和更新宿主/参考构建的预构建制品。核心规则只有一条：

> **只有 `exact` 版本等级相同的制品才可以作为二进制兼容的引擎输入；其余一律只能作为分析样本。**

制品（APK/SO/DEX/检出）永不入库。`artifacts.lock` 只记录身份信息与实测事实。

## 1. 为什么需要这套系统

Phase 2.1–3.0 的前提是"在官方 Android Chrome 上嫁接原生扩展能力"，而不是"重新实现扩展框架"。要做到这一点，必须先能可靠地回答三个问题：

1. **手上这个二进制是什么？** 来自哪个上游、哪个 Chromium 版本、哪个 commit、什么 ABI、什么构建配置、哪个签名；
2. **它是否与手机上的宿主二进制兼容？** 同版本号不等于兼容（§5 有实测反例）；
3. **它是否完整？** 有没有 debug 符号、资源、DEX、原生库。

没有这三条，任何"把 A 的 .so 放进 B"都必须视为猜测。`artifacts.lock` 把这三个问题的答案固定下来，工具链围绕它工作。

## 2. 工具链

| 命令 | 作用 |
| --- | --- |
| `python chromorph.py sync-artifacts` | 按 lock 下载缺失文件（Range 续传、`.part` 临时文件、下载后校验 sha256） |
| `python chromorph.py verify-artifacts` | 逐文件校验存在/大小/sha256、APK 包名与版本、签名证书指纹、内嵌 `libchrome.so` 的 ELF 事实、版本等级；写出 `artifacts/artifact-report.json` |
| `python chromorph.py extract-artifacts` | 从 APK 抽出 DEX/ELF 到 `artifacts/prebuilt/<id>/extract/`（不入库） |
| `python chromorph.py compare-artifacts` | 两份制品的清单级对比（文件、dex 类、ELF 符号、版本、签名） |
| `python chromorph.py binary-diff` | 同版本二进制差分析（J/N mux 表、调用点、ELF 段/符号、包名直方图） |
| `python chromorph.py update-artifacts` | 查询上游发布并按宿主版本匹配（`--dry-run` / `--fetch --artifact` / `--rollback`） |

实现：

- `tools/lib/artifacts_lib.py` — lock 读写、`local_path`（支持 `local_copy`）、sha256、带续传的下载、`aapt2`/`apksigner`/`llvm-readelf` 探测；
- `tools/sync/sync_artifacts.py`
- `tools/sync/verify_artifacts.py`
- `tools/sync/extract_artifacts.py`
- `tools/sync/compare_artifacts.py`
- `tools/sync/update_artifacts.py`
- `tools/analysis/binary_diff.py`

## 3. lock 结构

`artifacts.lock`（JSON，`LOCK_VERSION = 1`）分三层：

```jsonc
{
  "lock_version": 1,
  "generated_by": "…",
  "generated_for": "…",
  "policy": { ... },                 // 见 §4
  "artifacts": {
    "<id>": {
      "project": "上游项目名",
      "upstream": "https://github.com/<owner>/<repo>",
      "release_url": "…",
      "chromium_version": "159.0.8154.58",
      "chromium_commit": "…",        // 有则记录
      "role": "host-baseline | engine-reference-build | same-version-extension-reference | …",
      "abi": "arm64-v8a",
      "apk_package": "org.chromium.chrome",
      "apk_version_name": "159.0.8154.58",
      "build_config_notes": "…",     // 构建类型、是否带符号、与官方手机的差异
      "files": [
        {
          "path": "ChromePublic_arm64.apk",
          "kind": "apk",
          "url": "…",
          "size": 375022365,
          "sha256": "…",
          "local_copy": "…",         // 可选：设备拉取文件的本地位置
          "measured": {
            "signer_sha256": "…",    // APK 签名证书指纹
            "libchrome_build_id": "…",   // 内嵌 libchrome.so 的 GNU build-id
            "dynamic_symbols": 361,
            "java_symbols": 358,
            "cxx_symbols": 0,
            "extension_namespace_classes": 33,
            "jn_methods": 337
          }
        }
      ]
    }
  },
  "comparisons": { ... }             // 已完成的二进制差分析结论，可用 binary-diff 复现
}
```

`local_copy` 让设备直拉的文件（位于 `artifacts/chrome-apks/`）与下载制品共用同一套校验路径，而不必复制一份。

## 4. 版本等级与使用规则

`verify-artifacts` 按制品版本与 `upstream.lock` 中宿主版本（当前 159.0.8154.58）比较，输出等级：

| 等级 | 含义 | 允许用途 |
| --- | --- | --- |
| `exact` | 完全相同版本 | **唯一**可作二进制兼容引擎输入 |
| `same-milestone` | 同一大版本（如 158.x 对 159.x 的相邻里程碑另计） | 分析样本 |
| `adjacent-milestone` | 相邻里程碑 | 分析样本 |
| `unknown` | 无法判定 | 分析样本 |

**没有构建信息（上游、版本、commit、ABI、构建配置、URL、sha256、签名）的制品，一律只能当作分析样本。** 这不是保守，而是本轮实测的直接结论（§5）。

这条规则是可执行的，不是文档措辞：

```bash
python chromorph.py verify-artifacts -- --require-engine-input <artifact-id>
# exact 且全部文件校验通过 -> 退出 0
# 其他等级 -> 退出 1，并打印"only 'exact' may be an engine input"
```

`verify-artifacts` 的 JSON 报告也包含派生字段 `engine_input_allowed`（由 `version_match.grade == "exact"` 且无问题推出，不手工填写）。`tests/run_tests.py` 的 `engine input gate` 同时断言两个方向：exact 制品必须放行，非 exact 制品必须被拒绝且给出原因。`.github/workflows/native-engine-build.yml` 在编译前调用同一门禁。

## 5. 同版本二进制差：实测结论

全部数字由 `tools/analysis/binary_diff.py` 与 `verify-artifacts` 从真实文件中测出。

| 制品 | 版本 | 签名证书 | libchrome build-id | 动态符号 | Java_* | C++ 导出 | 扩展命名空间类 | J/N 方法 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 官方 Chrome（设备拉取） | 158.0.8127.107 | Google 发布签名 | `12bc2fc5eb8176410e9dff1799a0dc9304705c30` | 353 | 350 | **0** | **1** | 340 |
| Titanium（io.github.jqssun.helium） | 158.0.8127.107 | 与官方不同（独立签名） | `7c3eb608d7d8f93644f3b6cd1d1d18c402b7d10b` | 355 | 352 | **0** | **33** | 333 |
| ChromePublic（桌面构建） | 159.0.8154.58 | Chromium 构建签名 | `49099085ba0ec110f5a054935f3041af944befe4` | 361 | 358 | **0** | **33** | 337 |

签名证书的完整 SHA-256 记录在 `artifacts.lock` 的 `measured.signer_sha256`；三者互不相同，这是"同名同版本 ≠ 同一二进制"的第一层证据。

三条结论：

1. **同一版本号不等于同一二进制。** 官方 158 与 Titanium 158 版本相同，build-id 不同、签名不同、J/N 表不同。
2. **扩展能力不以新增 C++ 动态导出存在。** Titanium 与 ChromePublic 都有完整扩展栈（33 个扩展命名空间类、62 处扩展原生字符串），但三者 C++ 动态导出全部为 0。扩展可达性来自 J/N mux 声明与进程内 C++，不是新的导出符号。
3. **同一个 JNI 接口，switch 号跨构建不同。** 见下表。

### isIncognito / isDestroyed 的 switch 号（解析器实测）

| 构建 | `webcontents.isIncognito` | `webcontents.isDestroyed` |
| --- | --- | --- |
| 官方 Chrome 158 | `ZJ#133` | `ZJ#130` |
| ChromePublic 159 | **方法不存在**（fail-closed） | `ZJ#128` |
| Titanium 158 | **方法不存在** | `ZJ#132` |

这三个数字由 `tests/HostDexTest.java` 在真实 APK 上解析并断言（与 dexdump 一次独立核对）。它们彼此不同、且 159 已经删除了 `isIncognito` 方法，正是"禁止固定回退值"（Phase 2.1–3.0 §6）的工程依据：任何硬编码的 switch 号在下一个构建上必然错误，而错误的 switch 号会派发到**另一个原生函数**。

## 6. JNI Zero mux：为什么必须读 DEX

JNI Zero 的 mux 方案把 JNI 面压缩成 `J/N` 一个类：

- mux 方法名 = 返回值字符 + 参数类型字符排序，例如 `(IJ)Z` → `ZJ`；
- 多出来的前导 `int` switch 号**不是签名的一部分**，由构建期 `populate_muxed_switch_num` 按注册顺序赋值为 `len(aliases)`。

因此 switch 号**无法从签名推导**，唯一可信来源是调用方字节码里 `const → invoke-static J/N.X` 的字面量。模块内的 `HostDex` 在运行时读取宿主 APK 的 `classes*.dex` 得到它（实现与实测见 `docs/STATUS.md` §3.6）。

## 6.1 构建产物（与预构建制品区分）

`libcem_engine.so` 不属于"预构建上游制品"，它是本项目在 Linux 主机上构建的**参考引擎**，因此不进 `artifacts.lock`，也不参与 `exact` 等级门禁——门禁管的是"拿别人的二进制当输入"，而这里是"自己从 pin 住的源码构建"。它的身份记录在 `docs/STATUS.md` §7：

| 项 | 值 |
|---|---|
| 源码 | Chromium `159.0.8154.58` @ `dddaafb376caed960222ec039fe068737c3bb2db` + `cem-minimal-extensions`（10 补丁） |
| 构建配置 | `engine/configs/cem_engine.args.gn`（arm64、official、`is_desktop_android_thorium=true`、`use_siso=false`） |
| 大小 / sha256 | 120,719,944 B / `dd0177ca7f28b109353d61d48f7fd6ce3b0e77d246a6696e8c32a8270af577ba`（2026-12-08 重编，含状态阶梯；旧 25 符号产物 `0bc0e203…2643` 仅作历史记录） |
| GNU build-id | `faaf06e5233755167e0d4b540a7ffadaf39f2735`（旧产物）；重编后 build-id 见 STATUS §7.1 |
| 导出面 | 27 个 `FUNC GLOBAL DEFAULT` 的 `cem_*`，与 `cem_engine.map` 完全一致 |

**它仍不是"可直接塞进官方 Chrome"的制品**：官方 `libchrome.so` 导出 0 个 C++ 符号，独立 .so 接入已被否决（`docs/NATIVE_FEASIBILITY.md` §2.1、§4）。

## 7. 缓存、续传与回滚

- 下载：先写 `*.part`，按已落盘长度发 `Range` 请求续传；完成后校验 sha256 再改名；
- 校验：缺文件、大小不符、摘要不符、包名/版本不符、签名不符都会报告为失败，不会静默通过；
- 更新：`update-artifacts --dry-run` 只查询并打印候选，`--fetch --artifact <id>` 才写入；`--rollback` 恢复上一份 lock；
- 去重：同一 sha256 的文件只下载一次（按摘要命名缓存目录）。

## 8. 不在仓库内的东西（强制）

- APK / SO / DEX / R8 产物；
- Chromium 检出（`upstream/`）；
- `builds/`（构建产物与签名密钥）；
- 任何设备序列号或个人路径。

`tests/run_tests.py` 与 CI 都依赖这一点：缺输入时跳过并说明原因，而不是伪造通过。发布前按 `docs/STATUS.md` 的清洗流程检查所有文件类型与 git 历史（见工作记录中的 publish-sanitization 规则）。

## 9. 验收证据索引

参考运行时验收与运行时 PoC 的证据分两层：**可提交的紧凑摘要**与**不入库的原始运行目录**。

### 9.1 可提交

| 文件 | 内容 | 生成方式 |
|---|---|---|
| `artifacts/reference-acceptance.json` | `cem.reference-acceptance-summary/1`：run id、请求/达到等级、result、Android release、APK sha256、夹具哈希、逐项 check 状态 | `run_acceptance.py --summary-json artifacts/reference-acceptance.json` |
| `artifacts/reference-acceptance-pocs.json` | `cem.reference-pocs/1`：DNR 与 tabs 两个 PoC 的逐项 check 与 detail | `run_engine_pocs.py`（默认写出） |
| `artifacts/reference-acceptance-logcat.txt` | Seeded 级的 `cr_CEM` 原始 logcat（`adb logcat -d -s cr_CEM` 直接落盘） | 见 `docs/STATUS.md` §9.3 |
| `tests/reference-acceptance/http/` | 验收页面与 DNR 目标文本（`index.html`、`allowed.txt`、`blocked.txt`） | 源码 |
| `tests/fixtures/extensions/` | DNR / tabs PoC 夹具（manifest、rules、sw.js） | 源码 |
| `artifacts/official-chrome-m2.json` | `cem.official-chrome-m2/1`：官方 Chrome → 引擎宿主的 run id、result、附着耗时、五项引擎能力状态与逐项 check | `tests/official-chrome-acceptance/run_m2_attachment.py` |
| `artifacts/official-chrome-m2-compatibility.json` | 删减后的兼容性报告：requirements 与 `engine.*` 能力行；不含 host 身份哈希、ABI、设备标识 | 同上 |
| `artifacts/official-chrome-m2-logcat.txt` | `CEM`/`CEMIPC`/`CEMEngine` 原始 logcat（`adb logcat -d` 直接落盘） | 同上 |
| `artifacts/official-chrome-m3.json` | M3 扩展管理：install、registry 行、12 步管理序列、重启恢复、能力行 | `run_m3_management.py`（测试 ACL 构建） |
| `artifacts/official-chrome-m3-compatibility.json` | M3 兼容性报告（能力行与 engine build id） | 同上 |
| `artifacts/official-chrome-m3-logcat.txt` | M3 原始 logcat | 同上 |
| `artifacts/official-chrome-acl-production.json` | 生产 ACL 恢复：只列官方 Chrome、测试驱动被拒、`denied uid` 审计行 | 恢复构建后的 ACL 验证 |
| `artifacts/official-chrome-m4.json` | storage `get/set/keys/remove` 六步与前后内容 | `run_m4_storage.py` |
| `artifacts/official-chrome-m4-logcat.txt` | M4 storage 原始 logcat | 同上 |
| `artifacts/official-chrome-m4-capabilities.json` | action/event.dispatch/DNR 求值结果与 SW 观测 | `run_m4_capabilities.py` |
| `artifacts/official-chrome-m4-capabilities-logcat.txt` | 同上原始 logcat | 同上 |
| `artifacts/official-chrome-m5-host-capabilities.json` | 六项宿主能力、JNI/DEX 证据与兼容性报告 | `run_m5_host_capabilities.py` |
| `artifacts/official-chrome-m5-host-capabilities-logcat.txt` | M5 原始 logcat | 同上 |
| `artifacts/official-chrome-m6-tabs.json` | tabs created/activated/updated/removed、resync、身份映射与无痕 withheld | `run_m6_tabs.py` |
| `artifacts/official-chrome-m6-tabs-logcat.txt` | M6 原始 logcat | 同上 |
| `artifacts/official-chrome-m7-cdp.json` | CDP 握手与 `Browser.getVersion`/`Target.getTargets` | `run_m7_cdp.py` |
| `artifacts/official-chrome-m7-cdp-logcat.txt` | M7 原始 logcat | 同上 |
| `artifacts/official-chrome-m8-dnr.json` | DNR 规则集、执行器附加、block/allow/redirect/no-match 决策与页面结果 | `run_m8_dnr.py` |
| `artifacts/official-chrome-m8-dnr-logcat.txt` | M8 原始 logcat | 同上 |
| `artifacts/official-chrome-m9-page-bridge.json` | 页面桥注入、hello、请求/应答、SW storage 记录、负向 origin | `run_m9_page_bridge.py` |
| `artifacts/official-chrome-m9-page-bridge-logcat.txt` | M9 原始 logcat | 同上 |

紧凑摘要**有意省略**设备 model 与 ABI；这两项只保留在被 gitignore 的完整报告中。保留 Android release、APK SHA-256、夹具哈希与全部 check 结果，足以判断可复现性。

### 9.2 不入库

| 路径 | 内容 |
|---|---|
| `artifacts/reference-acceptance/runs/<run-id>/` | `report.json`（含设备身份）、逐次 registry 快照、bootstrap logcat、Chromium 日志尾部、完整 logcat 尾部 |
| `artifacts/reference-acceptance/pocs/<run>/` | PoC 原始运行记录与截图式证据 |

这两类目录由 `.gitignore` 排除。发布或提交前必须确认：不包含设备序列号、设备 model、ABI、个人路径、账户标识。

### 9.3 当前证据指向

- 最终验收：run `20261209T165330Z-412ca5`（修复审查发现后重跑），等级 `running`，`result=pass`，45/45 required checks（另有 1 项 informational），APK sha256 `414e30f4…c3ad`；摘要已按 9.1 落盘。此前 run `20261209T152600Z-8d6756` 同样通过，但未包含负向检查的页面加载确认与 `read_command_line` 修复。
- PoC：run `1e58ae8b`，DNR 与 tabs 全部 `pass`。
- Phase 7 M2：run `20261210T173924Z`，官方 Chrome 158.0.8127.107 冷启动 4.24 s 后与
  `org.cem.enginehost`（`cem-enginehost-native-159`）建立会话；五项引擎能力
  AVAILABLE，registry 真实探针通过；14/14 checks，`result=pass`。摘要与 logcat
  已按 9.1 落盘。
- Phase 7 M3–M9（2026-12-11，官方 Chrome 158.0.8127.107）：M3 run
  `20261211T062645Z`（12/12）、生产 ACL 恢复 run `20261211T065520Z`（4/4）、
  M4 storage run `20261211T063416Z`、M4 action/event/DNR run
  `20261211T065346Z`、M5 run `20261211T112621Z`、M6 run
  `20261211T112801Z`、M7 run `20261211T112844Z`、M8 run
  `20261211T112539Z`、M9 run `20261211T112245Z`，全部 `result=pass`；
  摘要与 logcat 已按 9.1 落盘。
- 说明与边界：`docs/STATUS.md` §8.2、§8.3、§10、§12；能力矩阵：`docs/ENGINE_CAPABILITY_MATRIX.md`。
