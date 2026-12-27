# 扩展兼容性矩阵

## 两组真机记录的制品对照

两组记录均来自 Android 17 arm64 和 Chrome 159.0.8154.107，使用开发证书。下面仅显示 SHA-256 的前 12 位用于查找记录，核验安装包时请使用原始 JSON 中的完整摘要。

| 证据 | Loader | Runtime | 主要覆盖 |
|---|---|---|---|
| [四款原包同配置](../artifacts/official-chrome-phase9-four-originals-reuse.json) | `592ade50f47b` | `8efbab8a4afb` | 原版编辑器、部分 GM 操作、指定 HTTPS 请求过滤和页面样式 |
| [Phase 9.7 宿主恢复](../artifacts/official-chrome-phase97-host.json) | `6e2908d17b3a` | `8efbab8a4afb` | 同版重连、可见管理页、原包共存及签名测试扩展。未重跑上一组的完整 GM 和过滤用例 |

### Phase 9.7 宿主复用与升级

[合并 #14 后的验证](../artifacts/official-chrome-phase97-host.json)使用非调试 Runtime 和 release Loader。下面各行只覆盖列明的场景。

| 项目 | 证据层级 | 结果 |
|---|---|---|
| 宿主直接渲染原包 Popup | 真机未通过 | Violentmonkey 与 uBlock Origin Lite 的地址在默认上下文均为不透明来源，导航中止。保留 Runtime 路径，两个原版 Popup 各有 9 和 6 个可点击节点 |
| 四原包共存 | 真机限定场景通过 | Chrome 菜单安装前两包，与 Stylus、Dark Reader 共存。两次 IANA HTTPS 文档均有 7px 字距及动态深色主题。本轮未复测原版 GM 操作和公网过滤全流程 |
| 原生 document_start | 真机签名夹具未通过 | 两轮各 5 个非等待样本均为网页先执行。两次仅延后内联的对照提前。6 次断连后的新文档也未提前 |
| 嵌套 OOPIF、消息、动态注册 | 真机签名夹具通过 | 最多 8 帧，子树重载保留兄弟帧，SPA、更新、冷启动、注销与再次冷启动均完成 |
| 动态执行和 CSS | 真机签名夹具通过 | 两个文档核对 MAIN 无特权、隔离世界、单目标返回、重复插入与撤销。刷新后拒绝旧文档 |
| BFCache、Renderer | 真机签名夹具通过 | 返回时 persisted 为真，原文档只启动一次。两轮受控渲染进程退出后重建并各执行一次 |
| Runtime 重连 | 同版真机通过 | 单次及连续 5 次断连均取得新会话，每次复核宿主、旧文档拒收和双向 Port |
| 管理页和工具栏 | 真机一次不完整，一次通过 | 两次均恢复新管理页面并联动固定开关与真实按钮。首次停用后定位开关失败，复测完成启用和冷恢复 |
| Chrome 版本变化 | 静态差异，未做原位升级 | 三版 WebContents 只读探针均唯一。157 缺少具名帧方法，不能确认脚本绑定。158 仅静态匹配，159 通过真机核对 |

#### 先前生产双包基线

[生产双包对照](../artifacts/official-chrome-phase9-runtime-reuse.json)覆盖 Android 17 arm64、Chrome 159.0.8154.107，两个软件包使用开发证书，均不可调试。

| 项目 | 结论 | 范围 |
|---|---|---|
| 由 Chrome 自己渲染扩展 Popup | 仍缺少宿主连接 | 原包 Violentmonkey 2.50.0 和 uBlock Origin Lite 2026.1218.1630 的地址均未提交，未验证宿主内 API、输入和消息 |
| Runtime 弹窗在 Chrome 内呈现 | 原包部分功能真机通过 | 同两款的独立渲染器、ProcessMap、扩展来源、可操作无障碍节点和关闭后继续浏览 |
| 四包共存 | 有界复测通过 | 增装以上两个签名包，冷启动后两次公网 TLS 页面保留 Stylus 2.4.18 字距与 Dark Reader 4.9.135 配色 |
| 升级后接口发现 | 同版本重启真机通过，跨版本未验收 | 3 个新会话匹配完整安装集，构建身份变化和旧会话拒绝有 JVM 测试 |
| 动态注入与生命周期 | 签名夹具复测通过 | 两次执行与 CSS 撤销、跨进程和同进程树、主文档 BFCache 和两轮进程替换。14 份文档均未取得原生 document_start 时序 |

[四款原包同配置复测](../artifacts/official-chrome-phase9-four-originals-reuse.json)使用原版管理页和编辑器。测试使用者输入了两份脚本，扩展包保持原样。

| 原包 | 已观察到 | 限制 |
|---|---|---|
| Violentmonkey | 在原版编辑器新建并保存脚本。两组 GM_getValue 和 GM_setValue 在刷新和双进程重启后连续递增，六次 GM_xmlhttpRequest 的正文与 Chrome 直访相同。SPA 不重跑，排除页未见标记 | 观察到的用户脚本均晚于 load，未验证全套 run-at、编辑删除及所有站点权限组合 |
| uBlock Origin Lite | 真实公网 HTTPS Fetch 在启用、停用、重新启用后依次取消、加载 10,474 字节、取消。控制资源三次均为 TLS 200 | 只计明确的客户端取消。analytics.js 普通网络错误不计入，未覆盖所有资源、规则与仲裁 |
| Stylus 和 Dark Reader | 弹窗操作前后两个新 TLS 页面均为 7px 字距和动态暗色主题。单独三次新会话复测均验证两个隔离环境 | 冷启动首个文档曾三次未形成动态主题，仍有间歇风险 |

### Phase 9 执行与恢复

[Chrome 159 真机记录与失败对照](../artifacts/official-chrome-phase9-execution-lifecycle.json)使用生产双包和三个独立签名夹具。下表只说明夹具实际覆盖的范围。

| 能力 | 已观测结果 | 边界 |
|---|---|---|
| scripting.executeScript | 初载和同址刷新通过。参数、两文件顺序、Promise 回传、消息往返、MAIN 无特权和 ISOLATED 独立状态符合预期 | 单一已验证主文档，显式站点权限。拒绝旧文档、未知框架及冲突目标。未验收广播、手势转发或 MV2 |
| scripting.insertCSS / removeCSS | 内联样式重复插入，逐次撤销后文件样式仍在，撤销文件后两项计算值均恢复。无额外 style 节点 | 仅 AUTHOR。Blink 检查器样式表与扩展 InjectSheet 的层叠位置不同，未覆盖恢复后的旧样式表 |
| BFCache 主文档 | pageshow.persisted 为真，Page、loader、documentId 和渲染宿主编号保持。原隔离上下文可再次消息往返与动态执行，无重复启动 | 同一会话与同一启用实例。未覆盖子帧、USER_SCRIPT 或旧 Port 复用 |
| Renderer 重建 | 同一标签连续两次真实退出，Android 进程消失、V8 实例与文档变更、脚本各执行一次。原宿主进程未退出 | 专用隔离测试源。RenderProcessHost 编号可重用 |
| 原生 document_start | 未通过。13 个非人为延迟首段脚本的文档均晚于网页，分段等待对照通过 | MAIN、ISOLATED、动态注册和嵌套 OOPIF 的成功不改变这一结论 |

**工具栏**　在[双原包真机复测](../artifacts/official-chrome-phase9-toolbar-pins.json)中，Dark Reader 详情页的“在工具栏上显示”与扩展菜单固定操作双向联动。取消后只剩 Stylus，重新固定后恢复原顺序。停用时保留偏好并隐藏按钮。该结果覆盖有两个可用位置的实测窗口。空间不足时，溢出的固定项仍可从菜单打开。

[最终双包回归](../artifacts/official-chrome-phase9-production-regression.json)另有两组独立结果。两个签名夹具的 block 与 allow 发生冲突时，两个方向都观察到 block 生效。未验证 redirect 或 modifyHeaders。真实商店分类页返回 TLS 1.3、200，页面看不到安装与完成接口。商店一键安装及自动更新未接入，继续使用本地签名 CRX3 经用户确认安装和更新。

### Phase 9 子帧增量

| 实测项目 | 结果与范围 |
|---|---|
| all_frames、同进程及跨进程嵌套 | [签名夹具通过](../artifacts/official-chrome-phase9-frame-ports.json)。每类均验证五帧树和一次子树重载。主帧专用脚本未进入子帧 |
| 定向消息及 Port | 校验 frameId、documentId、发送者、同 URL 兄弟隔离、错配拒收及旧端口断开。未覆盖广播和跨扩展消息 |
| 原生 document_start | 未通过。两类树各 7 个独立文档，均晚于首段内联脚本 |
| 不透明来源与子树恢复 | 未验收来源回退与 BFCache 子帧通道。主文档恢复见上表 |

本文只记录**实际发生并被验证**的兼容性事实。安装成功不等于兼容；进入 registry 不等于可运行；夹具通过不等于第三方扩展可用。

**当前基线（2026-12-19 真机复验）** 使用官方 Chrome `159.0.8154.107`（Android 17 / SDK 37 / arm64-v8a）、release Loader 和生产扩展运行时 `org.chromorph.extension_runtime`。源码锁定 Chromium `159.0.8154.58`。Stylus、Dark Reader、Violentmonkey 和 uBlock Origin Lite 的原包均已验证部分功能，范围如下。下文 Phase 8.4 之前及 §4–§5 的 M158/EngineHost/参考运行时内容保留为当时的历史基线，不表示当前生产栈的形态。安装与运行时配对见[安装指南](INSTALLATION.md)。

`v0.9.0-alpha.1` 的本机构建资源测量与断网沙箱验证不覆盖设备行为，未新增正式签名双包的真机兼容性结论。

## 第三方原包实测

### Phase 9 本轮四原包回归

| 受测能力 | 真机结果 | 边界 |
| --- | --- | --- |
| Violentmonkey 2.50.0 的 document-start | 三次各执行一次，均晚于 load | 不支持可靠抢先 |
| GM_setValue、GM_getValue、GM_xmlhttpRequest | 两轮共 6 次，计数从 0 到 6，HTTPS 响应与独立读取摘要相符 | 开启真实用户脚本授权，隔离配置内测试 |
| uBlock Origin Lite 2026.1218.1630 | 目标 GET Fetch 启用时取消，停用时 TLS 1.3 返回 200，重新启用后再次取消 | 仅已验证主文档，普通网络错误不算拦截 |
| Stylus 2.4.18、Dark Reader 4.9.135 | 7px 字距与深色主题在两次公网 HTTPS 文档生效 | 两款原包弹窗操作前后观察，未重测样式编辑器全流程 |

参见[四款共存、弹窗与样式](../artifacts/official-chrome-phase9-joint-history.json)、[用户脚本与网络开关](../artifacts/official-chrome-phase9-originals-parser.json)、[调整传输后的复验](../artifacts/official-chrome-phase9-dispatch.json)。每份记录单独绑定实际双包及源代码。开关对照与样式外观来自调整传输前的双包。

### Violentmonkey 2.50.0 默认注入模式

[原包 GM 实测](../artifacts/official-chrome-phase9-gm.json)使用独立测试配置。完成生产菜单安装、用户授权、弹窗进入原版编辑器、新建和编辑。受控主文档在冷启动、刷新、双进程重启后分别读回 GM 计数 3、4、5 并递增。普通页面的跨源读取均失败，`GM_xmlhttpRequest` 读到的 example.com 正文与 Chrome 同址 TLS 1.3 直访的 577 字节正文逐次相同。SPA 导航未重复执行，带显式端口的排除页在 3 秒内未出现标记。两端口明文回环请求失败。尚未通过强制 content 注入、子框架和精确 run-at 验收。

### uBlock Origin Lite 2026.1218.1630

[公网 GET XHR 与规则生命周期](../artifacts/official-chrome-phase9-public-rules.json)覆盖 7 轮 35 个实际请求。带唯一查询参数的 Cloudflare beacon 在未安装和停用时返回 TLS 1.3、HTTP 200，安装冷启动与重新启用后分别被 Chrome 在响应前取消。四轮同页对照均成功。测试按每轮请求的主框架、loader、网络 ID、类型和终态判定。未识别具体命中规则 ID。

同场的独立签名夹具测试了静态 block、优先级更高的动态 allow、动态 XHR 阻止和会话 Fetch 阻止。双进程冷启动后动态规则保留，会话请求恢复 200。通过夹具自己的弹窗移除动态规则后，XHR 恢复 200 且 allow 让位于原静态 block。以上限定于接入后的普通 HTTPS 主文档发起的 GET，不涵盖导航、页面首批资源、子帧、请求头改写或重定向。

[冷启动及开关对照](../artifacts/official-chrome-phase9-https-fetch.json)使用生产菜单安装的原包。普通 HTTPS 主文档完成身份验证后，用户点击按钮发起跨站 GET Fetch，读取资源但不执行返回内容。未安装与停用时 Cloudflare 的 beacon 资源均返回 TLS 1.3、200 和 10,474 字节。启用与再次启用时，Chrome 均记录 `net::ERR_BLOCKED_BY_CLIENT.Inspector` 且没有响应。四轮同源对照均为 200。另一分析资源在未安装时也报错，未计入拦截。该次 Fetch 验收只确认这条请求的启停效果，未确认具体命中规则、页面首批资源、标签并发、主框架导航、响应头修改或全部规则集。

### Phase 9 四款同启用

[最终双包复测](../artifacts/official-chrome-phase9-four-recheck.json)在语言偏好与大包上传修复后复现以下结果。两次独立复测都从同一份编辑前快照开始，GM 计数起点相同。试验没有验证跨快照累加。

[四款原包复测](../artifacts/official-chrome-phase9-four-originals.json)在同一份独立配置中保持四款启用，在相应页面依次操作。uBlock Origin Lite 取消 Cloudflare 资源，普通对照加载成功。Violentmonkey 完成三轮 GM 读写与 HTTPS 校验。IANA 初次加载及两次刷新都出现四个独立扩展身份，主世界未观察到扩展 ID。Stylus 原版编辑器保存 7px 字距，开关实时生效。Dark Reader 实时关闭和开启，分别刷新后状态保持，字距均为 7px。此前的[签名安装与编辑器](../artifacts/official-chrome-phase9-production.json)、[原版弹窗入口](../artifacts/official-chrome-phase9-tabs.json)及[四款冷启动共存](../artifacts/official-chrome-phase9-frames.json)分属不同双包。

### 独立原包交叉验证

[三份原包来源与签名核验](../artifacts/phase9-cross-check-inputs.json)和[首次失败](../artifacts/official-chrome-phase9-cross-check-initial.json)分别记录离线结论与安装后的表现。Tampermonkey 5.5.1 曾在后台启动时触发未注册的语言偏好。补齐 Chromium 语言偏好和 GRIT 资源后，[冷启动与弹窗](../artifacts/official-chrome-phase9-language.json)通过。最近一次[独立复验](../artifacts/official-chrome-phase9-extension-identity.json)原版弹窗有 84 个无障碍节点和 14 个可点击节点。用户脚本授权仍保持默认关闭，未验证编辑、执行和 GM。

Bitwarden 2026.11.2 在[生产菜单首次安装](../artifacts/official-chrome-phase9-large-crx.json)时通过权限确认，重启后仍启用。首次弹窗没有可操作控件。接入上游同步视图绑定后，[后台脚本仍然注册失败](../artifacts/official-chrome-phase9-renderer-views.json)。使用编译进 Runtime 的 Chromium 身份生成器后，原安装的独立副本冷启动时得到 [16 个无障碍节点、3 个可点击控件](../artifacts/official-chrome-phase9-extension-identity.json)。仍观察到缺少消息接收端及 API 访问被拒绝。未录入账号或凭证，未测试登录、保险库、自动填充。

AdGuard 5.6.3.15 的 32,632,479 字节原包最初触发 IPC 分块限流。调整发送节奏后，[上传、原生权限确认和冷启动](../artifacts/official-chrome-phase9-language-regression.json)通过。该配置中没有 uBlock Origin Lite。相同的 Cloudflare GET Fetch 仍返回 200。签名包里含该域名的静态阻止规则属于默认关闭的 ruleset_3，尚无实际生效规则的命中证据。

### 签名夹具的限定结果

[生产双包回归](../artifacts/official-chrome-phase9-network.json)覆盖同扩展双向端口、普通同进程子树查询、动态内容脚本恢复以及单扩展回环 HTTP 过滤。网络试验分别核对页面结果与服务器计数。该结果不适用于公网或任一第三方过滤扩展。

### Phase 9.1 根元素与首段脚本

[已绑定版本的时序试验](../artifacts/official-chrome-phase9-element.json)在流式页面验证了等待根元素的行为。仅服务器主动延后首段脚本的对照组观察到扩展先执行。未延后的 12 个文档里先执行的次数为 0。依赖早于网页首段脚本的扩展尚无可靠保证。

### Phase 9.2 框架查询

[签名夹具实测](../artifacts/official-chrome-phase9-oopif.json)覆盖有已验证内容会话的普通标签。webNavigation.getAllFrames 返回主帧、本地 about:blank、两个跨进程子帧和各自的 srcdoc。getFrame 校验父子身份、文档筛选和单个子帧刷新。首次重新赋值 src 的失败已在同夹具[复测通过](../artifacts/official-chrome-phase9-joint-history.json)。新增的两层跨站 8 帧树也通过。未验证子帧注入、来源回退、消息投递或第三方扩展的多框架功能。

### Phase 9.1 首轮

[开发签名生产双包与宿主实测](../artifacts/official-chrome-phase9-scripts.json)使用相同制品，两个新原包分别在独立测试配置中安装。Violentmonkey 经签名确认后持久启用，安装后及冷启动后两次弹窗均超时。发现缺少三项 API，尚不能确定与超时的关系。uBlock Origin Lite 冷启动后原版弹窗显示过滤模式和控制台入口，未验证规则加载或实际拦截。保留配置中的 Stylus 与 Dark Reader 在两个 IANA TLS 1.3 文档同时呈现 7px 字距与动态暗色样式。未做四扩展并发验收。

### Phase 8.6 升级前后核对

**[保留数据升级实测](../artifacts/official-chrome-phase86-in-place-upgrade.json)**　在 Android 17 的官方 Chrome `159.0.8154.107` 上，Loader 和 Runtime 各自沿用原开发证书。首次从 versionCode 1 升至 `4718593` 时，原生库加载恢复，但 Runtime 在恢复扩展时因内核版本解析失败而退出。修复后两包重新配对，同版本再次覆盖。最终结果只对应记录中的两个 SHA-256，不能仅凭 `0.9.0-alpha.1` 认定为同一构建。

| 复验项目 | 修复后真机读数 |
|---|---|
| Chrome 和运行时均停止后重新启动 | 两次新会话各恢复 2/2。宿主必需能力全部满足，18 项引擎能力可用 |
| 扩展数据 | 10 项配置匹配。注册时间、更新时间、manifest、来源与权限保留策略均未变 |
| 工具栏与管理页 | 两款扩展各有一个按钮，弹窗可打开。管理页核对两项名称、版本和 ID |
| Stylus 2.4.18 | 原版编辑器保留样式名、网址前缀与规则，保存按钮禁用。两次加载均测得 7px |
| Dark Reader 4.9.135 | 两次加载均观察到动态深色主题及 10 个样式节点 |
| 文档隔离 | 两次不走缓存的 IANA 主文档请求均为 TLS 1.3、HTTP 200。两个独立执行环境归属正确，主环境没有扩展 ID |

升级后没有切换扩展、修改样式或重新安装原包。编辑器和管理页首次读取无障碍树时仅见容器，Chrome 回到前台后读到内容。独立开关测试见下方升级前记录。

[2026-12-19 真机记录](../artifacts/official-chrome-phase86-upgrade-baseline.json)绑定已装双 APK 和两份签名 CRX3。保留的样本按 Stylus、Dark Reader 顺序固定，两者均已启用。升级前分别比对新旧 Loader、Runtime 的包名、签名证书和版本码，并校验新双包配对。现有证书与正式发行证书不同。签名不匹配时停止覆盖安装，保留现场，勿卸载、清数据或重跑安装脚本。

在升级前和升级后冷启动完成时各运行一次下列检查。需要对测试机的 ADB 和 root 读取权限，结束时锁屏。脚本只比对运行时 Preferences 中的注册 ID 集合、固定顺序、版本、停用原因和两类权限摘要。退出码 0 表示十项匹配，1 表示差异，2 表示检查未完成。该检查不读取样式库内容，也不验证进程行为。

```sh
python -X utf8 tests/official-chrome-acceptance/check_phase86_profile.py
```

还需在官方 Chrome 实测以下各项。每次记录当次双 APK 摘要，升级后的结果单独保存。

| 检查 | 2026-12-19 升级前读数 |
|---|---|
| 停止并重启两个进程 | 新会话恢复 2/2，工具栏各有一个按钮，管理页名称、版本和 ID 均吻合 |
| [IANA 示例页](https://www.iana.org/help/example-domains) | TLS 1.3、HTTP 200。主文档中两个隔离环境的 ID 分别匹配原包，主环境没有暴露扩展 ID |
| Stylus 原版编辑器 | 已启用的 `ChromorphIANA8.6`，匹配类型为网址前缀 `https://www.iana.org/help/example-domains`，规则为 `h1{letter-spacing:7px!important}` |
| 切换样式 | 标题字间距从 7px 变为 normal 再回到 7px，动态深色主题保持 |
| 切换 Dark Reader 并分别刷新 | 关闭后动态样式节点从 10 变为 0，开启后恢复到 10，字间距始终为 7px。节点数仅为本次读数 |

本次最终保留两个开关开启。后续核对时若样本已丢失，应先记录差异，避免重新安装或重建样式掩盖迁移问题。

### Phase 8.6 公网双扩展与本地安装

**公网同页初测**　官方 Chrome 159.0.8154.107、Android 17、arm64-v8a。使用 8.5 末版 loader 和配对运行时，按下方 8.5 的两个原包驱动配置运行以下测试。目标为 [IANA 的示例域名说明页](https://www.iana.org/help/example-domains)。每次导航都检查主文档的 URL、来源、加载器标识和网络响应。四个文档都验证两个隔离环境各自的真实扩展 ID，网页主环境未暴露扩展 ID。

```sh
python tests/official-chrome-acceptance/run_dual_https.py \
  --crx "$STYLUS" --popup-title Stylus --test-page --toggle-checkbox \
  --acceptance-apk "$ACCEPTANCE" --production-apk "$PRODUCTION" --json builds/dual-https.json
```

验收版用原版弹窗接口录入测试规则。切换至生产版后，Dark Reader 关闭和重新开启分别让标题变成黑色和浅灰色，刷新后效果保留，字间距始终为 7px。停用再启用 Stylus 样式时，字间距恢复默认再变成 7px，深色背景不变。最初选择的 example.com 在此次响应中没有目标标题，未计为通过。未验证两个扩展之间的外部消息。

**生产版直接安装复测**　最终构建全程只安装生产运行时和 release loader，测试驱动只提供 Android 输入法与无障碍操作。系统文件选择器依次选择 Stylus 和 Dark Reader，核对两个原包的 SHA-256、签名派生 ID 和权限提示。冷启动后在原版 Stylus 编辑器通过 Android 输入法提交样式名称和 CSS，系统返回原文档。随后重新验证两份原包独立切换及刷新，三个文档分别核对隔离环境。网页调试连接仅用于只读核对、重载和关闭测试标签。初次编辑探测误把含路径的默认名称当作纯域名，修正测试定位后重跑。

**手动更新与管理**　在文件选择器可访问的下载目录准备本地 CRX3。打开 Chrome 工具栏扩展菜单，选择“安装或更新 CRX 扩展程序”，选中文件。核对新装包的 ID、权限，或核对待更新扩展的当前 ID 和版本。使用同一密钥签出的新版本更新。若权限增加，拒绝授权会保留已更新但停用的扩展。可在“管理扩展程序”重新授权、停用、启用或移除。暂不支持从商店一键安装或自动更新。

在独立测试配置、已安装 IME 验收工具且下载目录可见的真机上，分别运行以下命令。脚本只清除自己放入下载目录的文件，测试扩展状态应在独立配置中处置。管理测试依赖上游开发者模式显示 ID 和版本。测试签名私钥只在内存中生成。

```sh
python tests/official-chrome-acceptance/run_package_ui.py --json builds/package-ui.json
python tests/official-chrome-acceptance/run_package_ui.py --originals "$STYLUS" "$DARK" --json builds/direct-dual.json
python tests/official-chrome-acceptance/run_package_ui.py --rejections --json builds/rejections.json
```

同密钥更新与卸载使用独立签名测试包。篡改签名、取消安装、降级的拒绝结果分别为 `sandbox_failure_detail=18`、`error_detail=22` 和 `error_detail=19`。下方验收驱动的历史结果限于对应版本，权限检查调整后未复验其静默安装路径。[分构建验收记录](../artifacts/official-chrome-phase86.json)

### Phase 8.5 生产版交互与两个商店原包

官方 Chrome 159.0.8154.107、Android 17、arm64-v8a。测试驱动通过验收版安装、核对签名和重启恢复，随后用同签名的生产版运行时替换验收版。最后切回验收版卸载扩展。生产版全程不开放扩展调试套接字。普通网页的调试连接用于只读观察、重载和关闭测试标签。

| 原包与范围 | 已实测 | 尚未覆盖 |
| --- | --- | --- |
| [Stylus 2.4.18](https://chromewebstore.google.com/detail/stylus/clngdbkpkpeebahjckkjfobafhncgmne) 单独运行 | 公网 example.com 上用生产版弹窗新建、编辑和确认删除。真实输入法四次提交，系统返回两次，样式开关分别重开弹窗核实 | 用户自行安装、其他语言和编辑器全部选项 |
| [Dark Reader 4.9.135](https://chromewebstore.google.com/detail/dark-reader/eimadpbcbfnmbkopoojfekhnkhdbieeh) 单独运行 | 受控 HTTP 浅色页面上动态主题生效。用生产版弹窗关闭、开启，无需刷新，两次刷新后状态仍正确 | MAIN 世界代理、document_idle、子框架和复杂网站 |
| 两个原包同时运行 | 同一测试主文档上的配色和字间距可独立切换。分别核对两个包的实际隔离环境和四个文档的身份变化 | 同时运行时的样式由验收版原版弹窗接口录入。未验证跨扩展外部消息 |

单个原包仍只记作部分兼容。另用加入弹窗状态有限重试的 loader、验收版运行时和两个签名消息夹具复测 Stylus 同页运行。刷新前后每次均核对两个消息应答、两个文档定向回复和六个 Port 回声，旧文档定向发送两次均被拒绝。[制品哈希、操作与实测读数](../artifacts/official-chrome-phase85.json)

在空白测试配置中，按下文方法逐次安装与验收版 ACL 对应的单包驱动、IME 驱动和验收版。以下测试使用扩展英文标签。每次独立运行后会锁屏。双包模式需重新构建、安装包含两个原始 CRX3 的测试驱动，不应分发驱动或验收 APK。

```sh
python tests/official-chrome-acceptance/stylus_production.py \
  --crx "$STYLUS" --popup-title Stylus --test-page --toggle-checkbox \
  --acceptance-apk "$ACCEPTANCE" --production-apk "$PRODUCTION" --json builds/editor-production.json

python tests/official-chrome-acceptance/darkreader_roundtrip.py \
  --crx "$DARK" --popup-title "Dark Reader" --test-page \
  --acceptance-apk "$ACCEPTANCE" --production-apk "$PRODUCTION" --json builds/theme-production.json

python tests/ipc-driver/build_driver_apk.py \
  --crx "$STYLUS" --expected-id clngdbkpkpeebahjckkjfobafhncgmne \
  --companion-crx "$DARK" --companion-id eimadpbcbfnmbkopoojfekhnkhdbieeh
adb install -r builds/tests/ipc-driver/ipc-driver-debug.apk
python tests/official-chrome-acceptance/run_dual_styles.py \
  --crx "$STYLUS" --popup-title Stylus --test-page --toggle-checkbox \
  --acceptance-apk "$ACCEPTANCE" --production-apk "$PRODUCTION" --json builds/two-originals.json
```

### Phase 8.4 原包基线

2026-12-16 至 17 日在官方 Chrome 159.0.8154.107、Android 17 上测试了 [Stylus 2.4.18](https://chromewebstore.google.com/detail/stylus/clngdbkpkpeebahjckkjfobafhncgmne)。使用商店分发的原始 CRX3。完整 ID、版本和摘要见[原包证据](../artifacts/official-chrome-third-party-stylus.json)，网页读数见[应用和撤销实测](../artifacts/official-chrome-stylus-styles.json)。

| 能力 | 真机结果 | 限制 |
|---|---|---|
| 传输、签名与安装 | 1,244,188 字节分 13 块传入。原生安装器核验包身份，注册表显示已启用 | 当时尚无面向用户的安装确认和商店更新流程（Phase 8.6 已补本地安装确认、权限确认与手动更新；商店流程仍未接入） |
| 后台与持久化 | 安装时观察到真实 Worker，强停运行时后恢复相同 ID 和版本，卸载完成 | 仅恢复注册表时未观察到 Worker 常驻。离线 sync 未连接账号同步 |
| 普通标签与弹窗 | 从工具栏打开生产版弹窗。单框架页面出现 48 个 AX 节点，11 个可点击。带一个 srcdoc 子框架时为 49 个，12 个可点击 | 仅验证单窗口、非隐身普通标签。跨进程框架树查询仍不可用 |
| 样式管理与网页效果 | 受控 HTTP 网页和公网 example.com 均验证样式应用与撤销。原版编辑器可新建、保存、重开、修改，再从弹窗停用、启用和确认删除 | 编辑器在验收版上以浏览器输入事件驱动。未覆盖所有站点、子框架内注入和 `contextMenus.create/remove` |
| 并发运行 | 原版 Stylus 与两份独立签名的 MV3 测试扩展共同运行，验证三个隔离环境、同扩展双向消息及长连接 | 受控 HTTP 主文档。两份测试扩展使用相同源码。发送给刷新前文档的消息在验收版上均被拒绝 |

### 复验原包

在有独立测试配置的设备上使用 release loader、验收运行时与 IME 测试驱动。构建 IPC 测试驱动时传入本地原包和预期 ID，安装生成的 APK 后运行通用探针。探针会停止 Chrome 和运行时，安装、恢复并卸载测试扩展。仅在可丢弃的空配置上使用。含第三方包的测试驱动不可发布。

```sh
python tests/ipc-driver/build_driver_apk.py --crx "$CRX" --expected-id "$EXTENSION_ID"
adb install -r builds/tests/ipc-driver/ipc-driver-debug.apk
python tests/official-chrome-acceptance/run_crx_package.py --crx "$CRX" \
  --popup-title "$ACTION_TITLE" --test-page --toggle-checkbox --json builds/third-party-check.json
```

`--test-page` 使用短期 adb 反向端口打开本机静态网页。`--toggle-checkbox` 适用于唯一、可安全往返的弹窗复选框，其他场景可省略。探针通过 Android 无障碍服务执行点击，只保存统计结果。

### 复验网页样式

沿用上述驱动和独立的空配置。准备相同签名的验收版和生产版 APK，先安装验收版。测试机需要 Python 的 `websockets` 15 或更高版本。以下命令分别检查单框架和带一个同进程子框架的页面。两次之间需解锁设备并使用新的空配置。

```sh
python tests/official-chrome-acceptance/stylus_roundtrip.py \
  --crx "$CRX" --popup-title Stylus --test-page --toggle-checkbox \
  --acceptance-apk "$ACCEPTANCE" --production-apk "$PRODUCTION" \
  --json builds/style-single.json
python tests/official-chrome-acceptance/stylus_roundtrip.py \
  --crx "$CRX" --popup-title Stylus --test-page --toggle-checkbox --with-frame \
  --acceptance-apk "$ACCEPTANCE" --production-apk "$PRODUCTION" \
  --json builds/style-frame.json
```

脚本会强停 Chrome 和运行时，用 `adb install -r` 切换运行时，最后切回验收版以卸载扩展。完成后应恢复生产版及原配置。调试连接只访问已核验扩展的原版弹窗。测试数据通过该弹窗的保存和删除接口提交，不写扩展数据库。生产版只通过真实工具栏和无障碍节点操作。网页自身读取计算样式，页面脚本不设置测试颜色。扩展专用的测试步骤只存在于测试目录。

### 复验公网编辑器和并发消息

沿用上文的空配置、原包、测试驱动和 APK 变量。测试驱动的签名须与验收版 ACL 相符。每次单独运行前安装验收版并解锁。前两条命令使用仅含原版 Stylus 的驱动。脚本通过 adb 访问官方 Chrome 的调试接口，核对随机测试 URL、主文档加载标识、TLS 响应和计算样式。编辑器用例使用验收版调试接口定位原版控件并发送点击和全选操作。带 `--android-ime` 时临时选用测试 IME 输入名称和 CSS，结束时恢复原输入法。省略该参数可复验浏览器输入事件。两种模式均只按系统返回键退出编辑器。

```sh
python tests/official-chrome-acceptance/stylus_https.py \
  --crx "$CRX" --popup-title Stylus --test-page --toggle-checkbox \
  --acceptance-apk "$ACCEPTANCE" --production-apk "$PRODUCTION" --json builds/https.json
python tests/official-chrome-acceptance/stylus_editor.py --android-ime \
  --crx "$CRX" --popup-title Stylus --test-page --toggle-checkbox --json builds/editor.json

python tests/ipc-driver/build_driver_apk.py --crx "$CRX" --expected-id "$EXTENSION_ID" --isolation-pair
adb install -r builds/tests/ipc-driver/ipc-driver-debug.apk
python tests/official-chrome-acceptance/run_isolated_messaging.py \
  --crx "$CRX" --popup-title Stylus --test-page --toggle-checkbox --json builds/stale.json
python tests/official-chrome-acceptance/run_isolated_messaging.py \
  --crx "$CRX" --popup-title Stylus --test-page --toggle-checkbox \
  --acceptance-apk "$ACCEPTANCE" --production-apk "$PRODUCTION" --json builds/concurrent.json
```

并发驱动在构建时分别签署两个测试包。各自的内容脚本与 Worker 核对随机挑战、发送方、文档 ID 和三次有序端口应答。仅验收版的命令还连接两个真实 Worker，检查旧文档定向消息被拒绝。带两个 APK 参数的命令检查生产版冷启动和刷新。使用完毕后恢复原驱动、配置和生产版。[各组实际构建与读数](../artifacts/official-chrome-phase84-recheck.json)

## Phase 8 独立原生核心

| 验证项 | 制品和环境 | 结果 |
|---|---|---|
| manifest、固定扩展 ID、storage 声明和显式 host 权限 | Chromium `159.0.8154.58` 原生核心，Android SDK 37／ARM64 shell 进程 | 真机通过 |
| 无效版本、非对象及缺失 manifest、超出当前 Chrome 版本、无效路径和缺失或损坏资源 | 同一原生核心制品 | 真机按预期拒绝 |
| unpacked 扩展安装路径、真实 `ExtensionRegistry` 注册与 `Preferences` 写入 | `ChromorphExtensionRuntime.apk`（G3，Service-only，Chromium `159.0.8154.58`，Android 16／SDK 37 ARM64） | 真机 14/14 通过；静态 15/15。累计 G4 APK 上同一路径复跑仍为 14/14 |
| MV3 Service Worker 执行、`storage.local` 持久化与 declarativeNetRequest 静态规则 | `ChromorphExtensionRuntime.apk`（G4，同一 Service-only 制品） | 真机 19/19 通过：worker 被 `ProcessManager` 跟踪，storage nonce 跨 force-stop 重启稳定，`g4_static_rules` 加载 2 条规则且重启后保持；静态 15/15。多扩展隔离与扩展 frame 的 `LocalFrameHost` 已按上游接线，`webstorePrivate` 整体在无身份/无安装后端时显式拒绝；当时列出的“前两项待 G5”已在 G5 多扩展与页面夹具中完成 |
| 扩展上下文间消息、事件唤醒调度 | `ChromorphExtensionRuntime.apk`（G5，同一 Service-only 制品） | 真机通过：M9 官方 Chrome 页面经 Loader 的 `engine.runtime.message` 打开真实 `MessageService` native-app 通道，MV3 SW 收到 `runtime.onMessageExternal` 并回包（nonce/身份/hasTab=false）；M4 的 `event.dispatch`/`event.broadcast` 唤醒 SW 并写入 storage。取消、TTL 过期、容量淘汰与 `timeout_ms` 超时均在 UI 线程调用 `MessageService::CloseChannel` 释放真实通道。协议 1，`runtime.message` AVAILABLE |
| 动态 DNR | 新生产运行时 | 未验证；G5 仅验证静态规则集求值与真实 block/allow/redirect，G8 未涉及动态规则 |
| 官方 Chrome 兼容、扩展工具栏入口、原生 Popup、管理页和第三方 CRX | 新生产运行时与 Loader | 官方 Chrome 宿主兼容已通过 G5 M2–M9（102/102）与 M3b 禁用跨重启 5/5，生产 ACL 驱动拒绝 4/4；G6 工具栏入口与移植后的上游扩展菜单在官方 Chrome `toolbar_buttons` 内真实呈现，菜单行数与 engine registry 一致且全程无第二 Activity（Phase 8.1 最终制品真机 9/9，[证据](../artifacts/official-chrome-g6-extensions-ui.json)）；上游菜单没有行内启用开关，启用/禁用/重载/卸载仍由 `engine.extension.*` 管理接口验收（见 M3）。真实 action 按钮、图标与 badge 由移植的上游 action API 经 `engine.extension.action` 供给，点击闭环到 `action.onClicked`（真机 17/17，[证据](../artifacts/official-chrome-g6-action-badge.json)）；G7 的 manifest popup 由运行时真实 `WebContents` 渲染到宿主 Surface，触摸/auto-resize/`window.close` 与页面 storage 自证贯通（真机 9/9，[证据](../artifacts/phase8-extension-g7-popup.json)）；G7 工具栏 action 按宿主实测宽度动态内联，溢出 action 留在扩展菜单行并可执行真实 popup/`action.onClicked`，4 action 夹具下 URL 栏保持 345 px 且无宿主按钮重叠（[证据](../artifacts/phase8-extension-g7-toolbar-overflow.json)）；G8 经上游 `CrxInstaller` 安装签名 CRX3，MV3 SW 外部消息与 storage、typed 签名拒绝、重启恢复、卸载全部通过（真机 19/19，[证据](../artifacts/phase8-extension-g8-crx-install.json)）；Phase 8.6 已补本地文件选择、上游权限/更新确认与手动更新，CWS 后端、商店一键安装与后台自动更新仍未接入；第三方原包已有 Stylus 2.4.18 与 Dark Reader 4.9.135 部分兼容证据，其余扩展未验收；`chrome://extensions` 管理页已在 G7 以真实上游页面承载，并在 2026-12-13 重构为同一活动标签内容区（透明 `FrameLayout` + `SurfaceView`，非 PopupWindow）后用生产制品真机复验 10/10（[证据](../artifacts/phase8-chrome-extensions-tabhost/README.md)）。Popup 内链接打开当前被显式拒绝 |

下方关于参考运行时及 M1–M9 的记录沿用各自验证时的制品。Phase 8 基础冒烟复用现有 MV3 夹具做解析输入。 [新运行时证据](../artifacts/phase8-extension-runtime-smoke.json) · [G3 构建清单](../artifacts/phase8-extension-apk-build.json) · [G3 静态证据](../artifacts/phase8-extension-apk-static.json) · [G3 真机证据](../artifacts/phase8-extension-apk-smoke.json) · [G4 构建清单](../artifacts/phase8-extension-g4-build.json) · [G4 静态证据](../artifacts/phase8-extension-g4-static.json) · [G4 真机证据](../artifacts/phase8-extension-g4-smoke.json) · [G5 构建清单](../artifacts/phase8-extension-g5-build.json) · [G5 静态证据](../artifacts/phase8-extension-g5-static.json) · [G5 生产构建](../artifacts/phase8-extension-g5-production-build.json) · [G5 生产静态](../artifacts/phase8-extension-g5-production-static.json) · [M2–M9 真机证据](../artifacts/official-chrome-m2.json) · [M3b 禁用跨重启](../artifacts/official-chrome-m3-disable-restore.json) · [生产 ACL 复验](../artifacts/official-chrome-acl-production.json) · [G6 验收](../artifacts/official-chrome-g6-extensions-ui.json) · [G6 action 验收](../artifacts/official-chrome-g6-action-badge.json) · [G7 popup 验收](../artifacts/phase8-extension-g7-popup.json) · [G7 popup 静态](../artifacts/phase8-extension-g7-popup-static.json) · [G8 构建清单](../artifacts/phase8-extension-g8-build.json) · [G8 静态证据](../artifacts/phase8-extension-g8-static.json) · [G8 真机证据](../artifacts/phase8-extension-g8-crx-install.json) · [G8 生产静态](../artifacts/phase8-extension-g8-production-static.json) · [G8 生产 M9](../artifacts/phase8-extension-g8-production-m9.json) · [架构与门禁](architecture/phase8-extension-runtime.md)

**Phase 8.1 宿主集成合同（2026-12-13，真机结论，官方 Chrome 158.0.8127.107）**：最终生产制品 sha256 `7a181a65…ae9d`、ELF Build ID `2166cdc096e3c30f`、非 debuggable、ACL 仅官方 Chrome。真机事实：① `chrome://extensions` 管理页经菜单“管理扩展程序”由宿主 `TabCreator` 打开，是真实标签 `NativePage` 内容区（透明 `FrameLayout` + 运行时 renderer 的 `TextureView`），无 Activity 根覆盖层或 `PopupWindow`；两个管理标签拥有独立运行时页面（Back 后两个不同 `page=` id），Back 销毁宿主代理并保留运行时页面。② 运行时报告真实 `NavigationEntry` 身份（`entry=2/8`）；loader 的 `NavigationMirror` 以条目身份而非 URL 对齐，pushState/replaceState/reload/历史遍历语义由单元合同测试覆盖。③ 官方 Chrome 158 的 `TabImpl` 体系**没有** 5 参 navigation-commit Java 方法，loader 记录 `entry identity disabled` 并 fail-closed，不以 URL 或首个候选替代；`NativePageSemantics` 对 reload/download/notifyHidingWithBack/destroy 同形状槽位报告 `refusing to choose`，管理标签刷新因此不可用；其余能力保持 `caps=19`。④ 工具栏只绘制 `extensions.pinned_extensions` 中的 action，安装完成按上游默认固定策略自动固定（`pinned=true`），badge 实时刷新与点击闭环真机 18/18。⑤ 宿主无障碍树只暴露页面容器与工具栏，运行时页面内部 DOM 不进入宿主 a11y；这是独立 renderer + 上游 UI 不模拟的必然边界，也是下一阶段 RemotePage 交互（IME/无障碍/文本选择）的起点。（Phase 8.2 已恢复内容库 `NavigationHandle.didStart/didFinish` 接缝、把宿主菜单 reload 路由到运行时页面，并以 `RemotePageBridge` 补齐 IME/选择/无障碍；③ 保留为 8.1 当时的能力状态。） [G7 导航](../artifacts/official-chrome-g7-navigation.json) · [G6 action](../artifacts/official-chrome-g6-action-badge.json) · [G6 菜单](../artifacts/official-chrome-g6-extensions-ui.json)

**Phase 8.2** 于 2026-12-16 完成 Chrome 159 真机回归。导航 15/15，交互及权限 68/68，签名扩展 20/20。[真机检查明细](../artifacts/official-chrome-g82-159-device.json) · [制品与静态检查](../artifacts/phase8-extension-g82-159-static.json) · [Stylus 实测](../artifacts/official-chrome-third-party-stylus.json)

**生产补丁栈与静态矩阵（2026-12-13，无真机）**：生产栈收敛为 `thorium-runtime`（3 个 Thorium 补丁）+ `chromorph-core`（4 个 Chromorph 补丁）。生产 APK 静态检查：`debuggable=false`、ACL 仅 `com.android.chrome`、唯一 exported 组件为 `ExtensionRuntimeService`、无 launcher Activity；GN 闭包 17,831 个目标，浏览器产品目标 0；ELF 为 AArch64、含 170 个 JNI 导出、无 `cem_engine_` 导出、无 EngineHost 负载；IPC 的签名校验、uid 0 拒绝、单签名者、协议版本与无裸指针检查通过；未知版本由 `GenericChromeAdapter` 降级。该矩阵是静态与构建证据，不替代真机。 [矩阵证据](../artifacts/compatibility-matrix.json) · [架构门禁](../artifacts/architecture-gates.json) · [来源清单](../provenance/upstream-provenance.json) · [重建证据](../artifacts/clean-reconstruction.json)

## 1. 状态词表

| 状态 | 判定 |
|---|---|
| 已获得源码 | 仓库中存在可构建的扩展源码或可从官方渠道获取的 CRX |
| 已安装 | 扩展文件到达设备安装路径；**不**代表被 Chromium 接受 |
| 已加载 | 扩展出现在浏览器 target/进程模型中 |
| 已初始化 | 扩展的 registry 条目、权限、事件监听器就绪 |
| 已运行 | content script/service worker 实际执行并产生可观测副作用 |
| 已功能验收 | 该扩展的核心用户功能按验收脚本通过 |

## 2. 内置夹具与运行时 PoC（非第三方）

| 对象 | 已安装 | 已加载 | 已初始化 | 已运行 | 已功能验收 | 证据 |
|---|---|---|---|---|---|---|
| acceptance fixture（MV3 + content script + SW messaging + storage） | ✅ | ✅ | ✅ registry ENABLED | ✅ isolated world、echo、storage 往返 | ✅ 45/45 required checks | `docs/STATUS.md` §8.2 |
| DNR fixture（静态规则 block/allow/redirect） | ✅ | ✅ | ✅ registry | ✅ 真实 fetch 被阻断/放行/重定向 | ✅ 含禁用对照 | `docs/STATUS.md` §8.3 |
| tabs fixture（tabs 事件 → MV3 SW） | ✅ | ✅ | ✅ registry | ✅ created/activated/updated/removed | ✅ id 匹配 | `docs/STATUS.md` §8.3 |

## 3. 第三方扩展（按任务书验收顺序）

| 顺序 | 扩展 | 已安装 | 已加载 | 已初始化 | 已运行 | 已功能验收 | 说明 |
|---|---|---|---|---|---|---|---|
| 1 | 简单 Content Script 扩展 | ❌ | ❌ | ❌ | ❌ | ❌ | 内置夹具覆盖了同类机制，但不等同第三方包 |
| 2 | 简单 Popup 扩展 | ❌ | ❌ | ❌ | ❌ | ❌ | 尚未单独选取该类别的原包。第三方弹窗交互见下行 |
| 3 | Stylus 2.4.18 | ✅ | ✅ | 部分核实 | ✅ | 部分兼容 | 真机验证安装、弹窗、公网 HTTPS 主文档样式应用、撤销、刷新恢复、原版编辑器保存与删除；未逐项核实监听器、全部编辑器选项和所有网站 |
| 3b | Dark Reader 4.9.135 | ✅ | ✅ | 部分核实 | ✅ | 部分兼容 | 真机验证安装、弹窗、受控 HTTP 与 IANA 公网 HTTPS 主文档动态主题独立切换、关闭/开启与刷新保持；未验证 MAIN world、`document_idle`、子框架、复杂网站和跨扩展外部消息 |
| 4 | Violentmonkey 2.50.0 | ✅ | ✅ | 部分核实 | 弹窗、编辑器与主文档用户脚本 | 部分兼容 | [创建与删除](../artifacts/official-chrome-phase9-production.json)、[主文档执行、GM 存储与 HTTPS 读取](../artifacts/official-chrome-phase9-gm.json)。实际晚于 load，尚无原生时序保证 |
| 4b | Tampermonkey 5.5.1 | ✅ | ✅ | 部分核实 | 原版弹窗 | 未通过 | [冷启动和弹窗](../artifacts/official-chrome-phase9-language.json)，尚未独立验证用户脚本 |
| 5 | AdGuard 5.6.3.15 | ✅ | 冷启动后启用 | 未确认 | 过滤未确认 | 未通过 | [大包安装与 HTTPS 观测](../artifacts/official-chrome-phase9-language-regression.json)，目标请求返回 200 |
| 6 | uBlock Origin Lite 2026.1218.1630 | ✅ | ✅ | 部分核实 | 弹窗与公网 GET Fetch、XHR 过滤 | 部分兼容 | [Fetch 对照](../artifacts/official-chrome-phase9-https-fetch.json)与 [XHR 对照](../artifacts/official-chrome-phase9-public-rules.json)确认响应前取消，未覆盖导航或首批资源 |
| 7 | Bitwarden 2026.11.2 | ✅ | 冷启动后启用 | 部分核实 | 原版弹窗 | 未通过 | [生产菜单安装](../artifacts/official-chrome-phase9-large-crx.json)与[可操作弹窗](../artifacts/official-chrome-phase9-extension-identity.json)，未验收保险库及自动填充 |

截至 2026-12-19，四款原包的结论限于各自行内范围。Tampermonkey、AdGuard 和 Bitwarden 的交叉验证止于上述步骤。

早期 G8 使用测试密钥签名的 CRX3 夹具完成 19 项回归。[2026-12-12 证据](../artifacts/phase8-extension-g8-crx-install.json) 记录了当时的夹具结果，本轮新增离线 sync 隔离检查。

**G7 popup 状态（2026-12-12）**：内置 `action-popup` 夹具已在官方 Chrome 内打开 manifest popup，页面由独立运行时的真实扩展 renderer 绘制到宿主提供的 Surface；两次触摸注入后页面自证 `clicks=2`，GROW 触发 auto-resize 且 `grows=1`，CLOSE 触发 `window.close()` 后宿主窗口关闭且 `closes=1`。这是机制验收，不是第三方 popup 扩展验收。 [G7 证据](../artifacts/phase8-extension-g7-popup.json)

**G7 工具栏溢出状态（2026-12-12）**：4 个 action 夹具下工具栏只内联 1 个真实 action 按钮，其余 3 个由扩展菜单行承载；菜单行执行有 popup 的 action 会打开同一个运行时 popup（锚定内联按钮或扩展入口），执行 observer action 会返回 `action.onClicked` 成功。容量按宿主视图实测宽度与 URL 最小保留宽度计算，不硬编码设备宽度或 action 数量。 [G7 溢出证据](../artifacts/phase8-extension-g7-toolbar-overflow.json)

## 4. 官方 Chrome

| 能力 | 状态 |
|---|---|
| 扩展系统编译 | ❌（`enable_extensions_core=false`） |
| 扩展 C++ 符号导出 | ❌（实测 0 个） |
| 引擎 `.so` 加载进官方 Chrome | ❌（已放弃；改为独立扩展运行时 + IPC） |
| 浏览器原生扩展 UI/registry | ❌ 宿主制品不含（158 实测全部缺失）；✅ 经 Loader 注入上游工具栏入口、扩展菜单与 action 按钮/badge，数据来自独立运行时 registry（G6 真机 12/12、action 17/17） |
| 能力框架（身份/状态/证据/报告） | ✅ 已实现并构建（JVM 108 断言） |
| `webcontents.is_incognito` / `is_destroyed` provider | ✅ 活体 WebContents 探针通过，真机 AVAILABLE（M5，2026-12-11）；DEX 常量在 158 上复核 |
| 生产 IPC 客户端（Binder + 帧协议） | ✅ 真机握手成功（2026-12-10/11，协议 1，16 项引擎能力） |
| 独立引擎宿主传输 | ✅ 真机 bind/HELLO/HELLO_ACK 全链路；真实 `NativeEngineRuntime` 启动 Chromium 浏览器进程，扩展系统 READY |
| 方案 B 宿主嫁接（扩展能力） | **✅ M3–M9 真机闭环（2026-12-11，官方 Chrome 158）**：管理、storage/action/event/DNR、tabs 事件、CDP、DNR 执行、页面↔SW 消息；范围与限制见 §5 |

## 5. 官方 Chrome 嫁接验收（2026-12-11，M3–M9）

以下每一项都由官方 Chrome `158.0.8127.107` 真机验收，决策与状态来自独立
引擎 `org.cem.enginehost` 中的真实 Chromium 159 扩展栈；loader 只做宿主侧
嫁接，没有 JS API 模拟器。Phase 8 G5 起生产宿主已切换到
`org.chromorph.extension_runtime`，本节 Phase 7 记录保持历史基线；G8 行使用
新运行时。

| 能力 | 官方 Chrome 上的状态 | 证据 |
|---|---|---|
| 扩展管理（install/uninstall/enable/disable/reload） | ✅ 真实 `UnpackedInstaller`/`ExtensionRegistrar`，重启后恢复 | `artifacts/official-chrome-m3.json` |
| 生产 ACL 恢复 | ✅ 仅官方 Chrome；测试驱动被拒 | `artifacts/official-chrome-acl-production.json` |
| storage（get/set/keys/remove） | ✅ | `artifacts/official-chrome-m4.json` |
| action / event.dispatch / dnr.evaluate | ✅ 真实 `ExtensionAction`、`EventRouter`、`CompositeMatcher` | `artifacts/official-chrome-m4-capabilities.json` |
| 六项宿主能力 | ✅ AVAILABLE（`host.browser_process`、`webcontents.*`、`tabs.model_*`、`profile.regular`） | `artifacts/official-chrome-m5-host-capabilities.json` |
| tabs 事件 → MV3 SW | ✅ created/activated/updated/removed、resync、无痕 withheld | `artifacts/official-chrome-m6-tabs.json` |
| CDP Provider | ✅ `Browser.getVersion`、`Target.getTargets` | `artifacts/official-chrome-m7-cdp.json` |
| DNR 执行（block/allow/redirect/no-match） | ✅ 经 CDP Fetch，错误页 `ERR_BLOCKED_BY_CLIENT` | `artifacts/official-chrome-m8-dnr.json` |
| 页面 ↔ SW 双向消息 | ✅ `runtime.onMessageExternal`，13–116 ms | `artifacts/official-chrome-m9-page-bridge.json` |
| 扩展菜单 / popup / chrome://extensions UI | Phase 7 时 ❌（`extensions.menu` UNSUPPORTED）；Phase 8 G6 已补工具栏入口、扩展菜单与 action 按钮/badge（菜单 12/12、action 17/17）；G7 已补 action popup 真实渲染、触摸、auto-resize 与 `window.close`（9/9），以及工具栏 action 动态内联与菜单溢出执行；`chrome://extensions` 管理页已由真实上游页面承载，2026-12-13 改为标签内容区承载并真机复验 10/10 | `artifacts/official-chrome-g6-extensions-ui.json` · `artifacts/official-chrome-g6-action-badge.json` · `artifacts/phase8-extension-g7-popup.json` · `artifacts/phase8-extension-g7-toolbar-overflow.json` · `artifacts/phase8-chrome-extensions-tabhost/README.md` |
| 签名 CRX3 安装与运行（Phase 8 G8） | ✅ 上游 `CrxInstaller` 安装、真实 SW 外部消息/storage、typed 签名拒绝、重启恢复、卸载；夹具密钥非 CWS | `artifacts/phase8-extension-g8-crx-install.json` |
| 第三方扩展 | Stylus 2.4.18 与 Dark Reader 4.9.135 的安装、弹窗、主文档样式/动态主题与刷新保持通过（均为部分兼容）；Phase 8.6 通过生产版菜单、系统文件选择器、确认框和管理页直接安装与更新 | [Stylus 原包](../artifacts/official-chrome-third-party-stylus.json) · [Stylus 网页效果](../artifacts/official-chrome-stylus-styles.json) · [Phase 8.6 双扩展与安装](../artifacts/official-chrome-phase86.json) |

**标签事件桥与当前限制（2026-12-18 更新）**　标签事件中的 `windowId` 仍恒为 `-1`，`isWindowClosing` 仍恒为 `false`；只读标签和窗口查询另行读取活动窗口/标签的真实 Android 任务 ID，不以事件字段替代。页面桥只对新文档注入（已打开页面需 reload）；DNR 执行范围目前为 loopback URL；多扩展同时匹配时取首个动作；无痕 withheld 的自动化验收需人工打开无痕标签。

**安装与更新现状**　Phase 8.6 已把 G8 的历史 silent 安装路径替换为用户入口：扩展菜单“安装或更新 CRX 扩展程序”经系统文件选择器读取本地 CRX3，由上游 `CrxInstaller` 校验签名后展示上游权限/更新确认框。商店一键安装、后台自动检查和批量更新仍未实现。历史验收脚本的 G8 silent 路径只保留为对应旧构建的证据，不代表当前生产入口；夹具签名包不是 CWS 包。

**0.9.0-alpha.1**　[开发签名双包静态配对通过](../artifacts/release-0.9.0-alpha.1.json)，无正式包及真机验收结论。

**0.1.0-alpha.1**　开发签名包仅通过静态配对验证，正式包与真机兼容性尚未验证。

**运行时配对边界**　运行期 Loader 仍只按包名、签名、`engine_build_id` 和协议版本 1 校验扩展运行时，不读取 `host.properties` 中的 APK 摘要、`versionCode` 或生产/验收风味；同签名的验收版或同一 build id 的不同构建仍可能通过握手。`0.1.0-alpha.1` 的发行构建脚本在 staged `ENGINE_BUILD_ID` 追加产品版本（形式为 `chromorph-extension-runtime-g5-159-0.1.0-alpha.1`），并在 `host.properties` 写入 `runtime_sha256` 供发行静态校验绑定最终运行时 APK；**尚未完成正式构建与静态配对，尚未创建 tag 或下载包，真机未测**，且静态校验不等于运行期校验。安装、更新或排查前必须按[安装指南](INSTALLATION.md)核对同一次构建的配对产物，并在任一侧变更后 force-stop Chrome。完整审查见[Phase 8 架构：运行时错配与身份边界](architecture/phase8-extension-runtime.md#运行时错配与身份边界)。
