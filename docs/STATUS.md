# Chromorph 状态报告

**阅读本页时请区分两组制品。** [四款原包复测](../artifacts/official-chrome-phase9-four-originals-reuse.json)与[宿主重连复测](../artifacts/official-chrome-phase97-host.json)使用同一 Runtime，但 Loader 不同。[制品对照](COMPATIBILITY.md#两组真机记录的制品对照)列出摘要前缀及各自覆盖的场景。下文按阶段保留当时的结果，尚无正式签名双包的发行验收结论。

**Phase 9.7 宿主与恢复**　基于 #14 合并点 `c5fe134`，生产代码 `db28699`。[真机及静态证据](../artifacts/official-chrome-phase97-host.json)绑定 Chrome 159.0.8154.107、Android 17 arm64 及生产双包。单次断连和另一轮连续 5 次断连均保留 Chrome 进程与当前 loader。每次新会话均复核宿主安装集，后续导航拒绝旧文档消息，双向 Port 各往返两次。打开的管理页能用新页面身份继续交互。首次工具栏测试停用后未能稳定定位重新启用控件，独立重跑通过。

**原生复用仍受阻**　官方 Chrome 普通文档把两个原包 Popup 的地址解析成不透明来源，两次导航均中止。保留 Runtime 渲染和原有依赖。两轮共 10 份未等待扩展的文档、6 份重连后文档均由网页首段脚本先执行。仅主动延后的对照提前执行。未完成原生 `document_start`。157、158 仅做签名 APK 离线核对，157 缺失当前帧绑定所需的具名方法。没有对手机执行 Chrome 版本替换。

**四原包复测**　[同一测试配置的运行证据](../artifacts/official-chrome-phase9-four-originals-reuse.json)覆盖 Violentmonkey 原版编辑器保存、GM 读写与跨域 HTTPS、uBlock Origin Lite 公网 Fetch 启停复测、Stylus 字距及 Dark Reader 动态主题。相同目标从取消变为 TLS 200 加载 10,474 字节，再次启用后取消。另一个分析请求仅普通网络失败。冷启动首个文档曾有三次仅出现一张暗色样式表。随后同配置优化前后各三次和新驱动三次均通过，间歇失败的原因仍待确认。

**Phase 9.7 宿主复用实验**　[生产双包真机对照](../artifacts/official-chrome-phase9-runtime-reuse.json)绑定 `ace4975`。官方 Chrome 159.0.8154.107 直接导航到两个原版 Popup 地址均返回 `net::ERR_ABORTED`，没有获得扩展来源。保留 Runtime 的扩展 WebContents、渲染进程和 Surface。两款弹窗的原生来源与进程检查、四包共存、真实工具栏联动、程序化注入、两棵嵌套树、BFCache 与两次渲染器重建已复测。14 份文档的首段内联脚本仍全部先执行。

**体积和 Chrome 更新**　对扩展专用目标启用体积优化，arm64 APK 从 181.91 降至 181.53 MiB。Loader 核对当前签名、完整 APK 集、ABI 和原生构建，并在新进程重新发现接口。三次冷启动记录均与独立读取的六份 APK 哈希及新会话相符。跨版本替换只有自动化失效测试，未在用户手机上更换 Chrome。详见[架构和复现](architecture/phase9-compatibility.md#phase-97-宿主复用与更新)。

**PR #14 执行与恢复**　基于 #13 合并点 `4df2f03`。生产双包源码 `5735258`，渲染器验收驱动 `da72113`。[官方 Chrome 真机证据](../artifacts/official-chrome-phase9-execution-lifecycle.json)覆盖单目标动态脚本、作者样式逐次撤销、主文档 BFCache 消息恢复和两次渲染器退出重建。宿主 Chrome 159.0.8154.107，Android 17，arm64，开发证书、非调试双包。严格回归 0 失败，GN 17,838 项中完整浏览器目标为 0，APK 静态检查 17/17。

**原生 document_start 未通过**　普通响应及合并送达的 13 份文档均未早于网页首段脚本。仅服务器明确延后内联脚本的对照通过。此次签名夹具不代表第三方原包已通过这些 API 的验收。

**PR #13 当前范围**　基于 #12 合并点 `34e5429`。生产双包源码 `a0a9556`，配套验收驱动 `3384453`、`c1fdfe7`。严格回归通过 41 项，IPC 121 项断言。严格 GN 闭包共 17,838 项、浏览器产品目标 0 项。生产 Runtime 非 debuggable，制品检查 17/17，使用开发证书。最终 APK 181.91 MiB，比 203.33 MiB 基线减少 21.42 MiB。

[最终双包回归](../artifacts/official-chrome-phase9-production-regression.json)覆盖签名更新、提权拒绝后停用及重新授权、卸载、坏签名和降级拒绝、双扩展 block 与 allow 冲突、两类帧树和只读商店检查。14 个普通响应文档里早于网页首段脚本执行的扩展数为 0。商店页面未暴露安装接口。[同版工具栏与四包回归](../artifacts/official-chrome-phase9-public-rules.json)覆盖菜单和详情开关、实际按钮、四原包同启用、两个弹窗与两份 HTTPS 文档样式。未重测 GM、账号同步、无痕或全部编辑操作。原始 8.6 配置已恢复，安装 ID、固定顺序及两款原包的版本、停用原因、授权清单均与基线匹配。

**公网 DNR**　`a0a9556` 生产双包已完成 [7 轮 35 个 HTTPS 请求](../artifacts/official-chrome-phase9-public-rules.json)的逐项对照。在真实 Chrome 管理页停启 uBlock Origin Lite 后，Cloudflare GET XHR 分别恢复 200 和在响应前取消。单独签名的夹具验证动态规则保留、会话规则随双进程重启撤销及同扩展优先级。首次安装原包时没有观察到确认框，返回取消码 22。重新冷启动后经菜单正常确认。

**扩展页面与原包**　生产菜单已验证 [34,949,722 字节的签名 CRX3](../artifacts/official-chrome-phase9-large-crx.json)。[同步窗口对象实测](../artifacts/official-chrome-phase9-renderer-views.json)覆盖两次打开、筛选、点击和关闭，并保留 Bitwarden 后台注册失败记录。接入 Runtime 所链接 Chromium 自身的 User-Agent 后，[Worker 与弹窗复验](../artifacts/official-chrome-phase9-extension-identity.json)通过。Bitwarden 和 Tampermonkey 均有可操作弹窗，尚无密码库或用户脚本功能结论。

**工具栏与体积**　[真机固定状态](../artifacts/official-chrome-phase9-toolbar-pins.json)覆盖管理页与扩展菜单双向切换、停用、重启及恢复。两个原版动作均以 Chrome 工具栏的实际按钮为准。[体积和运行开销](../artifacts/official-chrome-phase9-runtime-footprint.json)记录同一设备生产 APK 从 203.33 MiB 降至 181.85 MiB。进程冷启动的观测中位数比原先高，未证明启动加速。

**Phase 9 子帧进展**　`76ce23f` 的[真机对照](../artifacts/official-chrome-phase9-frame-ports.json)验证了同进程和 OOPIF 嵌套文档上的签名夹具执行、双向定向消息及单子树更新。首段内联脚本在全部 14 个文档中先于扩展执行，原生时序仍待解决。下文较早的只读树结果保留为当时的范围。

**日期**　2026-12-19（Phase 9 开发分支限项真机记录）
**目标宿主**：`com.android.chrome` 159.0.8154.58（锁定）
**实测宿主**　官方 Chrome `159.0.8154.107`，Android 17、SDK 37、arm64-v8a
**Chromium**：`159.0.8154.58` @ `dddaafb376caed960222ec039fe068737c3bb2db`
**引擎参考构建**：`libcem_engine.so`，Fedora 45 构建主机，2026-12-08 重编，27 个 C ABI 导出，sha256 `dd0177ca7f28b109353d61d48f7fd6ce3b0e77d246a6696e8c32a8270af577ba`

> 本轮宿主与锁定源码同属 M159，补丁号不同。下文的 M158 记录是此前版本的实测结果。

本报告只记录**已经发生并被验证**的事实。未完成项明确标注，不以推测代替。

## 2026-12-19　Phase 9.1–9.3 时序、跨进程框架与消息

本轮以 `218c859` 为基线，使用开发证书的 release Loader 和非 debuggable 生产 Runtime。最新[真机记录](../artifacts/official-chrome-phase9-dispatch.json)绑定 `c3ff524`。严格回归 40 项通过，其中 IPC 119 项断言。生产 GN 闭包 17,834 个目标，浏览器产品目标为零，生产 APK 静态检查通过 16 项。

- [联合历史条目对照](../artifacts/official-chrome-phase9-joint-history.json)定位并修复了 iframe.src 重新赋值后主文档查询被拒的问题。最终双包复验 6 帧、8 帧、跨进程嵌套、旧后代拒绝、兄弟子树保留和单个子帧重载。范围限于已绑定的普通活动主文档下的只读查询。
- [四原包对照](../artifacts/official-chrome-phase9-originals-parser.json)覆盖原版 Dashboard 输入、GM 读写与跨域 HTTPS、过滤开关和对照资源。过滤停用时目标加载 10,474 字节，重新启用后被取消。另一分析资源仅有普通网络失败，未计为拦截。
- 消息提交后保持活跃轮询，避免已发送请求等待空闲周期。最终双包复测 GM 计数从 3 连续增加到 6。Violentmonkey 的 document-start 用户脚本在打开、刷新和冷启动中分别晚于首段页面脚本 1197.3、1340.3、1182.8 毫秒。14 文档签名夹具中，未人为延后首段脚本的 13 个文档全部由网页先执行。原生 document_start、子帧注入和消息路由仍未完成。

## 2026-12-19　Phase 9.1 主文档根元素

[13 文档时序记录](../artifacts/official-chrome-phase9-element.json)绑定 `5dc0377`。根元素出现前主文档已能完成证明，扩展等待根元素后再执行。响应保留间隔时两份文件先于首段页面脚本运行。未保留间隔的 12 个文档均未抢先，同批发送根元素和脚本时晚 9.3 毫秒。原生 document_start 仍未达标。生产双包的注册、更新、启停、冷启动、注销、跨进程子帧重载和端口回归通过。

## 2026-12-19　Phase 9.2 跨进程子帧查询

[生产双包真机记录](../artifacts/official-chrome-phase9-oopif.json)绑定 `bf194a1`。普通活动标签上的签名夹具查询到 6 帧，两个同 URL 跨站子帧各有一个 srcdoc。子帧自己刷新后，原文档与后代不再可查，兄弟子树保留。整页刷新复验通过。首轮重新设置 src 后查询被拒，尚未覆盖任意子帧导航和跨帧投递。严格门禁通过，生产 GN 依赖 17,834 个目标，浏览器产品目标为零。

## 2026-12-19　Phase 9 脚本恢复、框架与原包

这些记录使用开发证书的非 debuggable 生产 Runtime 和正常 release Loader。证据按制品分开，均绑定宿主 base APK 与五个 split 的 SHA-256。每次试验使用独立配置，保留配置不增加新扩展。

| 生产代码 | 限定结果 | 证据 |
| --- | --- | --- |
| `43f8a51`，驱动 `8af1b5c` | 语言资源与大包上传修复后的双包再次通过四原包同启用复测。第一次复测在主题关闭后因控件点击拒绝中断，第二次完整通过。严格回归 39 项，生产 APK 检查 16 项，GN 闭包 17,834 个目标，完整浏览器产品目标 0 个 | [最终双包复测](../artifacts/official-chrome-phase9-four-recheck.json) |
| `43f8a51` | 9 个文档均通过真实 Worker 的语言列表检查，36 次双向端口往返、5 次旧文档拒绝、停用再启用和空注册重启通过。AdGuard 大包安装与重启通过，未观察到过滤 | [夹具与原包回归](../artifacts/official-chrome-phase9-language-regression.json) |
| `6ef13ba` | Tampermonkey 修复后冷启动并显示可操作原版弹窗，未验收脚本。此前的中间构建因缺少语言资源启动失败 | [首次失败](../artifacts/official-chrome-phase9-cross-check-initial.json)、[资源缺失](../artifacts/official-chrome-phase9-locale-failure.json)、[弹窗复验](../artifacts/official-chrome-phase9-language.json) |
| `28954df`，驱动 `bae80ea` | **同一配置四个原包均启用**。公网 Fetch 在响应前取消，GM 持久计数 10→11→12→13，三次 HTTPS 正文哈希与直访相同。IANA 三个文档均见四个独立身份，原版编辑器保存 7px 字距，主题和样式独立切换 | [四包实测与失败记录](../artifacts/official-chrome-phase9-four-originals.json) |
| `28954df` | uBlock Origin Lite 2026.1218.1630 与 Violentmonkey 2.50.0 同启用。公网 HTTPS GET Fetch 在未安装和停用时收到 10,474 字节，启用与重新启用时在响应前取消。四轮正常对照均为 TLS 1.3 和 200 | [冷启动及开关对照](../artifacts/official-chrome-phase9-https-fetch.json)、[首次失败](../artifacts/official-chrome-phase9-https-initial.json)、[进程号碰撞和事件缺失](../artifacts/official-chrome-phase9-https-order.json) |
| `c8d6d37` | Violentmonkey 2.50.0 原包编辑器保存脚本，3 个主文档各执行一次，GM 计数 3→4→5→6，3 次 HTTPS 正文与 Chrome 直访哈希相同。观察到脚本晚于 load，明文回环对照失败 | [原包 GM 复测](../artifacts/official-chrome-phase9-gm.json) |
| `375f112` | 修复更新时省略持久标志后丢失注册。冷启动、停用再启用与注销后验证实际执行 | [生命周期](../artifacts/official-chrome-phase9-lifecycle.json) |
| `53ffd97` | 真实用户脚本开关和注册夹具，原版编辑器写入、重读、删除。两个匹配文档未出现用户脚本效果。签名安装、拒绝、更新提权及撤销回归 | [生产试验](../artifacts/official-chrome-phase9-production.json) |
| `07916de` | 受限相邻自有标签，原版弹窗进入 Dashboard 和新建编辑器。返回原文档，编辑器 AX 标签观测不完整 | [标签与四包](../artifacts/official-chrome-phase9-tabs.json) |
| `bdfdad5` | getFrame 查询同 URL 兄弟、about:blank、嵌套 srcdoc。单个子树刷新通过，另一次冷启动发现注册索引缺失 | [框架与失败](../artifacts/official-chrome-phase9-frames.json) |
| `d05e7e1` | 更新脚本库后调度配置写入。九个文档，强制停止后分别核对两条和零条持久模式，两次冷启动符合预期 | [补丁 0007 复测](../artifacts/official-chrome-phase9-persistence.json) |
| `c33124a` | 同扩展 Worker 与主框架双向端口，九个文档共 36 次往返、五次旧文档消息拒绝。另有两次 DNR 失败对照 | [消息与失败对照](../artifacts/official-chrome-phase9-ports.json) |
| `754e57f` | DNR 默认上下文、目标会话和 COLLAPSE 网络取消。受控 HTTP 共 42 次请求，取消 18 次，服务端记录 24 次到达 | [生产双包与网络对照](../artifacts/official-chrome-phase9-network.json) |

当前所有计时样本中，网页首段脚本都早于隔离脚本。未验证账号同步、无痕全链路、跨进程框架、BFCache、完整 Binder 故障恢复及全类型公网网络拦截。历史版本上的回归项不能自动移用于本轮代码。

## 2026-12-19　Phase 9.1 主框架脚本

[首轮生产双包记录](../artifacts/official-chrome-phase9-scripts.json)绑定 `6418ae1`、Chrome 各 APK 与开发签名双包。严格门禁 13 项通过，生产 GN 闭包无浏览器产品目标。受控签名夹具完成 6 个文档、动态脚本注册/更新/注销、重载、同文档导航和 5 次旧文档拒绝。6 次内容脚本都晚于首段页面脚本。仅验证 MAIN 与隔离环境的边界及阶段下界。两个 IANA 公网 HTTPS 文档保留 Stylus 与 Dark Reader 的实际效果。新增原包安装和弹窗结果见[兼容性矩阵](COMPATIBILITY.md)。

## 2026-12-19　Phase 9.0 能力审计

[差异矩阵与技术依赖](architecture/phase9-compatibility.md)区分当前生产路径、上游能力和历史验收。设备双包摘要与 8.6 升级修复一致，保留配置只读检查 10/10。已离线核验 Violentmonkey 和 uBlock Origin Lite 的签名包，功能结论仍待真机操作。

## 2026-12-19　Phase 8.6 原生库修复与保留数据升级

**开发签名双包覆盖后，两次冷启动均通过。** 每次安装前分别验签 Loader 和 Runtime，证书与各自的原包一致。官方 Chrome 未更换。最终双包为 `0.9.0-alpha.1`（versionCode `4718593`），不可调试，未卸载、清数据或重装扩展。[双包摘要、失败记录与真机复验](../artifacts/official-chrome-phase86-in-place-upgrade.json)

1. 首次从 versionCode 1 原子升级。宿主两库以 `0400` 加载，运行时恢复扩展时却把 APK 产品版本当成 Chromium 版本，触发 `MinimumChromeVersionChecker` 断言并退出。此时两款扩展的注册数据仍在。
2. 改用锁定源码的 `159.0.8154.58` 初始化 Chromium 的版本信息，重新绑定 Loader，验签后同版本原子覆盖。两次冷启动均恢复 2/2 项注册，握手进入 `ACTIVE`，18 项引擎能力可用，必需项全部满足。两库内容与 APK 一致，均出现在 Chrome 的可执行映射中。
3. 升级前后 10 项配置一致，扩展的原安装时间和更新时间也未变。管理页核对了两项 ID 和版本，原版编辑器保留 `ChromorphIANA8.6`。两次独立加载 IANA 页面都观察到 7px 标题字间距和动态深色主题。编辑器和管理页首次读取无障碍树时仅见容器，回到前台后才读到内容。

本轮覆盖了两步升级路径。最终双包直接从 versionCode 1 一步升级、正式签名与错配测试仍待验证。[修复原理与边界](architecture/phase8-extension-runtime.md#phase-86-原生库与内核版本修复)

## 2026-12-19　Phase 8.6 升级前真机基线

**双扩展与重启恢复通过，宿主能力报告仍有失败项。** 设备上的 Loader、Runtime 与 12 月 17 日生产制品 SHA-256 一致。该次验收结束时已恢复原配置，本次冷启动时注册表和安装目录均为空。经确认，在官方 Chrome 菜单直接安装同一批 Stylus 2.4.18 和 Dark Reader 4.9.135 原包，保留两者和样式 `ChromorphIANA8.6`。双 APK 仍使用开发证书，未替换或清除数据。

在 IANA 主文档上分别切换两款扩展的效果。先后停止 Chrome 和运行时并重新启动后，新会话恢复两项注册，权限、启用状态及固定顺序一致。原版编辑器保留了网址前缀和规则，标题字间距为 7px，动态深色主题生效。管理页在官方 Chrome 的真实标签中展示两项名称、版本和 ID。

三次冷启动都出现 `Attempt to load writable file`，宿主侧两个原生库未加载，必需项 `webcontents.is_destroyed` 不可用。选包期间还观察到运行时因冻结状态下的 Binder 事务退出，重连后一次安装取消，冷启动后完成安装。详见[真机记录](../artifacts/official-chrome-phase86-upgrade-baseline.json)、[故障边界](architecture/phase8-extension-runtime.md#phase-86-升级前的宿主与运行时)和[升级前后核对步骤](COMPATIBILITY.md#phase-86-升级前后核对)。

以上为第一次覆盖前的独立记录，后续结果见本页上方。

## v0.9.0-alpha.1 发行准备（未发布）

[隔离探针](../artifacts/isolated-builder-probe.json)已核对 `55da7c6` 受保护主分支及其四项 CI。在独立检出中，断网测试 0 失败，4 项缺少可选输入，另有补丁原文与更新源联网测试跳过。联网回归 0 失败，3 项可选输入跳过。原生编译实验与正式发行缓存分开，探针通过不能授权签名。原全量预检下的空目录初始化受内存和磁盘门禁阻止，已验证失败目录隔离且不产生成功凭据。

断网冷编译完成 47,503 步，耗时 2 小时 27 分，内存峰值约 12 GiB。首次签名回归发现新工作区开发证书被 Loader 静态验包误接受，修正后 5 项签名测试、生产闭包和双包 10 项摘要复验通过。实验目录不转为可信缓存，仍需对合入后的主分支重新初始化并复验。

2026-12-19 使用锁定 JDK `21.0.12.1` 和已有开发缓存完成[本机增量演练](../artifacts/release-incremental-profile.json)。单路和双路均通过，systemd 报告内存峰值分别为 2.8 GiB 和 2.5 GiB。测量覆盖现有 Runtime 缓存上的整条本地打包流程，不能外推至 Chromium 原生编译。两次 Loader 的 ZIP 条目内容相同，7 项时间戳不同，整包摘要不同。未注册生产 Runner，未将开发缓存提升为可信缓存。首次全量构建、可信发行缓存初始化及公开仓库任务隔离仍未解决。

[本次实验记录](../artifacts/release-0.9.0-alpha.1.json)中的开发签名 ARM64 双 APK（4718593）已完成增量构建、绑定及目录摘要复验，正式证书校验正确拒绝。其中 Runtime 的摘要与上方首次覆盖时崩溃的版本一致。修复后的两份 APK 均有新摘要。此前全量预检因内存与磁盘不足停止。[main 上的发行预检](https://github.com/100pangci/Chromorph/actions/runs/50217892255) 在检查 Runner 和环境审批配置时失败，未执行签名或草稿上传。

## 2026-12-18　文档审查、运行时错配与许可证分发义务调研（无新真机）

- [发行准备实测](../artifacts/release-readiness.json)：本机完整演练因内存和磁盘低于锁定要求停止。独立增量实验使用开发签名重建 `0.1.0-alpha.1` 双 APK，最终绑定、证书、16 KiB 对齐、11 项文件集、加密传输及解密后摘要复验均通过。新 GN 图 17,833 个目标中浏览器产品目标为 0。另用一次性证书重签实际 Runtime，按新 pin 重建并重签 Loader 后配对通过；旧 Loader 与重签包混配被拒绝。未使用正式密钥。
- **2026-12-18 没有新的真机验证。** 最新的真机证据仍是 2026-12-17 的 Phase 8.6 构建（Stylus 2.4.18 与 Dark Reader 4.9.135 部分兼容，本地 CRX3 安装/更新/权限确认）。目标版本 `0.9.0-alpha.1` 尚未完成正式构建或发行静态配对校验，尚未创建 `v0.1.0-alpha.1` tag，也没有 GitHub Releases 可下载包；`version.json`、版本化 staged `ENGINE_BUILD_ID` 与 `host.properties` 的 `runtime_sha256`（发行静态校验用）属于已准备的构建/发行工程，真机未测。发布流程与签名说明见 [RELEASE.md](RELEASE.md) 与 [SIGNING.md](SIGNING.md)（由发布负责人维护）。
- **运行时错配只读审查结论**：旧 Phase 8.2–8.6 运行期的 pin 只有包名、action、签名证书摘要、固定 `engine_build_id`（`chromorph-extension-runtime-g5-159`）和协议版本；同签名的旧阶段或验收版运行时可能通过握手。`required_capabilities` 只在 HELLO 中发送，服务端不强制，仅四个桥接点显式门控；确定性失败与暂时失败共用最多 4 次盲重试（2s/5s/15s），耗尽后能力失效直到 Chrome 进程重启；宿主 Chrome 版本无硬门禁（`GenericChromeAdapter` 探测并 fail-closed）；诊断仅日志与 `compatibility.json`。ACL/Binder 鉴权本身 fail-closed。目标版本已准备版本化 build id 与 `runtime_sha256` 供发行静态校验，但运行期 `EngineHostConfig` 仍不读 APK 摘要，静态校验不能替代运行期校验。详见 [Phase 8 身份边界](architecture/phase8-extension-runtime.md#运行时错配与身份边界)。
- **许可证分发义务调研**：项目为 GPL-3.0-or-later；现有 APK 缺少随包许可证/第三方 notices，`NOTICE` 与 `licenses/SOURCES.json` 只覆盖直接上游，未覆盖 APK 内全部 Chromium 第三方组件、FFmpeg/ICU/Skia 等；公开发布二进制前需补齐逐 APK BOM、许可证文本、对应源码与 LGPL/FFmpeg 合规材料。见 [LICENSE_COMPLIANCE.md](LICENSE_COMPLIANCE.md)。
- **文档整理**：新增安装指南 [INSTALLATION.md](INSTALLATION.md)，统一旧安装链接；在 README 加入待发布状态下的 GitHub Releases 入口与 RELEASE/SIGNING 链接；为历史 Phase 5/7 结论和限制补充历史适用范围，并同步 Phase 8.2–8.6 的当前能力与限制（第三方扩展仅 Stylus/Dark Reader 部分兼容，子框架/MAIN world/`document_idle`/跨扩展消息/完整编辑器选项/商店安装/自动更新仍未验收）。

## 2026-12-17　Phase 8.6 公网同页与直接安装

- 原版 Stylus 2.4.18、Dark Reader 4.9.135 同时运行在 IANA 的 HTTPS 页面。通过两次主题切换与刷新、两次样式切换验证配色和字间距独立，主环境未暴露扩展 ID。初测用 8.5 生产版和验收版配对完成，分开记录制品。
- 新生产版在 Chrome 扩展菜单提供“安装或更新 CRX 扩展程序”。用户从系统文件选择器选择本地签名包，确认框显示名称、版本、ID 和原生权限警告。更新确认框显示当前版本。管理仍走官方 Chrome 标签内的上游扩展页。
- 最终构建全程在生产运行时直接安装两份原包。冷启动后在原版 Stylus 编辑器使用系统输入连接写入名称和 CSS，再从公网原文档执行全部开关与刷新检查。三个文档分别核对两个隔离环境。弹窗关闭后见到一次迟到的无障碍请求被拒绝，样式读数均符合预期。
- 同一临时密钥签出的 1.0 和 2.0 版本已完成安装与更新。2.0 新增站点权限，拒绝后停用，冷启动仍停用。管理页明确批准后启用，再停用、启用、取消移除、确认移除。最终检查磁盘、管理页和工具栏都已清除该扩展。
- 负向用例中，修改签名的一份包被沙箱校验拒绝，取消安装后无记录，2.0 降级至 1.0 被拒绝且 2.0 仍启用。最初确认事件未登记订阅时，安装安全取消。最终补齐权限检查后未重跑旧版验收驱动的静默安装路径。
- 生产版为不可调试的单服务运行时，调用方仅官方 Chrome，静态检查 15/15，严格架构门禁通过，16,027 个 GN 目标中浏览器产品目标为 0。未接入商店一键安装、后台自动检查更新或批量更新。

[真机证据](../artifacts/official-chrome-phase86.json) · [验证方式](COMPATIBILITY.md#phase-86-公网双扩展与本地安装)

## 2026-12-17　Phase 8.5 生产版交互与两个真实扩展

在同一组 release loader、验收及生产 APK 上分别检查两份商店原包。测试驱动只在验收版中安装、验证恢复和卸载。生产版 ACL 只有官方 Chrome，扩展调试套接字未启用。

| 场景 | 实测结果 |
| --- | --- |
| Stylus 2.4.18 单独运行 | 公网 example.com，TLS 1.3、HTTP 200。生产版原版编辑器由 Android 无障碍控件、触摸和输入法操作。新建变蓝、重开修改变绿，停用恢复透明，再启用变绿，确认删除恢复透明。两次系统返回均保留原文档 |
| Dark Reader 4.9.135 单独运行 | 受控 HTTP 浅色主文档。正文和样本分别由白色和浅灰变为两种深色。关闭后立即恢复，重开后立即变暗，刷新后状态保持。动态主题标记和变量样式表均有核对 |
| 两份原包同时运行 | 验收版从原版 Stylus 弹窗接口录入字间距，切换至生产版。关闭、开启 Dark Reader 并分别刷新时，字间距保持 7px。切换 Stylus 时字间距恢复默认再变回 7px，深色配色保持不变。四个文档都核对了两个独立的扩展环境 |

阻塞依次出现在脚本超过原传输上限、标签桥尚未绑定、Android 字体列表未注册、普通窗口和标签生命周期查询行为与上游不同。已复验上述场景。探索时见到的 Stylus 弹窗 `startsWith` 报错和 Dark Reader Worker 的 `Unknown error` 未定位，仍按部分兼容记录。未验证所有网站、跨进程子框架、MAIN 世界、`document_idle` 和安装更新全流程。

额外的三扩展回归使用验收版、原版 Stylus 和两个签名消息夹具。首次运行因 IPC 并发上限导致弹窗关闭。为只读状态查询增加有限重试后，更新 loader 复测，刷新前后均验证了三个隔离环境、消息应答和 Port，刷新后两次指向旧文档的发送均被拒绝。此版 loader 只复测了三扩展场景。

生产制品静态检查 15/15，严格架构门禁通过，GN 闭包含 16,027 个不同目标，浏览器产品目标为 0。新增脚本分块边界及异常续传的 JVM 测试。

[制品和真机读数](../artifacts/official-chrome-phase85.json) · [复验方法](COMPATIBILITY.md#phase-85-生产版交互与两个商店原包)

## 2026-12-17　Phase 8.4 同一组制品真机复验

原版 Stylus 2.4.18 在官方 Chrome 的 `https://example.com/` 主文档上通过样式应用与撤销检查。复验使用同一个 release loader 和同一组生产版、验收版运行时，测试前核对原包和 APK 哈希。

| 实验 | 真机观察 | 覆盖范围 |
| --- | --- | --- |
| 公网 HTTPS | TLS 1.3、HTTP 200。保存后变蓝，生产版冷启动并重新加载后仍为蓝色，停用恢复透明，再启用变蓝，删除恢复透明 | 验收版原包接口保存和删除，生产版弹窗开关 |
| 原版编辑器 | Android 输入法四次提交名称与 CSS。新建保存变蓝，重开修改变绿，停用和再启用，确认删除后恢复透明。两次系统返回都回到原文档 | 验收版，浏览器输入事件、系统输入连接和无障碍点击 |
| 三扩展并发 | 同一受控 HTTP 主文档中，Stylus 和两份独立签名的测试扩展各有隔离环境。四轮均验证定向往返和同名端口，网页全局标记未变 | 本次最终构建，包含生产版冷启动与刷新 |

两次编辑器打开均确认当前扩展标签与 Chrome 的活动标签、窗口一致。当前受限的 `tabs.create` 拒绝了 HTTPS、其他扩展和后台标签三类请求。单独在验收版刷新同一标签后，两份测试扩展给各自旧文档发送的消息均被拒绝。

一次编辑器运行在停用样式后未能重新定位预期状态的无障碍开关，网页颜色当时已恢复。后续三次完整运行均通过，首次失败原因仍未确定。生产 APK 沿用已通过的 15/15 静态检查及 Linux 严格门禁，浏览器产品目标为 0。未覆盖生产版全程编辑、跨进程子框架和精确的 `document_start` 时序。

[真机复验](../artifacts/official-chrome-phase84-recheck.json) · [此前分组记录与构建门禁](../artifacts/official-chrome-phase84-checkpoint.json) · [复验步骤](COMPATIBILITY.md#复验公网编辑器和并发消息)

## 2026-12-17　普通网页隔离脚本和原版 Stylus

同一份商店 CRX3 在两个独立的空配置中完成实测。普通 Chrome 标签通过 adb 反向端口访问 HTTP 测试页。页面用 `getComputedStyle` 上报背景色，并检查主世界是否出现扩展的运行时 ID 或脚本全局变量。两次均未检测到这些变量。

| 步骤 | 单框架页面 | 主框架含一个同进程子框架 |
|---|---|---|
| 验收版通过原版弹窗保存仅匹配当前 URL 的样式 | 透明 → 蓝色 | 透明 → 蓝色 |
| 切换生产版、冷启动，再刷新 | 两次均自动应用 | 两次均自动应用 |
| 同文档 replaceState | 未重复执行 | 未重复执行 |
| 生产版弹窗样式复选框执行两次 ACTION_CLICK | 蓝色 → 透明 → 蓝色 | 蓝色 → 透明 → 蓝色 |
| 同域不同路径，保留相同元素 ID | 始终透明 | 未执行 |
| 切回验收版，通过原版接口删除 | 蓝色 → 透明 | 蓝色 → 透明 |

生产版不含测试调试入口，ACL 仅含官方 Chrome。验收版通过带 Android 对端校验的本地调试套接字调用原版弹窗的保存、删除接口。因此本轮两种 APK 的原生库摘要不同。生产包静态检查 15/15，Linux 构建机的严格架构门禁通过，完整浏览器产品目标为零。两次卸载后的迟到请求均被拒绝。设备已恢复原配置、驱动和输入、无障碍设置，保留经摘要核对的生产包和 release loader。

这轮 HTTP 基线覆盖主框架、同扩展 JSON 消息和指定样式的应用与撤销。后续公网、编辑器和多扩展实验见上方 Phase 8.4 记录。

[样式读数与操作记录](../artifacts/official-chrome-stylus-styles.json) · [构建与门禁](../artifacts/phase8-extension-content-static.json) · [复验方法](COMPATIBILITY.md#复验网页样式)

## 2026-12-16　Phase 8.2 真机验收与第三方扩展

| 测试范围 | 运行时 | 结果 |
|---|---|---|
| 管理页导航 | 生产版 | 15/15。宿主提交条目与运行时条目匹配，两个管理页独立，重载、返回、旋转和重启恢复均通过 |
| 管理页与弹窗交互 | 验收版 | 68/68。原有 61 项及新增 7 项标签、窗口、权限和消息检查均通过 |
| 签名 CRX3 回归 | 验收版 | 20/20。拒绝篡改签名，重启后同一键在 local 与离线 sync 中保留各自值 |
| 原版 Stylus 2.4.18 | 验收版 | 部分通过。签名安装、后台 Worker、重启恢复、工具栏弹窗、复选框往返和卸载均有真机证据 |

TalkBack 和触摸探索开启时，由 Android 无障碍测试服务触发真实 `ACTION_CLICK`。本次没有评估人工双击手势或语音播报。弹窗文档自行记录了 `inputs=1` 和 `last_value=popup`。强制停止运行时后，Chrome 原进程存活，重启后可重新绑定。

Phase 8.2 当日的生产和验收 APK 使用相同的原生库。生产 APK 不可调试，仅允许签名匹配的官方 Chrome。静态检查 15/15，严格架构门禁通过，GN 闭包中浏览器产品目标为零。测试结束后恢复了原扩展配置、输入法、无障碍设置和原有测试驱动。

该轮仅验证到弹窗交互，网页样式见 12 月 17 日记录。已观察到 `contextMenus.create/remove` 缺失。没有改写第三方 CRX，运行时和宿主均不按扩展 ID、名称或版本分流。

[真机检查明细](../artifacts/official-chrome-g82-159-device.json) · [制品与静态检查](../artifacts/phase8-extension-g82-159-static.json) · [Stylus 实测](../artifacts/official-chrome-third-party-stylus.json)

**架构固化与上游自动同步专项（2026-12-13，无真机）**：上游源码所有权、补丁栈和生产安全已完成整改，设备已于夜间断开，**本节所有结论均为构建、静态或代码级证据，不代表新的真机验收**。

- **补丁栈收敛**：生产栈从 10 个 Thorium 补丁收敛为 3 个（`android-extensions-support`、`allow_manifest_v2_extensions`、`android-extensions-opt-in-ui`）+ 4 个 Chromorph 补丁。逐补丁移除实验在干净树上进行：去掉 opt-in UI 后 `chromorph_extensions_ui.cc` 因缺少 `IDS_EXTENSIONS_ANDROID_DISABLED_*` 编译失败，其余 7 个浏览器产品 UI／品牌补丁移除后 arm64 编译、链接与 APK 打包通过。完整 Thorium 系列仍保留在 `chromorph-engine-build`／`chromorph-legacy` 供历史 reference 构建。
- **构建脚本只读上游**：`build_engine.py`、`build_extension_apk.py`、`build_extension_runtime.py`、`build_enginehost_apk.py` 以及两个 `apply_*_patch.py` 不再修改上游；构建前只做 `--verify-applied`。唯一变更入口为 `tools/sync/apply_patches.py`。
- **可复现性**：干净 pinned 树应用 18 个 legacy 补丁后，333 个规范文件的 SHA-256 全部一致（0 失败），随后恢复生产 7 补丁树。 [clean-reconstruction.json](../artifacts/clean-reconstruction.json)
- **生产安全**：生产 runtime APK 已用新配置重建，`debuggable=false`、ACL 仅 `com.android.chrome`、唯一 exported 组件为 `ExtensionRuntimeService`、无 launcher Activity；loader release 默认剥离验收夹具与 `AcceptanceHarness`。[architecture-gates.json](../artifacts/architecture-gates.json)
- **GN 闭包**：生产 APK 闭包 17,831 个目标，`//chrome/android`、`//chrome/browser`、`//chrome/test`、`//content/shell`、`//headless` 命中 0。
- **来源清单**：新增 `provenance/upstream-provenance.json`，覆盖 8 个上游派生组件、49 个上游文件（repo/commit/path/blob/sha256/派生规则/补丁），`gen_provenance.py --check` 可复验。
- **自动同步**：新增每日 `upstream-watch.yml`、手动 `upstream-sync.yml`、生产 `runtime-build.yml`、每周 `compatibility-matrix.yml`；`native-engine-build.yml` 标记为 archived reference-only。监视演练发现上游已到 Chromium 160.0.8195.35 / Thorium main `6ccaf073`；冲突演练、候选锁生成与 provenance 重建均通过。[upstream-watch.json](../artifacts/upstream-watch.json) · [upstream-sync-drills.json](../artifacts/upstream-sync-drills.json) · [compatibility-matrix.json](../artifacts/compatibility-matrix.json)
- **G7 承载重构（历史，已被下一条原生标签路径取代）**：`chrome://extensions` 曾从 `PopupWindow` 覆盖层改为同窗口 `android.R.id.content` 下的 `SurfaceView`；该覆盖式承载因不是真实标签内容而整体重做，保留此条仅作历史记录。[历史证据](../artifacts/phase8-chrome-extensions-tabhost/README.md)
- **G7 原生标签路径重构（2026-12-13，真机通过）**：管理页改为官方 Chrome 真实标签自身的 `NativePage`，由 `TabDelegateFactory.createNativePage` 的结构接缝安装，页面内容、地址栏、标题、导航条目、缩略图、冻结/恢复与销毁全部走 Chrome 自己的标签生命周期；运行时上游 `ExtensionsUI` 的真实 `WebContents` 渲染进该页面的 `TextureView`，无 Activity 根覆盖层、无 PopupWindow、无 `setZOrderMediaOverlay`、无第二套浏览器。本轮修复：详情页系统 Back（默认 void 槽延迟刷新 + 宿主路由变化取消 + 新建代理保留运行时页面并 `updateUrl`）、标签卡缩略图（软件 Canvas 绘制纹理帧 + 宿主缩略图接口形状发现）、会话恢复 IPC 限流饥饿（事件广播与控制请求分窗限流，22 标签冷启动 0 次 `request rate exceeded`）、恢复工厂实现类差异（从标签自身工厂字段挂钩并按签名匹配）。真机复验冷启动恢复详情路由、详情 Back 回列表、菜单前进回详情、Chrome 刷新保持路由、横屏 surface 重挂、缩略图与恢复工厂。已知缺口：IME 软键盘（`TextureView` 无 `InputConnection`）、无障碍语义、运行时界面语言（仅 en-US pak）、多标签独立路由与关闭重开验收。[证据](../artifacts/phase8-g7-native-tab-route/README.md)
- 当时没有执行上游 160 升级、GitHub Actions 自托管完整 checkout 或第三方原包测试。原包测试进展见本页 12 月 16 日记录。

**Phase 8.1 宿主集成合同收敛（2026-12-13，真机通过）**：本轮在官方 Chrome `158.0.8127.107`（Android 17/SDK 37）上收敛宿主集成层，最终生产制品：`ChromorphExtensionRuntime.apk` 211,727,907 B，sha256 `7a181a6572bb7e2fb59d016dd57d4f43ed6db2667af39611c54c9bca6516ae9d`，`libchromorph_extension_runtime_apk.so` 176,622,152 B，sha256 `97030a9aed5bd3dd59c3c66fcbc2ed220cb14d6206c68292f41e91390defd6e0`，ELF Build ID `2166cdc096e3c30f`，非 debuggable，ACL 仅 `com.android.chrome`；loader release 679,072 B（663.2 KiB），sha256 `d1e65b9ebca54c6d71a3fe718e6d9ab66efc86f3a53bfb9c835c327871cbd63b`，`assets/engine/host.properties` 与运行时 host pin 完全一致。

- **宿主上下文合同**：新增 `HostTabContext`（Tab/Window/Profile/Incognito/Frame/Document、URL/Origin、导航条目身份与代次、活动/可见、用户手势能力、宿主连接代次与会话身份）；`HostPageBridge` 按 profile+标签+逻辑 ID+代次+文档身份校验，迟到/过期请求返回 `document` 错误，标签移除显式撤销注入；注入表 value 不再反向强引用 key。
- **导航身份**：新增 `NavigationMirror`，以运行时 `NavigationEntry::GetUniqueID` 对齐宿主条目；pushState 新增条目、replaceState 原地更新、reload 重绑当前条目、宿主历史遍历复用原映射；被替换索引的旧映射会删除，乱序/迟到提交按代次丢弃。`ExtensionsTabGraft` 对新导航不再复用旧 runtime entry id。
- **发现 fail-closed**：官方 Chrome 158 的 `TabImpl` 体系没有 5 参 navigation-commit Java 方法（`0 commit-shaped methods on ... TabImpl`），loader 明确记录 `entry identity disabled`，不以 URL 相等或首个候选替代；`NativePageSemantics` 对同形状槽位（reload/download/notifyHidingWithBack/destroy）报告 `refusing to choose`，刷新等能力显式不可用；其余能力继续工作（`caps=19`）。
- **工具栏与固定**：运行时 `engine.extension.list` 输出 `pinned`/`pinned_index`；安装完成按上游 `toolbar_actions_model.cc` 的默认固定策略（`extensions.pinned_by_default` 默认 true 且存在 action）写入 `extensions.pinned_extensions`；loader 只绘制固定 action 并按 pref 顺序排序；菜单固定/取消固定、action 点击与页面刷新会即时刷新工具栏，轮询收敛为有界退避且随 Activity attach 状态暂停。
- **真机证据（最终制品）**：G6 action/badge 18/18（默认固定后工具栏出现按钮，badge `G6→G6+` 实时刷新，点击闭环 `clicks=1`）；G6 上游扩展菜单 9/9（入口注入、宿主内菜单、行数与真实 registry 一致、无第二 Activity）；G7 导航 11/11（菜单“管理扩展程序”经宿主 `TabCreator` 打开真实 `chrome-native://extensions` 标签内容区、运行时条目身份 `entry=2/8`、两个管理标签独立运行时页面、Back 销毁代理并保留运行时页面、commit 身份与 NativePage 槽位 fail-closed）。 [G6 action](../artifacts/official-chrome-g6-action-badge.json) · [G6 菜单](../artifacts/official-chrome-g6-extensions-ui.json) · [G7 导航](../artifacts/official-chrome-g7-navigation.json)
- **静态与离线**：`architecture_gates.py` 全部通过（含新增五项永久门禁）；`tests/run_tests.py` 0 失败、3 个因缺失可选分析输入跳过；provenance 覆盖 49 个上游文件/8 个组件且为当前。
- **已知限制（真机实测）**：运行时页面由独立 renderer 绘制到宿主 `TextureView`，宿主无障碍树只暴露页面容器与工具栏，无法从宿主 a11y 触发页面内卡片/路由点击；官方 158 没有 navigation-commit 身份面，Back/Forward/Reload 的条目级镜像保持 fail-closed；`TabImpl.reload` 被混淆且 NativePage 同形状槽位歧义，管理标签刷新不可用；`replaceState` 按上游语义不产生宿主新条目，恢复路由依赖已提交 URL。下一阶段的 IME/无障碍/文本选择需先建立统一的 RemotePage 交互边界。

**Phase 8.2 RemotePage 交互边界与宿主合同收口（2026-12-14，初版构建记录，真机结果见上文）**：本轮在 Phase 8.1 的宿主身份合同之上建立统一的 RemotePage 交互边界，`chrome://extensions` 管理页与 action popup 共用同一条真实通道。

- **交互边界**：loader 新增 `RemotePageBridge`/`RemotePageChannel`（每页单 in-flight、队列上限 24、队满先合并 `set_composing_text`、仍满则向 IME 返回失败）/`RemoteInputConnection`（平台 `InputConnection` 全量实现，编辑转发到运行时真实 `ThreadedInputConnection`，同步查询由 `RemoteTextMirror` 的有界窗口回答）/`RemoteAccessibilityProvider`（把运行时 `WebContentsAccessibilityImpl` 的真实 AX 树映射为宿主 `AccessibilityNodeProvider`）；Surface 承载走 `RemotePageTextureView`/`RemotePageSurfaceView`。没有隐藏 `EditText`、逐字符 JS 注入、截图/OCR 或自绘语义。
- **IME 与选择**：运行时 `RemotePagePeer` 使用真实 `ImeAdapterImpl`/`ThreadedInputConnection`；`SelectionPopupControllerImpl` 的真实选区触发平台 `TYPE_FLOATING` ActionMode，selectAll/cut/copy/paste 走 `WebContentsImpl`。批编辑按上游语义在会话层镜像（上游 `beginBatchEdit/endBatchEdit` 断言专用 IME 线程），批内抑制 selection 事件、最外层关闭时请求新状态；`commitText("\n")` 按上游序列清空组合区并发软键盘 Enter。未实现的完成/纠正/内容提交显式返回 false。
- **文档代次**：每个非 same-document 提交同时递增运行时 `Session.documentGeneration` 与宿主；`DidFinishNavigation` 在提交回调内同步上报，代次先于任何后续页面请求推进；已提交导航按序全部上报（不再用 epoch 丢弃真实提交）。写请求携带宿主代次，运行时执行前拒绝陈旧代次；任意响应携带更高代次时宿主执行与导航事件相同的完整失效（关闭连接、清镜像、取消 ActionMode、失效 AX、重查编辑器），旧文档镜像不会留在新代次之下。
- **12 月 14 日生产制品**：`ChromorphExtensionRuntime.apk` 211,744,291 B，sha256 `1f3e2a0c799856dc43a50b323134a71a1911a26111ecacc478816fe358812b35`；`libchromorph_extension_runtime_apk.so` 176,622,152 B，sha256 `ecd26f6ce8493b05552bb916b8a78e79995f4f610d094222befc36dc12e0c644`，ELF Build ID `3e67683ea2060549`；非 debuggable，ACL 仅 `com.android.chrome`。静态证据 15/15；GN 闭包 17,831 条依赖边、16,025 个唯一目标，浏览器产品目标 0。loader release 703,648 B（687.2 KiB），sha256 `ef7acd72e43b9e1c6be4e1c86f9b73f5c4d037dc45d8fc9acb40c4dabf8fbfbb`，内嵌 `assets/engine/host.properties`（sha256 `bd8e6c05…0e71`）与运行时 host pin 一致。 [生产清单](../artifacts/phase8-extension-g82-build.json) · [静态证据](../artifacts/phase8-extension-g82-static.json)
- **离线验证**：`architecture_gates.py` 全部通过（含 RemotePage 原生管线门禁）；`tests/run_tests.py` 0 失败、3 个因缺失可选分析输入跳过；provenance 覆盖 49 个上游文件/8 个组件且为当前；两个 G7 验收脚本 `py_compile` 通过，交互脚本新增批编辑检查（真实 AX 树验证插入与删除）。
- **验收制品**：`ChromorphExtensionRuntime-acceptance-g82.apk` 211,744,291 B，sha256 `75c0fbcb81bb549c5ffdfdfb71fbff2e5a739c01762fa7a20513237df73214f3`，二进制清单 `debuggable=true`、ACL 为验收版本（官方 Chrome + `dev.cem.ipcdriver`），与生产 APK 分开命名、不发布；路径 `builds/engine/extension-apk-arm64/apks/acceptance/`。 [验收清单](../artifacts/phase8-extension-g82-acceptance-build.json)
- 12 月 14 日设备离线，当天的制品只完成了静态检查。12 月 16 日重建后的真机结果见本页顶部。

**Phase 8.0 基础阶段（2026-12-11）**：独立 `chromorph_extension_runtime` 已在 Android ARM64 完成真实编译与链接。`.so` 为 4,895,960 B，Build ID `4156909961f36555`。真机 8/8 检查验证了 Chromium manifest、扩展 ID、权限解析及拒绝路径。GN 闭包包含 7,461 个传递目标，完整浏览器产品目标命中数为 0。下一阶段为独立 Content embedder、真实 BrowserContext 和 ExtensionSystem。Phase 7 M1–M9 的验证仍属于完整 EngineHost 基线。 [Phase 8 架构与复现](architecture/phase8-extension-runtime.md) · [制品清单](../artifacts/phase8-extension-runtime-build.json) · [真机记录](../artifacts/phase8-extension-runtime-smoke.json)

**Phase 8 G3（2026-12-12，真机通过）**：Service-only `ChromorphExtensionRuntime.apk` 已真实构建，并在 Android 16（SDK 37）arm64 设备上以 14/14 通过真机冒烟；包名 `org.chromorph.extension_runtime`，无 Activity/Launcher。APK 206,008,468 B，`libchromorph_extension_runtime_apk.so` 172,886,600 B，Build ID `526f7014b522370a`；APK v2 签名。运行时在 Service 进程内启动真实 Content browser，JNI 建立 `PrefService`、`ChromorphBrowserContext`、扩展 keyed services、`ExtensionSystem` 与 `ExtensionRegistry`，并加载 unpacked 最小 MV3 样例。APK 静态证据 15/15 通过；未剥离 ELF 的 744,776 个符号中 Chrome 产品类命中 0；三个 LOAD 段均为 16 KB 以上对齐；GN 闭包 17,763 条依赖边、15,957 个唯一目标，浏览器产品目标命中 0。真机验证覆盖 Service 启动、扩展字段、进程存活、Preferences 落盘、force-stop 重启、稳定 ID 与重启后持久化；脚本结束时 force-stop 并锁屏。独立三维度语义审查共 19 项（1 confirmed、7 uncertain、11 refuted），未发现 G3 最小加载路径的新阻断；Preferences 异步落盘补丁另行审查无发现。后续在累计 G4 APK 上复跑同一路径仍为 14/14；冒烟证据链接记录最近一次累计运行，G3 专用构建制品仍由构建清单记录。 [构建清单](../artifacts/phase8-extension-apk-build.json) · [静态证据](../artifacts/phase8-extension-apk-static.json) · [冒烟证据](../artifacts/phase8-extension-apk-smoke.json) · [审查证据](../artifacts/phase8-extension-semantic-review.json)

**Phase 8 G4（2026-12-12，真机通过）**：同一 Service-only APK 已打通无 JVM 的 sandboxed extension renderer 与 MV3 Service Worker。最终 APK 209,203,348 B（sha256 `4fe600adfe1f9ed34c7c77e3799604b6ff8afdf0571dc15648147d5651600772`），`libchromorph_extension_runtime_apk.so` 175,966,792 B（sha256 `a4a3368f3f9c5b399cceef6378a0f440b577bca6146e6fc846403f3f067bc841`），Build ID `8a606651b47de771`；未剥离 ELF 758,841 个符号，Chrome 产品类命中 0；GN 闭包 17,766 条依赖边、15,960 个唯一目标，浏览器产品目标 0；静态证据 15/15。真机 19/19 通过：`ProcessManager` 跟踪运行中的 SW（`render_process_id=2`）、`storage.local` 写入并跨 force-stop 重启持久化（nonce 稳定，`g4_sw_starts` 17→18）、DNR 静态规则集 `g4_static_rules` 加载 2 条规则且重启后保持。期间补齐 `SiteInstanceGotProcessAndSite` → `ProcessMap`、SW 关联接口绑定（`ServiceWorkerHost`/`RendererHost`/`EventRouter`/`WebRequestHost`）、安装期 DNR 索引、`PermissionsUpdater` 所需的 `ExtensionManagementClient` 与 webstore 委托；独立复核后又补齐 `DoesSiteRequireDedicatedProcess`/`IsSuitableHost` 多扩展进程隔离、扩展 frame 的 `LocalFrameHost` 绑定，并统一拒绝整个 `webstorePrivate` API 面以消除无 sign-in/无安装后端的空指针路径。最终 APK 上 G3 路径回归 14/14；脚本结束 force-stop 并锁屏。多扩展与扩展页面尚无真机夹具，扩展上下文间消息、动态规则、事件唤醒、页面承载与官方 Chrome 宿主对接仍属 G5–G8。 [构建清单](../artifacts/phase8-extension-g4-build.json) · [静态证据](../artifacts/phase8-extension-g4-static.json) · [冒烟证据](../artifacts/phase8-extension-g4-smoke.json)

**Phase 8 G5（2026-12-12，真机通过）**：官方 Chrome 的宿主嫁接层已切换到新生产运行时 `org.chromorph.extension_runtime`（build `chromorph-extension-runtime-g5-159`，protocol 1）；Phase 7 的 M1–M9 验收在真实 `MessageService`/`StorageFrontend`/`ExtensionActionManager`/`EventRouter`/`CompositeMatcher` 上重跑。生产 APK 209,367,267 B（sha256 `13b606da1c0895771316b6ffc761bd601cc24c4d033f875f6dd58642556ba62e`），`libchromorph_extension_runtime_apk.so` 176,032,328 B（sha256 `5b11af91f6c91d05058b3bc6d85399ef074160be539f025f7ad7206d77856369`），Build ID `222013caf5d11774`，签名证书 SHA-256 `32a2fc74…dad1e0`；验收 ACL 版本仅 ACL 资产不同（sha256 `3bf91fa5f7304d186aa1b2efd6ca7aa8d0fc181299bc8a481e884b9a92a5df83`）。静态证据 15/15：无 Activity、单一 arm64 库且 16 KB 对齐、759,235 个符号中 5 个 Chrome 产品类命中 0、GN 闭包 17,766 条边/15,960 个唯一目标/浏览器产品目标 0、16 个 JNI 服务方法齐全。真机 M2–M9 共 102/102 通过，新增 M3b 禁用状态跨重启 5/5，合计 107/107：M2 握手/注册表探测 19；M3 unpacked 安装、禁用/启用/重载/卸载与重启恢复 12；M3b 禁用状态跨重启保持与清理 5；M4 storage 10 与 action/event/DNR 12；M5 六项宿主能力 12；M6 真实 tabs 事件与重启 resync 11（incognito UI 分支因未提供 UI 坐标标记 SKIP）；M7 CDP 5；M8 真实 block/allow/redirect 12；M9 页面 ↔ MV3 SW 双向消息 9。期间修复了七处真实缺陷：空实现的 `ChromorphExtensionLoader::OnExtensionInstalled` 未调用 `AddNewOrUpdatedExtension`，导致 IPC 安装成功但 registry 为空；`MessageService::OpenChannelToExtension` 因 `ExtensionsAPIClient` 未提供 `MessagingDelegate` 而空指针崩溃，现以独立的 `ChromorphMessagingDelegate` 返回无 tab/禁用 native messaging 的显式结果；验收脚本的 LevelDB 解析器只接受 FULL 记录，会漏掉跨 32 KiB 块边界的 storage 写入（M9 worker 记录），现按 FIRST/MIDDLE/LAST 重组；独立复核后又修复四处：安装与 storage 原共用 `last_operation` 槽，现每次异步操作分配单调 `operation_id`，完成结果按 id 存入有界结果表，等待方只取自己的 id，消除并发覆盖、结果被后续请求覆盖与陈旧结果三类问题；恢复路径原经默认 delegate 清空持久化的禁用原因，现覆盖 `GetDisableReasonsOnInstalled` 继承真实 prefs，用户禁用的扩展跨重启保持禁用；消息取消/超时/容量淘汰原只删记录不关真实通道，现保存 opener `PortId` 并调用 `MessageService::CloseChannel`，且按 `timeout_ms` 投递真实超时任务；DNR 求值原硬编码 `has_host_access=true` 与 `PageAccess::kAllowed`，现经 `WebRequestPermissions::CanExtensionAccessURL` 读取扩展真实 host 权限，并返回 `evaluated`/`page_access`。生产 ACL 复验 4/4：驱动包被 ACL 拒绝注册，审计日志记录 denied UID。边界：第三方 CRX/CWS、扩展菜单/Popup/管理页、多版本适配仍属 G6–G9；生产运行时显式禁用扩展→native messaging。 [G5 构建清单](../artifacts/phase8-extension-g5-build.json) · [G5 静态证据](../artifacts/phase8-extension-g5-static.json) · [生产构建清单](../artifacts/phase8-extension-g5-production-build.json) · [生产静态证据](../artifacts/phase8-extension-g5-production-static.json) · [M2](../artifacts/official-chrome-m2.json) · [M3](../artifacts/official-chrome-m3.json) · [M3b](../artifacts/official-chrome-m3-disable-restore.json) · [M4 storage](../artifacts/official-chrome-m4.json) · [M4 capabilities](../artifacts/official-chrome-m4-capabilities.json) · [M5](../artifacts/official-chrome-m5-host-capabilities.json) · [M6](../artifacts/official-chrome-m6-tabs.json) · [M7](../artifacts/official-chrome-m7-cdp.json) · [M8](../artifacts/official-chrome-m8-dnr.json) · [M9](../artifacts/official-chrome-m9-page-bridge.json) · [生产 ACL](../artifacts/official-chrome-acl-production.json)

**Phase 8 G6（2026-12-12，真机通过，工具栏入口切片）**：上游 M159 扩展工具栏入口已真实呈现在官方 Chrome 内。Loader 通过 framework `Activity.onCreate`（不命名任何混淆宿主类）在主线程重试定位宿主 `toolbar_buttons` 资源条（特征匹配 `Resources.getResourceEntryName`，跨版本不硬编码），把使用上游 `chrome_extension` 矢量图标的 ImageButton 追加为最后一个工具栏按钮；点击后以 M159 `extensions_menu.xml`/`extensions_menu_item.xml` 的结构移植弹出扩展菜单，行数据经鉴权 IPC `engine.extension.list` 从真实 `ExtensionRegistry` 拉取。期间修复模块资源必须经模块包 Context 解析的关键缺陷：宿主 Resources 不认识模块资源 ID，首次注入曾以 `Resources$NotFoundException` 杀死 Chrome 进程。菜单行内开关调用运行时已有的 `engine.extension.enable/disable`，成功或失败后都以真实 registry 重新读取，失败回弹。真机验收 12/12：入口注入、引擎会话、registry 探针、无障碍节点可见（content description，不依赖固定坐标）、菜单打开、菜单行数与 registry 一致（3=3）、宿主内菜单文本（中文上游字符串）、截图、开关可见、禁用生效（`enabled=false`）、刷新计数 3→2、重新启用恢复。M2 回归 19/19。边界：`ExtensionsMenuMediator`/coordinator 完整移植、Popup、`chrome://extensions` 管理页与管理入口仍属 G6 后续与 G7（action 按钮/badge 已在下一段落地）。 [G6 验收](../artifacts/official-chrome-g6-extensions-ui.json) · [截图](../artifacts/official-chrome-g6-extensions-ui.png) · [日志](../artifacts/official-chrome-g6-extensions-ui-logcat.txt)

**Phase 8 G6（2026-12-12，真机通过，action 按钮与 badge 切片）**：扩展 action 的真实状态已从运行时贯通到官方 Chrome 工具栏。运行时侧移植 M159 上游 `extension_action_api.{h,cc}` 到 `engine/extension_apk/`，由 `ChromorphActionAPIProvider` 注册 `action`/`browserAction`/`pageAction`；JNI `engine.extension.action` 的 `op=get` 直接读取真实 `ExtensionAction`（badge 文本/颜色、title、popup、显隐）并经 `ExtensionActionIconFactory` 生成 PNG，`op=click` 经 `DispatchExtensionEventJson` 派发 `action.onClicked`。Loader 在 `toolbar_buttons` 菜单入口之后按宿主实测可用宽度注入真实 action 按钮（PNG 图标、badge TextView、3 秒轮询；溢出策略在 G7 溢出切片中补齐），无 popup 时点击直接回传运行时。期间修复了并发客户端的真实缺陷：Android 对同一 Service 的多个 bind 客户端只调用一次 `onBind`，原 `EngineBinder` 只允许一个 UID 注册，导致 loader 的注册被已连接的验收驱动拒绝；现由 `EngineIpcService.RouterBinder` 按 `Binder.getCallingUid()` 为每个 UID 维护独立 `EngineBinder`/`IpcPeer` 会话，每次注册都重走 ACL；注销按注册时的 callback binder 身份匹配，旧客户端断开不会清空同 UID 的新会话。真机验收 17/17：预清理残留夹具、unpacked 安装、按钮注入（真实 icon、badge `G6`）、无障碍节点可达、截图、点击、运行时 badge 更新为 `G6+`、worker 观察点击、宿主实时刷新、驱动独立读到 `clicks=1`、卸载清理。M2 回归 19/19。边界：`ExtensionsMenuMediator`/coordinator 完整移植、Popup 承载、`chrome://extensions` 管理页仍属 G6 后续与 G7。 [G6 action 验收](../artifacts/official-chrome-g6-action-badge.json) · [截图](../artifacts/official-chrome-g6-action-badge.png) · [日志](../artifacts/official-chrome-g6-action-badge-logcat.txt)

**Phase 8 G8（2026-12-12，真机通过，签名 CRX3 安装与运行）**：运行时现在经上游 `CrxInstaller`（settings-page off-store silent 路径）安装真实 CRX3 包，签名校验与扩展 ID 派生全部由上游完成，不再只接受 unpacked 目录。验收 APK 209,957,091 B（sha256 `9b3980206b579f0fe4f4fedb6580100dd83f97f7739b603e34747368d210f2f8`），`libchromorph_extension_runtime_apk.so` 176,425,544 B（sha256 `e7fd96c28ec7878cecdd16ef3d82cc1adffc195ed583aed7856fe59d99bdcf65`），Build ID `cbeff15d544bee5c`；静态证据 15/15：761,252 个定义符号中 5 个 Chrome 产品类命中 0，GN 闭包 17,771 条依赖边、15,965 个唯一目标、浏览器产品目标 0，`//components/services/unzip:lib` 在闭包中。生产 APK（Chrome-only ACL）同尺寸，sha256 `4cecb5753ca11b1e440f998f7bd4ac61fdaeef973bfeaa961f880d8c22e17f6d`，静态 15/15，生产 ACL 拒绝验收驱动 4/4，生产 APK 上 M9 9/9。G8 真机 19/19：签名 CRX3 安装后 ID 与签名头一致（`pilcbpejlnadinodepofdhmccjochmam`），registry 列出 name/version；MV3 worker 经真实 `MessageService` 收到外部消息并回包，`chrome.storage.local` 记录 nonce 与扩展身份；篡改签名以 `CRX_SIGNATURE_VERIFICATION_FAILED`（typed `sandbox_failure_detail=18`）拒绝且不影响有效安装；force-stop 重启后从 prefs 重建 `kInternal` 扩展并恢复为 enabled 条目，随后卸载干净。期间修复三处真实缺陷：utility 进程未注册 `unzip::UnzipperImpl` 导致 “Could not unzip extension”，新增 `ChromorphContentUtilityClient` 并打包 `components_strings`；CrxInstaller 成功回调早于 Preferences 落盘，重启恢复丢失，安装结果改为 `CommitPendingWrite` 后发布，卸载与启用/禁用也强制提交 prefs，并为 manifest 增加磁盘回退；sandbox 错误原误用 `CrxInstallError::detail()`，现按类型读取 `sandbox_failure_detail()`。同一构建回归 M2–M9 102/102 + M3b 5/5 + G6 action/badge 17/17，离线测试 0 failure/4 skip。边界：夹具 CRX 由测试密钥签名，不是 CWS 第三方扩展；CWS 安装后端、安装确认 UI、Popup 与管理页仍未接入；动态 DNR 仍未覆盖。 [G8 验收](../artifacts/phase8-extension-g8-crx-install.json) · [日志](../artifacts/phase8-extension-g8-crx-install-logcat.txt) · [构建清单](../artifacts/phase8-extension-g8-build.json) · [静态证据](../artifacts/phase8-extension-g8-static.json) · [生产构建](../artifacts/phase8-extension-g8-production-build.json) · [生产静态](../artifacts/phase8-extension-g8-production-static.json) · [生产 ACL](../artifacts/official-chrome-acl-production.json) · [生产 M9](../artifacts/phase8-extension-g8-production-m9.json)

**Phase 8 G7（2026-12-12，真机通过，action popup 跨进程承载切片）**：扩展 manifest 的 `default_popup` 已在官方 Chrome 内打开并由运行时真实扩展 renderer 绘制。运行时新增 `ChromorphPopup`：真实 `WebContents` + `WindowAndroid` + upstream `Compositor`/`cc::slim` 图层把页面渲染到宿主提供的 `android.view.Surface`；`ExtensionActionPopupContents` 的 auto-resize 语义（25–800×600、`EnableAutoResize`、`ResizeDueToAutoResize`）直接沿用。Loader 侧移植 `ExtensionActionPopup` 生命周期：锚定 action 按钮的 focusable `PopupWindow`、`onLoaded` 后才显示、按 decor 封顶、`window.close()`/外部点击/返回键/再次点击 action 关闭；触摸与键盘经鉴权 Binder 事务（`CODE_ATTACH_SURFACE`/`CODE_POPUP_INPUT`）转发到运行时 `EventForwarder`，不经过 WebView。期间修复两处真实阻断：`WebContents.setDelegates` 的宿主容器改用最小 `FrameLayout` + upstream `EmptyInternalAccessDelegate`，避免把 embedder_support 的 optimization_guide JNI 闭包拖进运行时 APK；`engine.extension.popup` 原先误用通用 `requireId`，导致 `state`/`close` 在到达控制器前被拒。真机 9/9：运行时 `ExtensionAction` 暴露 `has_popup=true` 与正确 `chrome-extension://<id>/popup.html`；popup 渲染截图；页面自证 `opens=2`；两次触摸注入后 `clicks=2`；GROW 后窗口实测放大且 `grows=1`；CLOSE 触发 `window.close()` 后宿主窗口消失且 `closes=1`；清理阶段读回 storage 并卸载（removed=1、remaining=0）。静态证据 15/15：APK 210,466,339 B（sha256 `7a2df999…dc6e`），Build ID `4754737fd66f3784`，761,356 个符号中 Chrome 产品类命中 0，GN 闭包 17,810 条边/16,004 个唯一目标/浏览器产品目标 0。边界：popup 内链接打开被显式拒绝（运行时尚无宿主标签模型）；`chrome://extensions` 管理页、developerPrivate、Content Script 隔离世界与消息通道仍属 G7 后续；本切片用验收 ACL 构建，生产构建稍后复验。 [G7 popup 验收](../artifacts/phase8-extension-g7-popup.json) · [静态证据](../artifacts/phase8-extension-g7-popup-static.json) · [渲染截图](../artifacts/g7-popup-render.png) · [输入/缩放截图](../artifacts/g7-popup-input-grow.png) · [关闭截图](../artifacts/g7-popup-closed.png) · [日志](../artifacts/phase8-extension-g7-popup-logcat.txt)

**Phase 8 G7（2026-12-12，真机通过，工具栏 action 溢出切片）**：工具栏不再固定内联 4 个 action。Loader 按上游 `ExtensionActionListMediator` 的宽度策略（`availableWidth / toolbar_button_width`）从宿主真实视图树计算容量：统计 `toolbar_buttons` 中非本切片子视图的实测宽度并跳过 GONE 的宿主 stub（`signin_button_stub`），为 URL 栏保留固定最小宽度，超出的 action 不绘制。运行时 `engine.extension.list` 新增 `has_action`/`has_popup` 两个字段，直接来自真实 `ExtensionActionManager::GetExtensionAction`；loader 因此不再对没有 manifest action 的扩展逐个发 `action op=get` 探测。未内联的 action 保留在扩展菜单行：点击行时按上游语义执行该 action，有 popup 的走同一个运行时 popup（锚定内联按钮；不可见时锚定扩展入口），无 popup 的经 `engine.extension.action op=click` 派发 `action.onClicked`。真机 4 个 action 夹具验证：`screen=1440 left=162 used=662 minUrl=405 button=162 budget=211` → 内联 1、菜单承载 3；修复后 home `[0,162]`、URL `[271,616]`（345 px 可视）、`+` `[616,792]`、扩展入口 `[792,954]`、内联 action `[954,1116]`、tab switcher `[1116,1278]`、menu `[1278,1440]`，无重叠；溢出菜单中 popup 行真实打开/放大/关闭运行时 popup，observer 行点击返回 `ok=true`。边界：action 顺序仍取 registry 安装顺序，尚未接上游 `ToolbarActionsModel` 的固定/取消固定与拖拽；IME/无障碍细项与 `chrome://extensions` 管理页仍属 G7 后续。 [G7 溢出证据](../artifacts/phase8-extension-g7-toolbar-overflow.json) · [静态证据](../artifacts/phase8-extension-g7-toolbar-overflow-static.json) · [布局截图](../artifacts/g7-toolbar-overflow.png) · [菜单截图](../artifacts/g7-extensions-overflow-menu.png) · [popup 打开](../artifacts/g7-overflow-popup-open.png) · [popup 放大](../artifacts/g7-overflow-popup-grow.png) · [popup 关闭](../artifacts/g7-overflow-popup-closed.png) · [日志](../artifacts/g7-toolbar-overflow-logcat.txt)
**Phase 8 G7（2026-12-13，真机通过，chrome://extensions 宿主入口切片）**：官方 Chrome 158 没有扩展 WebUI，标签导航到 `chrome://extensions/` 只会提交 `ERR_INVALID_URL`，但地址栏与历史保留真实 URL。本轮在中间层造出完整入口：loader 通过 JNI 锁定的 `TabImpl.getUrl()` 观察活动标签，用运行时真实上游 Thorium M159 管理页（真实 `ExtensionRegistry`/`developerPrivate`）覆盖标签内容区，Chrome 自己的工具栏与地址栏保持可见；不启动第二套浏览器、不用 WebView、不自绘管理页。`HostTabBridge` 按形状（单参数简单名 `LoadUrlParams`，不硬编码方法名/序号）解析并挂钩 `TabImpl.loadUrl`：菜单「管理扩展程序」经真实宿主导航把 chrome://extensions 写进地址栏，「管理此扩展程序」深链 `?id=` 直达上游页面自己的详情视图，loader 自造的「详情」BottomSheet 已删除。真机 4/4：地址栏输入后页面打开且地址栏保留 chrome://extensions；返回键关闭覆盖页并交还 Chrome 历史回到上一页；菜单管理入口真实导航后打开；`?id=` 深链直接渲染上游详情。期间修复启动恢复标签早于引擎 Binder 会话导致的一次性打开失败（700 ms 退避重试）与预测性返回绕过 View 按键监听的问题（在 `onDismiss` 仍处于 chrome://extensions 时交还 back）。复核后又修复并真机回归：标签切回同一 URL 时重开（非活动标签清除 URL 通知记录）、异步打开 in-flight 去重与迟到结果关闭、焦点丢失不再误判为返回（真实返回由页面窗口的 `OnBackInvokedCallback` 标记；Chrome 158 实测选中 `(int,GURL)` LoadUrlParams 构造器 kind=4）。回归 2/2：切到新标签再切回后页面重开；Chrome 菜单抢焦点只收起覆盖层，地址栏 URL 不变且不回退。边界：页面内 `history.replaceState` 路由不回写 Chrome 地址栏；聚焦 PopupWindow 在 Chrome 菜单获得焦点时会被收起，需从入口重开；卸载确认对话框仍属 G8 后续。 [入口证据](../artifacts/phase8-chrome-extensions-entry/README.md) · [手动输入](../artifacts/phase8-chrome-extensions-entry/manual-omnibox-entry.png) · [返回](../artifacts/phase8-chrome-extensions-entry/back-returns-to-host-page.png) · [菜单入口](../artifacts/phase8-chrome-extensions-entry/menu-manage-extensions.png) · [详情深链](../artifacts/phase8-chrome-extensions-entry/menu-manage-this-extension-details.png) · [日志](../artifacts/phase8-chrome-extensions-entry/logcat.txt)

**Phase 8 G7（2026-12-13，真机通过，chrome://extensions 标签内容区承载）**：管理页承载由聚焦 `PopupWindow` 改为活动自身 `android.R.id.content` 下的透明 `FrameLayout` + `SurfaceView`（`setZOrderMediaOverlay`），inset 由 `HostToolbarAnchor.toolbarBottomOnScreen` 在 `OnGlobalLayoutListener` 中按宿主工具栏底边实时计算。真机 10 项：菜单入口与地址栏入口均打开上游页面；聚焦地址栏并弹出软键盘后页面保留并下移；Chrome 主菜单覆盖时页面与地址栏保留；宿主返回销毁页面并回到 `example.com`；横竖屏切换后 Surface 与 inset 自动适配；进程重启恢复的 chrome://extensions 标签重新承载；扩展菜单开关仍禁用/启用真实 registry。期间修复承载常驻后暴露的深链缺陷：页面已显示时，行内「管理此扩展程序」被 `open()` 幂等早退忽略；现经新增 `engine.extensions.page op=navigate` 在同一个页面 `WebContents` 上执行真实导航（`ChromorphPopup::Navigate`，仅管理页 host 接受，URL 限 `chrome://extensions`），地址栏同步 `?id=`，宿主返回又回到列表路由。生产运行时 APK 211,711,523 B（sha256 `f848ef8e…ab12e`），release loader 582,884 B（sha256 `141adcac…f6ba`）。边界：页面内部 `replaceState` 不回写地址栏；页面未接 IME；卸载确认仍走 loader 对话框。 [承载证据](../artifacts/phase8-chrome-extensions-tabhost/README.md) · [页面](../artifacts/phase8-chrome-extensions-tabhost/tabhost-page.png) · [焦点保持](../artifacts/phase8-chrome-extensions-tabhost/tabhost-focus.png) · [菜单覆盖](../artifacts/phase8-chrome-extensions-tabhost/tabhost-chrome-menu.png) · [地址栏入口](../artifacts/phase8-chrome-extensions-tabhost/tabhost-omnibox.png) · [深链](../artifacts/phase8-chrome-extensions-tabhost/tabhost-manage-deeplink.png) · [日志](../artifacts/phase8-chrome-extensions-tabhost/logcat.txt)

**Phase 6.0（2026-12-10）补充**：能力框架、宿主身份完整性、生产 IPC（自定义帧 + Binder 传输 + 每事务 UID/签名鉴权）、宿主挂载流水线与独立引擎宿主 App 已实现并通过构建与 JVM 测试；DEX 解析在真实 Chrome 158 APK 上复核。引擎宿主尚未嵌入原生扩展运行时，扩展能力如实为 UNSUPPORTED。真机挂载证据待设备解锁后补齐，详见 §11。

**Phase 7.0 M3–M9（2026-12-11）真机闭环**：M3 扩展管理、M4 storage/action/event/DNR、M5 六项宿主能力、M6 真实标签事件进入 MV3 SW、M7 进程内 CDP、M8 原生 DNR 决策经 CDP Fetch 真实 block/allow/redirect、M9 官方 Chrome 页面 ↔ 引擎 MV3 SW 双向消息，全部在官方 Chrome 158.0.8127.107 上通过验收。期间修复了一个双向同步 Binder 事务死锁（两个进程都在持锁状态下调用对方回调），根因与修复见 §12.10。M10–M12 仍未开始，边界见 §12.12。

**历史结论（2026-12-09 Phase 5.0）**：当时选用**方案 B**（独立 Chromium 扩展运行时 + 版本化 IPC + 官方 Chrome 宿主嫁接层 + 上游同步），边界与分工见 `docs/architecture/engine-host-graft.md`，逐能力源码分类见 `docs/ENGINE_CAPABILITY_MATRIX.md`。扩展运行时的能力已在参考 APK `org.cem.reference` 上完成真机验收：**Seeded、Registered、Running 三级全部通过**（45/45 required checks + 1 informational），DNR 与 `chrome.tabs` 两个运行时 PoC 通过（§8.3）。这证明上游 M159 扩展系统在本仓库的补丁构建中真实工作；它**不**证明官方 Chrome 已获得扩展能力——官方 Chrome 仍不编译扩展系统、`libchrome.so` 仍无 C++ 导出，方案 B 的生产 IPC 与官方宿主嫁接层尚未实现，引擎 `.so` 仍未进入官方 Chrome 进程。本轮 Linux 构建主机凭据缺失，无法重编参考 APK/引擎/上游补丁，因此参考 APK 内嵌夹具仍是旧版，验收通过 `run-as` 刷新（报告记录刷新前后哈希，不隐藏差异）。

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
| 参考运行时扩展验收（Seeded/Registered/Running） | ✅ 驱动 | — | **✅ 参考 APK** | ✅ 真机 | ✅ 扩展系统 | **✅ 真机（2026-12-09，§8.2）** | **✅ 内置夹具；第三方 ❌** |
| DNR / tabs 运行时 PoC | ✅ 夹具 | — | ✅ | ✅ 真机 | ✅ | **✅ 真机（2026-12-09，§8.3）** | — |
| 方案 B 生产 IPC / 官方 Chrome 宿主嫁接 | ✅ 设计 | — | **✅ APK** | **✅ 真机** | **✅ 真机** | **✅ 真机（官方 Chrome）** | **✅ 内置 G5/G8 夹具；第三方 ❌** |
| Phase 8 G4 扩展运行时 APK（SW/storage/DNR） | ✅ | — | **✅ APK** | **✅ 真机** | **✅ 真机** | **✅ 真机（MV3 SW）** | **✅ 内置 G4 夹具；第三方 ❌** |
| Phase 8 G5 生产 IPC 与官方 Chrome 宿主（M2–M9） | ✅ | — | **✅ APK** | **✅ 真机** | **✅ 真机** | **✅ 真机（官方 Chrome）** | **✅ 内置 G5 夹具；第三方 ❌** |
| Phase 8 G6/G8 扩展 UI 与签名 CRX3 | ✅ | — | **✅ APK/模块** | **✅ 真机** | **✅ 真机** | **✅ 真机（官方 Chrome/运行时）** | **✅ 内置 G6/G8 夹具；CWS 第三方 ❌** |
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
| Phase 5 | Chrome Integration | **独立 .so 形态不可能；方案 B 已采纳** | 参考运行时扩展验收跑到 Running（§8.2）；官方 Chrome 侧 IPC/宿主嫁接未实现（`docs/architecture/engine-host-graft.md`） |
| Phase 6 | Upstream Update Verification | **完成（制品侧）+ 工具就绪（源码侧）** | 真实版本切换实验通过（§3.7）；`gen_lock.py` 可执行一次版本迁移 |
| Phase 7 | 官方 Chrome × 原生扩展引擎（方案 B） | **M1–M9 真机通过（2026-12-10/11）；M10–M12 未开始** | 独立 EngineHost 真正启动 Chromium 浏览器进程与扩展系统；M3 管理、M4 storage/action/event/DNR、M5 宿主能力、M6 tabs、M7 CDP、M8 DNR 执行、M9 页面↔SW 消息均已在官方 Chrome 158 上验收，证据见 `artifacts/official-chrome-m{2..9}*.json` 与 §12.3–§12.11 |
| Phase 8 | 独立原生扩展运行时（重制） | **G1–G4、G5–G8 及 Phase 8.2–8.6 真机通过。2026-12-19 复验 `0.9.0-alpha.1` 开发签名双包覆盖升级。正式签名构建和发布待完成** | 独立运行时 `.so` 真机 8/8；Service-only APK 无 Activity，闭包 0 个浏览器产品目标，静态 15/15；G3 验证真实 BrowserContext/Registry/Preferences；G4 验证 javaless renderer、MV3 SW、storage 与静态 DNR；G5–G8 与 Phase 8.1–8.6 在官方 Chrome 宿主完成工具栏入口/菜单/action/badge、popup、`chrome://extensions` 标签内容区、隔离内容脚本、本地 CRX3 安装/更新/权限确认；第三方原包 Stylus 2.4.18 与 Dark Reader 4.9.135 仅部分兼容。证据见 `artifacts/phase8-extension-{runtime,apk,g4-,g5-,g7-popup,g7-toolbar-overflow,g8-}*.json`、`artifacts/official-chrome-{m2..m9,acl-production,m*-compatibility,g6-extensions-ui,g6-action-badge,phase84-recheck,phase85,phase86,third-party-stylus,stylus-styles}.json` |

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
| `verify_exports.py` | 27 个符号三方一致（map / header / JSON；2026-12-08 重编后口径，历史 25 符号记录见 §7.3） |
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

> 本节保留 2026-12-07 的状态。其中“扩展验收驱动静态完成、尚未跑过”一条已被 2026-12-09 的 §8.2/§8.3 取代：参考运行时已跑到 Running 级并完成 DNR/tabs PoC；官方 Chrome 侧与第三方扩展的未完成状态不变。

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

## 8. 扩展验收驱动

### 8.1 AcceptanceHarness（静态实现，2026-12-08）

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

### 8.2 参考运行时真机验收：Seeded → Registered → Running（2026-12-09）

`tests/reference-acceptance/run_acceptance.py` 已重写为分级验收器，配套纯标准库 CDP 客户端 `tests/reference-acceptance/cdp.py`。等级是严格超集：请求 `running` 时，`seeded`/`registered` 的任何 required check 失败都会使运行以非零退出；空等级永不通过。除 Seeded 级的 bootstrap 日志外，所有观测经浏览器自己的 DevTools socket（`adb forward` → `/json/version` → CDP），启动前用 `/json/version` 的 `Android-Package` 校验目标包名，不匹配即拒绝连接。证据按 run 隔离在 `artifacts/reference-acceptance/runs/<run-id>/`，包含 `report.json`、逐次 registry 快照、bootstrap logcat、Chromium 日志尾部与完整 logcat 尾部。

**实测结果（run `20261209T165330Z-412ca5`，参考 APK sha256 `414e30f4…c3ad`；修复 §8.4 两项审查发现后于同一设备重跑）**：等级请求 `running`，达到 `running`，result `pass`，45/45 required checks 通过（另有 1 项 informational 检查）。关键观测：

- **Registered**：`chrome://extensions-internals/` 的真实 registry JSON 含夹具 id `dmlidcpfmjaibafcindhmpnhlfocofmc`，`location=COMMAND_LINE`、`ENABLED`、MV3、`storage` 权限、`/data/data/org.cem.reference/files/cem/extensions/hello`；Profile 为 `/data/data/org.cem.reference/app_chrome/Default`，owner uid 与 app uid 相同（`run-as stat -c %u`）。
- **Running**：夹具 content script 在页面 isolated world 执行，`stage=done` marker 携带 run id、扩展 id、storage 值、SW echo 与 nonce；两次不同 nonce 的导航分别通过；页面脚本与隔离世界直接探针都经 `chrome.runtime.sendMessage` 收到 `echo=sw-alive`；SW target 出现在浏览器 target 列表；`chrome.storage.local` 中 `cem_run_id` 与 `cem_sw_starts[run]` 往返一致；registry 中可见事件监听器。
- **重复/冷热启动**：第二次导航、热启动、冷重启（`am force-stop` 后重新启动）均通过；冷重启后 registry/storage/执行恢复。
- **负向测试**：`setEnabled(false)` 后页面无 marker，重新启用后恢复；卸载经 `developerPrivate.removeMultipleExtensions` 触发 Chromium 原生确认对话框，`uiautomator` 定位 `<pkg>:id/positive_button` 后点击确认；卸载后 registry 中夹具缺失且页面无 marker；随后冷启动重新播种并恢复运行。
- **夹具刷新如实记录**：参考 APK 构建早于 content.js 的 messaging 修复，APK 资产哈希 `513a00f4…` 与仓库 `21b8e450…` 不同。运行级通过 `run-as` 把仓库夹具复制到解压目录并读回校验，再经 `developerPrivate.reload` 生效；报告的 `fixture.hashes.remote_before` 与 `remote_after` 同时记录两个哈希。重建 APK 后该步骤自然变为 no-op。

**没有证明的事**：以上全部发生在参考 APK 中，该 APK 是完整 Chromium 应用，不是加载进官方 Chrome 的 `libcem_engine.so`。官方 Chrome 的扩展系统仍不存在，方案 B 的生产 IPC 与宿主嫁接层仍未实现。第三方扩展未验收。

### 8.3 运行时 PoC：DNR 与 chrome.tabs（2026-12-09）

`tests/reference-acceptance/run_engine_pocs.py` 在参考运行时上验证两个引擎能力，夹具位于 `tests/fixtures/extensions/dnr` 与 `tests/fixtures/extensions/tabs`。两个 PoC 共用同一轮运行（run `1e58ae8b`），摘要写入 `artifacts/reference-acceptance-pocs.json`。

- **DNR**：MV3 静态规则集（`declarativeNetRequest` + `host_permissions`），三条规则：priority-1 `block`、priority-2 `allow`、priority-3 `redirect`。对 loopback 页面实测：`blocked.txt` 请求以 `TypeError: Failed to fetch` 失败；`allowed.txt` 返回 200 且 body 为 `ALLOWED_BY_DNR`；`redirect-me.txt` 最终落到 `allowed.txt`。随后 `setEnabled(false)` 做对照——`blocked.txt` 请求成功，证明阻断来自扩展规则而非网络栈；再重新启用。
- **tabs**：fixture 在每个顶层监听器中把事件写入独立 `chrome.storage.local` 键（初版数组 read-modify-write 在四个并发事件下丢失 `created`；改为每事件独立键后修复）。经 CDP 创建、激活、导航、关闭标签页，SW 事件日志中出现 `created/activated/updated/removed`，且 `created` 与 `removed` 的 numeric tab id 相同（`780462811`）。
- **夹具切换方式**：参考构建每个进程只消费一个 `--load-extension`（同名 switch 后写覆盖，bootstrap 解压出的目录胜出），因此 PoC 临时把 DNR/tabs 文件覆盖到同一安装路径 `files/cem/extensions/hello`，扩展 id 不变；每阶段结束恢复 messaging 夹具并重新跑 `run_navigation` 确认 `stage=done`。**这不是产品设计**，只是单扩展构建下的 PoC 手法。
- **边界**：这是扩展运行时内的 DNR 与 tabs 引擎能力验证，不是官方 Chrome 上的 DNR（官方 Chrome 无扩展代理 seam），也不是生产 IPC 验证。

### 8.4 验收脚本的对抗性审查与修复（2026-12-09/10）

一份独立的多审查员工作流审阅了本轮代码与文档。逐条核实后的真实缺陷及修复如下（复审方还确认两条文档类发现已在工作树中消除）：

| 缺陷 | 为什么危险 | 修复 | 验证 |
|---|---|---|---|
| `negative.disabled_no_marker` / `negative.uninstalled_no_marker` 把 `stage=="" and isolated_context is None` 当作“扩展没运行”的证据；但页面从未加载（loopback 服务死了、`adb reverse` 丢了、渲染器显示错误页）时两者同样成立 | 正是负向测试要排除的假通过形态：报告 pass 却从未观测到测试页 | `run_navigation` 增加与扩展无关的正向加载信号（`document.readyState === 'complete'` 且页面脚本把 nonce 写入 `#status[data-page-nonce]`）；两项负向检查要求 `page_loaded and page_nonce == nonce` | 同一设备重跑 run `20261209T165330Z-412ca5`，两项检查在真实页面上仍通过（详情文本改为 “page itself loaded, nonce stamped”）；`tests/run_tests.py` 新增契约断言：`NavResult.page_loaded` 默认 False、两处检查必须引用它 |
| `read_command_line()` 逐行查找 `--load-extension=` 或 `--enable-features=`，先命中后者即返回，使函数注释里为换行页面准备的回退永不执行 | 本地化页面把命令行折行时，`registered.load_extension_switch` 会看不到实际存在的 switch，等级被误报为未达到 | 全页优先查找 `--load-extension=`；找不到才退回 `--enable-features=`，并记录页面未渲染的注记 | 离线回归：两行正文（`--enable-features` 在前、`--load-extension` 在后）返回含 `--load-extension=` 的行；无该 switch 时如实返回 `--enable-features=` 行且不伪造 |
| 未连设备时 `--summary-json` 会保留上一次运行的摘要文件 | 提交的摘要可能把旧运行读成新运行 | 环境失败路径写入 `result=environment` 的显式摘要，不再保留旧文件 | 代码路径审查；`main()` 的 `EnvError` 分支 |

审查同时确认：`docs/NATIVE_FEASIBILITY.md` 的 25 符号引擎身份与 README 证据文件名两处发现，在工作树中均已修正（驳斥方核实为 real=false，即当前文件不再存在该缺陷）。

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

### 9.3 真机（2026-12-08 已完成 1–2；2026-12-09 已完成 3–5）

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
   （`tests/reference-acceptance/run_acceptance.py`）。**同日随后扩展到
   Registered/Running 三级全通过，最终结果与证据见 §8.2；下面保留首次
   Seeded 运行的原始记录。**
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

   **当时的边界**：以上只证明 `--load-extension` 被追加到一个真实存在的浏览器
   窗口。**扩展是否进入 registry、内容脚本是否执行，当时未被声称**——那需要
   宿主侧信号，当时的 `run_acceptance.py` 不提供。该限制已在同日的分级重写中
   解除（§8.2），而不是被删掉。

   **本轮审计（5 个假设逐条对真实树核查，4 成立 1 破）**：
   - `--load-extension` 仍被 `extension_service.cc` 消费、品牌门对本构建不触发（成立）；
   - `android_assets` 的 destination 是相对 `assets/` 的 zip 路径，不能再带 `assets/` 前缀（成立）；
   - bootstrap 在 `attachBaseContext` 中 `initCommandLine` 之后追加，早于 native 库加载与 FeatureList 快照，时序足够（成立）；
   - `is_desktop_android_thorium=true` 下扩展系统确实被编译并创建，`ENABLE_EXTENSIONS=false` 不等于扩展系统关闭（成立）；
   - 夹具是合法 MV3，所用 API/权限在 desktop_android 上可用（成立）。
   - **破**：全新安装首次启动会进入 FRE，`AsyncInitializationActivity` 中止目标 Activity——进程与 bootstrap 行都在，但浏览器窗口从未出现，`--load-extension` 从未被读取。这正是"日志显示了却没测到任何东西"的假阳性。修复：flags 文件增加 `--disable-fre`（`checkIfFirstRunIsNecessary()` 的第一个判定），并把启动判据从"pid 存在"改为"`ChromeTabbedActivity` 已 resumed"；证据评估同时检查开关数与 `Extensions are disabled` 负信号。

**边界不变**：上述任何一步失败都按失败记录，不使用"代码已写好"代替设备实测。参考运行时验收已经在拿到页面执行、SW 消息与 storage 往返这三类宿主信号后声称 Running 级（§8.2）；这与引擎 C ABI 状态阶梯的 `extension_running` 是两套观测——后者仍未由 `libcem_engine.so` 导出面观测过，不得混用。

5. **已完成（2026-12-09）**：运行时 PoC 在同一台设备、同一参考 APK 上通过：
   DNR 静态规则 block/allow/redirect + 禁用对照；`chrome.tabs`
   created/activated/updated/removed 事件到达 MV3 service worker。
   逐项结果见 §8.3，摘要 `artifacts/reference-acceptance-pocs.json`。

---

## 10. Phase 5.0：原生扩展运行闭环与宿主嫁接（2026-12-09）

### 10.1 实际到达的等级（严格区分）

| 项 | 源码 | 实现 | 构建 | 加载 | 初始化 | 注册 | 运行 | 接入官方 Chrome | 第三方验收 |
|---|---|---|---|---|---|---|---|---|---|
| 参考运行时的上游扩展系统 | ✅ 上游 | ✅ 补丁栈 | ✅ APK `414e30f4…` | ✅ 真机 | ✅ | ✅ registry | ✅ Running（§8.2） | ❌ | ❌ |
| `libcem_engine.so` | ✅ | ✅ 27 导出 | ✅ Linux 主机 | ✅ 仅冒烟宿主 | ✅ 仅冒烟宿主 | ❌ | ❌ | ❌ | ❌ |
| 分级验收驱动 / CDP / PoC | ✅ | ✅ | 不适用 | ✅ 真机 | 不适用 | 不适用 | ✅（§8.3） | 不适用 | ❌ |
| 方案 B 生产 IPC | ✅ 设计 | ❌ | ❌ | ❌ | ❌ | ❌ | ❌ | ❌ | ❌ |
| 官方 Chrome 宿主嫁接层 | ✅ 设计 + 能力矩阵 | ❌ | ❌ | ❌ | ❌ | ❌ | ❌ | ❌ | ❌ |
| CWS 安装 / action popup / 菜单 / 通知 | ✅ 上游源码分析 | ❌ | ❌ | ❌ | ❌ | ❌ | ❌ | ❌ | ❌ |

### 10.2 任务 A–G 对照

| 任务 | 状态 | 说明 |
|---|---|---|
| A 验收驱动升级 | **在参考运行时完成** | Seeded/Registered/Running 分级、未达等级非零退出、超时诊断、原始日志、JSON 报告、APK SHA-256、按 run 隔离证据、负向测试、重复导航、冷/热启动、卸载/禁用。证据见 §8.2 |
| B 独立引擎宿主与数据隔离 | **部分** | 参考运行时的 Profile 在包私有目录、owner uid 与 app uid 一致；未读取/复制官方 Chrome 凭据。`libcem_engine.so` 可加载并初始化，但仅在冒烟宿主；官方 Chrome 内的引擎宿主生命周期未实现 |
| C 生产级 IPC | **未实现** | 没有 Mock 冒充最终验收；没有生产 IPC 服务端/客户端。验收驱动的 CDP 是观测通道，不构成 IPC |
| D 能力嫁接 | **D1 完成，D2 未实现** | 能力矩阵与 DNR/CDP Fetch seam 分析完成（`docs/ENGINE_CAPABILITY_MATRIX.md`）；未关闭 CFI/沙箱/站点隔离；未用 VPN/DNS 冒充 DNR。官方 Chrome 宿主执行层未实现 |
| E 原生扩展体验 | **未实现** | CWS 安装、popup、菜单、通知均未做；未伪造安装成功、未绕过授权、未跳过 CRX 检查。卸载确认走 Chromium 原生对话框（§8.2） |
| F 上游同步 | **本阶段未执行** | 本轮没有新的上游版本迁移；源码基线仍是 `dddaafb3…` |
| G 技术债清理 | **部分** | 验收脚本重写（旧脚本的假阴性/假阳性路径被替换）、夹具 messaging 竞态与 tabs 事件竞态修复、契约测试加入 `tests/run_tests.py`；引擎/宿主侧旧债未动 |

### 10.3 阻塞与下一步（Phase 5 历史记录）

> 以下为 Phase 5（2026-12-09）当时的阻塞与下一步；其中“官方 Chrome 没有扩展系统”仍是事实，但宿主嫁接、IPC、第三方扩展与 UI 已在 Phase 6–8 演进，当前状态见 §1、[兼容性矩阵](COMPATIBILITY.md)与 [Phase 8 架构](architecture/phase8-extension-runtime.md)。

1. **Linux 构建主机凭据缺失（硬约束）**：本轮无法重编参考 APK、引擎或上游补丁。参考 APK 内嵌夹具仍为旧 content.js（`513a00f4…`），验收通过 `run-as` 刷新并同时记录刷新前后哈希；重建 APK 后该步骤自然消失。
2. **官方 Chrome 没有扩展系统，也没有 C++ 导出**：这是已实测事实，不是待办。方案 B 的宿主嫁接必须新写，且只能用 CDP Fetch 等现存 seam；生产 IPC 同样是新实现。
3. 当时尚未进行第三方原包验收。2026-12-16 起已验证 Stylus 的安装、运行与弹窗交互，最新范围见 [兼容性矩阵](COMPATIBILITY.md)。
4. **下一步顺序**：恢复 Linux 构建主机后先重编参考 APK 消除夹具刷新差异，再实现引擎侧 IPC 服务端与主机侧 CDP Fetch 执行器；在官方 Chrome 上从“只读状态同步”开始，逐级验证，任何一级未达成即停在原级。

## 11. Phase 6.0：能力框架与生产 IPC（2026-12-10）

### 11.1 本轮实现

| 项 | 结果 | 证据 |
|---|---|---|
| 统一能力框架 | 已实现并入库 | `CapabilityRegistry/Resolver/Provider/Selector/Evidence/Requirement/Report`；`CapabilityIpcTest` 108 断言通过 |
| 宿主身份完整性 | 已实现；不完整身份拒绝建会话 | `HostIdentity`、`HostIdentityFactory`、`HostInterfaceManifest.identityComplete()` |
| 实际进程 ABI | 已实现 | `ProcessAbi` 使用 `Process.is64Bit()` + `SUPPORTED_64/32_BIT_ABIS`，不再取 `SUPPORTED_ABIS[0]` |
| 宿主对象逻辑 ID | 已实现 | `HostObjectRegistry`：generation/sequence、tab id 复用、incognito 隔离、导航/文档/frame、resync |
| 生产 IPC 协议 | 已实现并 JVM 验证 | `ipc/Wire/Json/IpcPeer/IpcFrameReader`；握手、鉴权、超时、CANCEL、背压、限速、订阅默认拒绝、resume |
| Binder 传输 | 已实现并构建 | `BinderIpcTransport`（3 transaction + DELIVER 回调，无 AIDL）、`EngineBinder`（每事务 UID 校验） |
| 引擎宿主 App | 已构建 | `org.cem.enginehost` 44.5 KiB；`EngineIpcService` + `EngineRequestHandler` + `AbsentEngineRuntime`；`EngineHostTest` 21 断言通过 |
| 宿主挂载流水线 | 已实现并构建 | `HostAttachment` 在 `cem-attach` 后台线程解析身份、注册 provider、写 `compatibility.json`、按 pin 连接引擎 |
| 模块 pin | 已实现 | `EngineHostConfig` 读 `assets/engine/host.properties`；构建参数 `--engine-host-pin`；无 pin 不 bind |
| 引擎宿主鉴权 | 已实现 | 服务无 manifest 权限（注入模块运行在 Chrome UID）；每事务 UID→包→证书 SHA-256 ACL；无 ACL 拒绝一切 |
| DEX 真实回归 | 已通过 | Chrome 158 拉包：`split_chrome.apk` 里 `isIncognito=133`、`isDestroyed=130`；`base.apk` 声明 `LJ/N;->ZJ(IJ)Z`；baksmali 交叉验证 `const/16 0x85/0x82` |
| 引擎身份去硬编码 | 已实现并测试 | `engine/gen_identity.py` 从 `//chrome/VERSION`、`//build/util/LASTCHANGE` 派生；`BUILD.gn` 无 159/commit 字面量 |
| 引擎状态阶梯修正 | 已实现（未重编） | `cem_profile_create` 要求 UI 线程并观察 profile 的 `ExtensionSystem/ExtensionRegistry`；`verify_engine_ladder.py` 已更新 |

### 11.2 真机状态（2026-12-10 18:33 / 18:38 冷启动采集）

- 设备：（序列号已脱敏）（Android 17/SDK 37），Chrome `158.0.8127.107`。
- 已安装：`org.cem.loader`（2.0.0-alpha1，带 pin）、`org.cem.enginehost`（ACL 允许
  `com.android.chrome`，证书 SHA-256 `f0fd6c5b…db83`）。
- LSPosed 2.2.2：System server connected；`org.cem.loader` 对
  `com.android.chrome` 的 scope 与启用状态已在配置库确认。
- **挂载流水线已在官方 Chrome 进程内真实执行**：logcat 出现
  `CEM starting host attachment` → `CEM attachment: resolving host artifact identity`
  → `CEM host interfaces: … build=12bc2fc5…`，随后写入
  `/data/user/0/com.android.chrome/files/cem/compatibility.json`。
- **完整宿主身份**（报告 `host.complete=true`）：`com.android.chrome`
  `158.0.8127.107 (812710704)`、实际进程 ABI arm64、signer SHA-256
  `f0fd6c5b…db83`、base APK 与 5 个 split 的 SHA-256、native build id
  `12bc2fc5eb8176410e9dff1799a0dc9304705c30`、provider schema 1、resolver 2，
  `missing=[]`、`errors=[]`。
- **Binder IPC 真实握手成功**：引擎宿主进程打印 `CEM engine host started;
  build=cem-enginehost-java-1` 与 `awaiting HELLO`；Chrome 侧打印
  `CEM engine session 0ef2b195-93d1-430c-8cf2-072c68e68878 gen=0 caps=14` 与
  `CEM engine attachment complete`。`compatibility.json` 的 `session` 为
  `{state=ACTIVE, generation=0, engine_build_id=cem-enginehost-java-1,
  protocol_version=1}`，`engine_build_id` 与 `protocol_version` 顶层字段一致。
- **能力状态如实**：`webcontents.is_incognito`/`is_destroyed` 由 jni-zero
  RESOLVED（switch 133/130，未接活体探针）；`host.browser_process`、
  `profile.regular`/`incognito` 由 dex-java RESOLVED；`tabs.model_*`、
  `extensions.menu`、`extensions.webui` UNSUPPORTED；`engine.health`、
  `engine.capabilities`、`engine.runtime_state` DEGRADED（引擎宿主未嵌入原生
  运行时，health `ok=false`、`runtime_state=UNAVAILABLE`）；全部
  `engine.extension.*`、`engine.event.dispatch`、`engine.dnr.evaluate`
  UNSUPPORTED。报告总体 `ok=false`，不冒充可运行。
- **本轮真机发现并修复的两个缺陷**：
  1. `EngineIpcService` 原先缺少 `org.cem.enginehost.IPC` 的 intent-filter，
     `bindService` 被系统解析为 `Intent … not found` 并返回 false。补上
     intent-filter 后握手成功；服务仍然不要求任何 manifest 权限，授权仍是
     每事务 UID→包→证书 SHA-256 ACL。
  2. 连接成功后的兼容报告曾把能力映射的 `toString()` 写进 `engine_build_id`，
     且 `session=null`。现在报告携带握手实际得到的 `HostSession`
     （peer session id/generation + pin 的 engine build id/protocol version）。
- 鉴权成功路径已由 Chrome UID 的真实事务验证；拒绝路径（未列出包、证书不
  匹配、格式错误 ACL、空 ACL）由 `EngineHostTest` 的 21 条 JVM 断言覆盖。

### 11.3 边界

- 引擎宿主**没有**嵌入 `libcem_engine.so`，也没有 JNI 桥；它只提供真实 IPC
  传输与运行时的诚实缺席报告（`UNAVAILABLE`、能力 UNSUPPORTED）。
- 官方 Chrome 仍无扩展系统；`HostAttachment` 的结果只能是宿主侧能力（进程、
  WebContents 状态、tab 模型）+ 引擎侧 UNSUPPORTED。
- 第三方扩展、DNR 生产闭环、CDP T1 provider、renderer 嫁接、UI/action/popup
  均未实现。

### 11.4 下一步

1. 在引擎宿主中嵌入真实 `EngineRuntime`（JNI 桥），更换 build id，重生成 pin；
   重跑本节的冷启动采集作为回归（期望 engine.health 从 DEGRADED 上升）。
2. 实现 CDP（T1）provider 与官方 Chrome 侧观测/执行 seam。
3. 第三方扩展与 DNR 验收。

---

## 12. Phase 7.0：官方 Chrome × 原生扩展引擎（2026-12-10/11，历史基线）

### 12.1 方案与边界

官方 Chrome 保持 APK、签名、包名与数据不变；独立 `org.cem.enginehost`
是一个完整的 Chromium 159（Thorium M159 最小扩展栈）APK，拥有自己的
Profile、BrowserContext、线程、扩展注册表与存储。LSPosed 模块在官方
Chrome 进程内通过版本化 framed IPC（`CEMI`，protocol 1，Binder 传输）
与引擎宿主通信；Chrome 进程内没有第二套 base/V8/Mojo。

引擎 APK 的集成只有四个带标记的补丁点（`tools/build/apply_enginehost_patch.py`，
`--check`/`--revert` 往返可验证）：

1. `SplitCompatApplication` 在 `initCommandLine` 之后追加
   `--enable-features=EnableExtensionsAndroid` 与 unpacked 扩展目录；
2. `AndroidManifest.xml` 仅对 `org.cem.enginehost` 声明 IPC service；
3. `chrome/android/BUILD.gn` 把宿主 Java 源编入 `chrome_java`、把
   `EngineHostBridge.java` 加入唯一的 jni_zero srcjar、打包调用方 ACL；
4. `chrome/browser/BUILD.gn` 链接原生桥 `cem_enginehost_native`。

另加一条 R8 keep 规则：`NativeEngineRuntime` 由 `Class.forName` 按二进制名
选择，`EngineHostBridge` 由 jni_zero 按二进制名注册，两者都不能被混淆。

### 12.2 M2 实现：真实 NativeEngineRuntime

- `NativeEngineRuntime` 调用
  `ChromeBrowserInitializer.handleSynchronousStartup()` 真正启动 Chromium
  浏览器进程，等待 `ProfileManager` 产生 regular Profile，再经 JNI 把
  `Profile*` 交给 `engine_host_bridge.cc`；C++ 侧读取真实
  `extensions::ExtensionSystem` / `ExtensionRegistry`。
- 状态阶梯 `HOST_STARTED → BROWSER_STARTING → PROFILE_READY →
  EXTENSIONS_READY`；只有 registry 真实应答后才置 READY。`engine.health`、
  `engine.capabilities`、`engine.runtime_state`、`engine.extension.list`、
  `engine.extension.get` 全部由真实引擎状态驱动；管理、storage、action、
  事件、DNR 在实现前保持 UNSUPPORTED（`NOT_AVAILABLE`）。
- 宿主通过 `--enable-features=EnableExtensionsAndroid` 打开扩展系统，
  `features_android_extension_enabled=true` 由原生侧读取确认。

本轮真机发现并修复的两个缺陷：

1. R8 把 `NativeEngineRuntime.create` 改名、并可能混淆 `EngineHostBridge`
   的 JNI 类名；pin 已包含真实 signer，问题只暴露在运行时
   （`NoSuchMethodException: wu9.create`）。keep 规则修复后
   `CEM engine runtime: org.cem.enginehost.NativeEngineRuntime` 正常。
2. 客户端在 HELLO_ACK 的 Binder 投递回调线程里同步发起 `engine.health`，
   与宿主仍在进行的同步 ACK 事务互相等待，6 s 后超时。修复：宿主先提交
   session 状态再发送 ACK；客户端把握手后的阻塞工作交给 `cem-attach`
   线程，投递回调立即返回。

### 12.3 真机结果（2026-12-10 17:39 UTC）

设备：Android 17/SDK 37（root + LSPosed），官方 Chrome 158.0.8127.107。

- 引擎宿主 APK：package `org.cem.enginehost`，versionName
  `159.0.8154.58`，356.0 MiB（373,278,556 B），sha256
  `76c589186387800d29b9eca946e94c4808d2d6b7aceeb49c6b3fb513f3061bdf`；
  engine build id `cem-enginehost-native-159`。
- 模块 APK 513.1 KiB，sha256
  `9b1c6de31a6c0a7a1c89e3a0028197dc928c7ca63ae1048106d39c93e31f99b3`。
- 冷启动 Chrome 后 4.24 s 完成会话。`CEMEngine` 日志：profile attached
  （`extension_system_initialized=true`、`extension_system_ready=true`、
  `features_android_extension_enabled=true`、`installed_count=1`、
  `enabled_count=1`），随后 `registry probe ok`。
- loader 能力表与 `compatibility.json` 中 5 个引擎能力均为 AVAILABLE；
  其余引擎能力（install/uninstall/enable/disable/reload/storage/action/
  event.dispatch/dnr.evaluate）为 UNSUPPORTED。
- 验收脚本 `tests/official-chrome-acceptance/run_m2_attachment.py`
  14/14 checks pass；摘要 `artifacts/official-chrome-m2.json`，原始
  logcat `artifacts/official-chrome-m2-logcat.txt`，报告
  `artifacts/official-chrome-m2-compatibility.json`。
- 报告总体 `ok=false` 来自 loader 侧两个 required 能力
  （`host.browser_process`、`webcontents.is_destroyed`）停在 RESOLVED，
  与引擎无关；它们是后续宿主侧探针里程碑。

### 12.4 M3 实现：真实扩展管理（2026-12-11 真机验收通过）

M3 把 `engine.extension.install/uninstall/enable/disable/reload` 接到
真实上游对象，没有任何 JS API 模拟器：

- **install**：`extensions::UnpackedInstaller::Create(profile)` +
  `Load(directory)`；manifest 解析、权限/预加载检查、
  `ExtensionRegistrar::OnExtensionInstalled` 全部由 Chromium 执行。完成
  回调把终态（带单调 `operation_id`、`state=done/failed`、
  id/name/version 或错误文本）写入有界的 `operation_results` 表，
  Java 侧按自己的 operation id 轮询直到终态，再从 registry 读回行。
  storage 走同一张表的不同 id，两条异步路径不会互相覆盖或串答，
  结果在被读取前也不会被后续请求覆盖。
- **uninstall**：`ExtensionRegistrar::UninstallExtension(id,
  UNINSTALL_REASON_USER_INITIATED, ...)`。
- **enable/disable**：`ExtensionRegistrar::EnableExtension` /
  `DisableExtension(id, {DISABLE_USER_ACTION})`，返回前用
  `registry->enabled_extensions().Contains(id)` 校验后置条件。
- **reload**：`ExtensionRegistrar::ReloadExtension(id)`（异步，回答
  `accepted`，调用方稍后重读 registry）。
- 能力表：扩展系统 READY 时五个管理方法为 AVAILABLE，detail 明确写
  “real UnpackedInstaller/ExtensionRegistrar on the engine profile”；
  storage/action/event/DNR 仍为 UNSUPPORTED。

**持久恢复**（本轮补齐的真实缺口）：unpacked 扩展不经 prefs 恢复，
引擎重启后 registry 为空。现在 install 成功时把源目录写入 profile 下的
`cem-ipc-unpacked.txt`；启动到 READY 后 `restoreUnpacked()` 逐个重新
`Load`，`status.unpacked_restores_in_progress` 暴露异步进度，Java 等到
计数归零才进入 `EXTENSIONS_READY`。uninstall 成功先删记录，再只删除
路径含 `/cem/extension-staging/` 的目录（前缀校验，避免误删）。

**安装输入通道**：`NativeEngineRuntime` 接受 `zip`（base64）或 `path`；
zip 解压限制为 128 条目、总解压 1 MiB、路径逃逸检查，解压到
`filesDir/cem/extension-staging/`（与启动扫描的 `filesDir/cem/extensions`
分离，避免 IPC 安装被 `--load-extension` 二次加载）。

**验收通道现状**：管理方法必须由真实 IPC 调用方发起。生产 ACL 只允许
官方 Chrome（signer `f0fd6c5b…db83`），因此本轮构建了自包含测试客户端
`dev.cem.ipcdriver`：两个 Activity 均不导出、夹具与序列编进 APK、无外部
输入，复用 loader 的真实 `IpcPeer`/`BinderIpcTransport`。把它加入引擎 ACL
属于**测试专用的权限授予**，需要用户明确授权：`cem_enginehost_acceptance=true`
构建会选用 `acl-acceptance.properties`（Chrome + 驱动），该开关和资产
已就绪但默认关闭，生产构建仍只允许 Chrome。验收脚本
`tests/official-chrome-acceptance/run_m3_management.py` 已按驱动报告断言
重写（install → 全进程重启 → list/disable/enable/reload/uninstall →
NOT_FOUND，并断言能力行与恢复日志）。

**本轮已验证**：

- enginehost 增量构建成功（`logs/build-enginehost-m3b.log`，exit 0）；
  APK 内可见 `restoreUnpacked`（dex）与 `cem-ipc-unpacked.txt`
  （`libchrome.so`），签名 SHA-256 `1d7935d6…cb6e` 与 pin 一致。
- 回退后重建的 loader APK 不含命令桥字符串（`CEM local engine
  command` 0 处），已覆盖安装到设备并 force-stop Chrome。
- `python3 tests/run_tests.py`：0 failure，4 skipped（缺可选分析输入）。

**真机验收（2026-12-11，授权仅限本次本地验收）**：
`run_m3_management.py` 12/12 通过（`artifacts/official-chrome-m3.json`、
`-compatibility.json`、`-logcat.txt`）：真实 `UnpackedInstaller` 接受夹具
（id `bkenlinhgpcmbdpjpcnnkinfjfojfpkj`），registry 行
`location=unpacked/enabled=true`；`disable → enable → reload → uninstall`
的 enabled 后置条件为 `[False, True, True, None]`；全进程重启后按
`cem-ipc-unpacked.txt` 恢复同一 id；loader 能力日志把五个管理方法标为
AVAILABLE。验收使用 `cem_enginehost_acceptance=true` 测试 ACL（Chrome +
`dev.cem.ipcdriver`），驱动不出现在生产构建中。

随后立即恢复生产 ACL、重建并重装引擎宿主：
`artifacts/official-chrome-acl-production.json` 4/4 通过——打包 ACL 仅列
官方 Chrome，测试驱动在 callback registration 被拒，宿主记录
`denied uid 10216: ... not in the engine host ACL`。测试 ACL 资产与
`--acceptance` 开关不进发行产物（`.gitignore` 明确排除该资产）。

### 12.5 M4：storage / action / event / DNR 引擎侧真机验收

- **storage**（`run_m4_storage.py`，`artifacts/official-chrome-m4.json`）：
  `get → set → get → keys → remove → get` 六步全部成功，写前为空、
  写入 `{marker, n}` 读回一致、删除后为空；worker 与 LevelDB 路径由真实
  `StorageFrontend` 驱动。
- **action/event/DNR**（`run_m4_capabilities.py`，
  `artifacts/official-chrome-m4-capabilities.json`）：
  `engine.extension.action` 返回真实 `ExtensionAction`（title/visible）；
  `action.onClicked` 与 `tabs.onActivated` 经 `EventRouter` 派发到真实
  SW（worker 记录 `cem_action_clicks=1`、`cem_event_tab_id=424242`）；
  `engine.dnr.evaluate` 由上游 `CompositeMatcher` 对 block / 高优先级
  allow / redirect / no-match 四类请求给出真实动作（含
  `index_priority`、`rule_id`、`redirect_url`）。

### 12.6 M5：宿主能力从 RESOLVED 到 AVAILABLE

`run_m5_host_capabilities.py` 14/14 通过
（`artifacts/official-chrome-m5-host-capabilities.json`）：

- 六项能力 `host.browser_process`、`webcontents.is_destroyed`、
  `webcontents.is_incognito`、`tabs.model_list`、`tabs.model_active`、
  `profile.regular` 全部 AVAILABLE，`requirements-satisfied`、
  `report ok=True`。
- `BrowserStartupController` 经结构化工厂扫描找到真实实例；启动状态
  访问器被 R8 改名后，按“唯一无参 boolean（排除
  `shouldStartGpuProcessOnBrowserStartup`）”的签名形状解析为 `f()`。
- `profile.regular` 之前一直 “not visible” 的真实原因是
  `Class.forName` 收到了 JNI 描述符（`Lorg/...;`），改为二进制名后生效。
- 不存在时输出一次结构化诊断（含方法形状转储），不反复刷日志。

### 12.7 M6：官方 Chrome 标签事件进入真实 MV3 SW

`run_m6_tabs.py` 11/11 通过（`artifacts/official-chrome-m6-tabs.json`）：

- 挂接 `TabImpl` 构造器与 JNI getter；挂接时对既有标签做一次 resync，
  以 `tabs.onCreated`（`(resync)`）送入 SW：本轮恢复 63 个标签、挂接后
  32 次 created 派发。
- 真实打开、激活、导航、关闭：created 携带 `m6/open.html`，
  activated 送达，updated 的 `changeUrl` 为 `m6/nav.html`，removed 为
  存活标签 ids。无痕 withheld 分支需要人工在 UI 打开无痕标签，本轮自动化
  以 SKIP 记录；此前人工验证中无痕标签 host 73 未被派发、0 泄漏。
- resync 不重复（ids 无重复）；同进程内 host id ↔ logical id 唯一，
  host id 被 Chrome 复用（先 removed 再 created）时生成新的
  logical id/generation，不算 renumbering。
- 关闭单个标签不能使用 `KEYCODE_BACK`（在 Chrome 上会直接退出并销毁
  全部标签）；验收改用标签页切换器卡片的 `action_button`
  （content-desc `关闭"<title>"标签页`）。

### 12.8 M7：生产 CDP Provider

`run_m7_cdp.py` 5/5 通过（`artifacts/official-chrome-m7-cdp.json`）：
进程内经 abstract socket `chrome_devtools_remote` 连接，`HTTP
/json/version` 取得 `webSocketDebuggerUrl`（实测路径
`/devtools/browser`），完成 RFC6455 握手；`Browser.getVersion`、
`Target.getTargets` 真实应答，`cdp.browser` / `cdp.target` AVAILABLE。

### 12.9 M8：官方 Chrome 经原生 DNR 引擎真实 block/allow/redirect

`run_m8_dnr.py` 12/12 通过（`artifacts/official-chrome-m8-dnr.json`）：

- 引擎加载 `dnr-fetch` 的静态规则集（id
  `cchinagccheacnebkpnajdbcjecddcho`），loader 的 `DnrFetchExecutor`
  通过 CDP `Target.setDiscoverTargets` + `Target.attachToTarget(flatten)`
  + `Fetch.enable(urlPattern=http://127.0.0.1:*/*)` 附加页面 target。
- 每个暂停请求交给 `engine.dnr.evaluate`（上游 `CompositeMatcher`），
  再以 `Fetch.failRequest(BlockedByClient)` / `continueRequest` /
  `continueRequest(url=redirect)` 施加：block rule=1（页面不渲染，
  `ERR_BLOCKED_BY_CLIENT`）、priority-2 allow rule=3、redirect rule=4
  （落到 target.html，源文档不渲染）、未匹配 URL 正常放行。
- 两个真实缺陷在本轮修复：Android Chrome 的常规标签也带非空
  `browserContextId`，不能用“非空即无痕”过滤，改用
  `Target.getBrowserContexts` 返回的显式上下文集合判定；没有
  `declarativeNetRequest` 的扩展会回答 `NO_RULESETS`，决策循环必须跳过
  该扩展继续询问其他扩展，而不是把整次求值当失败。

### 12.10 M9：官方 Chrome 页面 ↔ 引擎 MV3 SW 双向闭环

`run_m9_page_bridge.py` 9/9 通过（`artifacts/official-chrome-m9-page-bridge.json`）：

- loader 经真实 `JavascriptInjectorImpl` + `OriginMatcher`，只对持有
  host permission 的 origin 注入 `cemHost`（Java `@JavascriptInterface`）；
  未授权 origin（8138）不注入、无 SW 记录。
- 页面 `send` → `engine.runtime.message` → 引擎
  `MessageService::OpenChannelToExtension`（native app endpoint）→ SW
  `runtime.onMessageExternal` → `sendResponse`；页面经 `poll` 取得答案。
  实测端到端 13–116 ms，答案 nonce 与页面生成的一致。
- SW 自己的 storage 记录 `cem_m9_message_*` 证明真实身份：
  `extension=emijdpcibgpbhehbekcjkcemalikamom`、
  `baseUrl=chrome-extension://.../`、`hasTab=false`（无 tab 的 native app
  发送者，排除 content script 冒充）。
- 根因修复（双向同步 Binder 死锁）：两个进程都在**持有自己 IPC 锁**时
  发起对另一进程的同步 Binder 事务；一方的投递回调需要同一把锁，于是
  形成环，`engine.runtime.message` 永远发不出去。修复在 `IpcPeer`：
  出站帧只入队，由每连接唯一的 writer 线程在**不持锁**的情况下执行
  `transport.send`；顺序即入队顺序，队列有上限，close 最多等待 500 ms
  刷出解释性帧后停止。JVM 测试同步更新（显式 `flushOutbound`）。

### 12.11 限制清单（Phase 7 当时实测）

> 本节记录 Phase 7 完整 EngineHost 基线的限制。Phase 8.2–8.6 已取代其中的扩展菜单、popup、`chrome://extensions` 管理页与本地 CRX3 安装/更新路径；标签事件 `windowId`/`isWindowClosing`、页面注入时序、DNR 范围/首个动作和无痕 withheld 等限制在当前实现中仍存在，更新后的清单见 [兼容性矩阵](COMPATIBILITY.md)。

- `windowId` 恒为 `-1`（Android 无多窗口语义），`isWindowClosing`
  恒为 `false`。
- 页面桥只在新文档/下一次注入轮询时出现；已打开页面需要 reload 才能
  获得 `cemHost`。
- resync 的 tab 行不会穿透宿主 `tabs` API 的全部字段（例如
  `pendingUrl`、`groupId`）；事件路径与真实 URL/title/active 已验证。
- DNR 执行范围目前限定 loopback URL（`Fetch` pattern），规则决策仍是
  引擎真实结果；多扩展同时有匹配规则时取首个匹配动作（单规则集场景
  精确，多规则集是已记录的限制）。
- 无痕 withheld 分支需要人工在 Chrome UI 打开无痕标签，自动化脚本以
  SKIP 记录，不得当作通过。
- 冷启动期引擎 UI 线程繁忙：`engine.extension.list` 可能超过 5 s；
  页面桥使用 10 s 超时 + 3 s 失败退避。
- 仓库中的验收脚本会留下大量标签（resync 数量随运行增长），这是测试
  噪声，不是产品行为。

### 12.12 边界与下一步（Phase 7 当时记录）

> 以下为 Phase 7 当时的边界与计划；Phase 8 已接入扩展菜单/popup/管理页并部分验收 Stylus 与 Dark Reader，仍保留商店安装、自动更新、更多扩展和完整站点/子框架/MAIN world 等未覆盖面。当前状态以 [兼容性矩阵](COMPATIBILITY.md)、[已知限制](../README.md#guide-5) 与 [Phase 8 架构](architecture/phase8-extension-runtime.md) 为准。

- M1–M9 已闭环；官方 Chrome 仍无扩展菜单 / popup / chrome://extensions
  UI，`extensions.menu` 如实 UNSUPPORTED。
- 第三方扩展（uBlock Origin Lite / AdGuard / 等）尚未验收；当前证据
  只覆盖内置夹具与机制级 PoC。
- 后续 M10–M12：Chrome 内扩展菜单与 popup 嫁接、第三方扩展验收、
  跨版本适配（159/162 及 ChromePublic/Titanium 变体）。
