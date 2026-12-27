# Changelog

All notable changes to this project are recorded here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and the project uses
semantic versioning once it has usable releases. It is pre-release research
software at present.

## [Unreleased]

- Updated the installation guide and [compatibility matrix](docs/COMPATIBILITY.md) to distinguish the two development-signed Loader builds used for the four-extension tests and Runtime recovery checks.

- Revalidated the installed Chrome APK set before Runtime reattachment. Retired stale page, message, surface and input work with the old peer. Reopened the visible manager on its Chrome tab.
- Added signed APK comparison and device checks across repeated Runtime restarts. Recorded the missing named frame methods in Chrome 157 and the limits of static discovery.
- Measured opaque extension origins and late first-script execution on Chrome 159. Retained the Runtime renderer. Rechecked four original packages together, nested frames, dynamic CSS, BFCache and renderer replacement.

- Rechecked four original extensions together, including GM persistence, TLS response bodies and an enable/disable/enable comparison on a public Fetch request. Added a separate first-document cold-start check and recorded intermittent dynamic theme failures.

- Revalidate the current Chrome signer, base and split APKs and native build before binding discovered host calls. Exercise invalidation on identity changes and verify live session reports against installed APKs.
- Verify the popup's committed origin and extension process. Direct Chrome navigations to two original popup resources failed, so the production path retains the Runtime renderer.
- Apply size optimization to extension-only Android targets and guard ARM64 package and ELF sizes. The measured production APK shrank by 384 KiB.

- Routed Chromium scripting calls to a verified active document. Tested isolated and main-world execution, Promise replies, duplicate author CSS and removal by native key. Inspector stylesheet order still differs from native injection.
- Rejoined retained primary isolated worlds on verified BFCache activation. Verified two renderer exits and fresh execution in the same Chrome tab. Native pre-inline script ordering remains open.

- Added bounded Chrome menu staging for larger signed CRX3 packages. The test driver retains its existing limit.
- Registered Chromium's native extension view hooks and marked action popups before navigation. Restored the linked Chromium embedder's user agent and metadata for extension pages and workers.
- Joined verified HTTPS GET XMLHttpRequest events to the existing document-scoped DNR decision path.
- Synchronized the upstream detail toggle, extension menu and live Chrome action buttons through the profile pin list. Retained pin order through disable and re-enable.
- Enabled Chromium R8 and Android resource optimization, with a measured production APK layout check and on-device cost comparison.

- Bound all-frame content scripts and explicit Chrome message recipients to verified same-process and out-of-process document trees. Added signed fixture checks for sibling isolation, nested frame replacement and port revocation. Native pre-inline ordering remains open.

### 2026-12-19　Phase 9 消息与原包时序

- 修复提交帧消息后错误进入空闲轮询的问题，限制连续立即交换次数。[四原包真机回归](artifacts/official-chrome-phase9-dispatch.json)复验了 GM 存储、跨域请求、HTTPS Fetch 和嵌套框架，原版脚本管理器的 document-start 仍晚于 load。

### 2026-12-19　Phase 9.1 主文档根元素

- 接入主文档根元素回调，优先交付有启动脚本的执行环境。[流式和即时响应对照](artifacts/official-chrome-phase9-element.json)确认仍无法保证早于第一段网页脚本。

### 2026-12-19　Phase 9.2 跨进程框架

- webNavigation 只读查询支持逐帧证明的跨进程树。[签名夹具](artifacts/official-chrome-phase9-oopif.json)验证同 URL 子树、单独刷新和过期选择器拒绝。通过原生联合历史回调修复了子帧重新赋值 src 后的查询失败，[两层跨站的 8 帧树](artifacts/official-chrome-phase9-joint-history.json)通过。

### 2026-12-19　Phase 9 原包交叉验证

- 注册 Chromium 语言偏好并校验本地化资源，修复后台读取语言列表导致的启动崩溃。Tampermonkey 原版弹窗已通过真机检查。
- 在原 IPC 限额内调节 CRX 上传分块节奏。AdGuard 原包安装、启用和冷启动通过，未确认过滤效果。

### 2026-12-19　Phase 9 四款原包同启用

- [同一生产配置复测](artifacts/official-chrome-phase9-four-originals.json)覆盖 Violentmonkey 的 GM 读写、uBlock Origin Lite 公网请求取消、Stylus 编辑保存和 Dark Reader 实时主题切换。能力范围见[兼容性矩阵](docs/COMPATIBILITY.md)。

### 2026-12-19　Phase 9 公网 HTTPS

- 通过 Chromium 原生 RulesetManager 对已验证普通主文档的 HTTPS GET Fetch 判定，宿主仅执行阻止动作。改用独立的宿主渲染进程映射，支持两种请求事件顺序，拒绝重复、重定向和失效文档。
- uBlock Origin Lite 签名原包通过[公网请求启停对照](artifacts/official-chrome-phase9-https-fetch.json)。主文档及页面早期请求、响应修改、其他资源类别仍未验收。

### 2026-12-19　Phase 9 用户脚本与 GM

- 接入默认 USER_SCRIPT 注册、上游授权与原生消息发送方类型。官方 Chrome 真机已验证 Violentmonkey 原包的主文档脚本、GM 存储、HTTPS 读取、刷新和冷启动。精确时序、子框架以及明文回环跨源读取仍有缺口。

### 2026-12-19　Phase 9 生产双包限项实测

- 修复动态注册部分更新丢失持久化选择、Android 停止服务时 URL 模式延迟写入的问题，新增生产补丁 0006 和 0007。
- 接入权限与窗口查询、清单选项页、受限相邻自有标签及普通同进程文档树的 getFrame 查询。双向 Port 使用上游 MessageService，限同扩展和普通主框架。
- DNR 回环路径按默认上下文及目标会话挂接，取消 BLOCK 和 COLLAPSE 请求。新增实际 HTTP 到达计数和启停对照。
- 新增四款签名原包同启用试验。Violentmonkey 编辑器可操作，未观察到用户脚本执行。uBlock Origin Lite 未验证公网过滤。详见 [Phase 9 实测与限制](docs/architecture/phase9-compatibility.md)。

### 2026-12-19　Phase 9.1 主框架脚本

- 为普通主文档增加分阶段脚本投递和 MAIN 隔离边界，接入上游动态内容脚本清单，拒绝待授权的文件和消息访问。
- 增加真机签名夹具与事件顺序记录。首段网页脚本仍先执行，原生 document_start、idle 和子框架注入尚未完成。

### 2026-12-19　Phase 9.0

- 建立[扩展能力差异矩阵](docs/architecture/phase9-compatibility.md)，记录宿主时序、待授权状态和消息路由边界，核验两份新的 MV3 原包。

### v0.9.0-alpha.1（待发行）

- 首发目标调整为 `0.9.0-alpha.1`（Android versionCode `4718593`）。沿用双 APK 包名、正式证书及 IPC 协议 1。历史开发构建 `0.1.0-alpha.1` 的验收结果不适用于新版本。

### 2026-12-19　Phase 8.6 原生库修复与覆盖升级

- 宿主两库在写入前设为只读，校验后原子替换，修复 Android 17 拒绝加载可写库的问题。Windows 构建使用 D8 输入清单，避免类文件路径超出命令行长度。
- 修复 APK 预发布版本导致的扩展恢复崩溃。运行时通过上游 `ApkInfo` 使用锁定 Chromium 的版本，保留原生最低版本检查。增加内核版本静态检查、损坏库与只读替换回归。
- [真机覆盖升级](artifacts/official-chrome-phase86-in-place-upgrade.json)沿用各自开发证书，首次升级后又做了一次同版本修复。两次冷启动均恢复双扩展和 IANA 样式，10 项配置一致。正式签名和最终构建的一步升级尚未验证。

### 2026-12-19　Phase 8.6 升级前真机复验

- 保留 Stylus 2.4.18、Dark Reader 4.9.135 和 IANA 测试样式。复验双扩展独立切换、冷启动恢复与管理页，增加[升级前后配置比对步骤](docs/COMPATIBILITY.md#phase-86-升级前后核对)。
- 记录宿主拒绝加载两个可写原生库及选包期间的运行时冻结退出。宿主必需能力仍有缺项，未执行 APK 升级或 Alpha 版真机验收。[真机记录](artifacts/official-chrome-phase86-upgrade-baseline.json)

### 2026-12-19　无密钥构建隔离

- 验证断网环境冷编译并加入专用初始化预算。修复独立验包未拒绝新工作区随机开发证书的问题。

- 增加本机主动拉取控制器，检查受保护主分支和 CI 来源，在断网的独立工作区验证工具链、补丁和来源。未注册公开仓库的签名 Runner。

### 2026-12-19　增量构建资源检查

- 区分完整 Chromium 构建与仅涉及 Runtime APK 打包的增量构建。根据可用内存限制 Ninja 并发，按实际 APK 大小预留磁盘。新增仅限本机的开发缓存演练入口，不能将开发缓存升级为发行缓存。

### 2026-12-18　发行工程准备与文档审查

- 新增受保护标签与手动演练入口，分离构建和草稿写入权限；开发签名 ARM64 双 APK 已实际增量构建，绑定、目录校验与加密传输通过。未运行远程发行或公开发布。

- 引入目标版本 `0.1.0-alpha.1`（versionCode 524289）的版本单一真源与发行构建/校验流程：构建脚本在 staged `ENGINE_BUILD_ID` 追加产品版本，并在 `host.properties` 写入最终运行时 APK 的 `runtime_sha256` 供发行静态配对校验；新增签名、打包与发行文档入口。**截至记录时尚未完成正式构建与静态配对校验，未创建 tag 或 GitHub Releases 下载包，新版本真机未测。**
- 新增安装指南 `docs/INSTALLATION.md` 并统一文档链接；README 补充待发布状态下的 GitHub Releases、`docs/RELEASE.md` 与 `docs/SIGNING.md` 入口。
- 完成运行时错配行为只读审查并记录身份边界：运行期 Loader 仍按包名、签名、build id 与协议校验，不读取 `runtime_sha256`、不校验 APK 摘要或风味；确定性失败仍共用盲重试，必需能力未强制，宿主版本无硬门禁，ACL/Binder 鉴权 fail-closed。详见 `docs/architecture/phase8-extension-runtime.md#运行时错配与身份边界`。
- 完成许可证分发义务调研（`docs/LICENSE_COMPLIANCE.md`），更新 `NOTICE` 与 `licenses/SOURCES.json`，明确公开分发二进制前仍需补齐第三方 BOM、许可证/notices、对应源码与 FFmpeg/LGPL 合规材料。
- 清理文档中的历史限制上下文，区分 Phase 5/7 历史基线与 Phase 8.2–8.6 当前状态；同步 Stylus 2.4.18 / Dark Reader 4.9.135 仅部分兼容及未验证能力。

### 2026-12-17　Phase 8.6 公网双扩展与本地 CRX 管理

- 在官方 Chrome 公网 HTTPS 主文档上验证原版 Stylus 和 Dark Reader 的样式与动态主题独立切换。
- 扩展菜单接入 Android 系统文件选择器、上游 CRX3 安装器和 Chrome 内权限确认。支持手动选择同一扩展的新版本，按 Chromium 的权限提升检查决定是否需要重新授权。
- 通过上游管理页实测冷启动、授权、停用、启用、取消移除和确认移除。商店安装和自动更新尚未接入。[真机证据](artifacts/official-chrome-phase86.json)

### 2026-12-17　Phase 8.5 生产版样式编辑与双原包复验

- 在官方 Chrome 生产版交互路径上完成 Stylus 新建、重开修改、停用、启用和删除。Dark Reader 的动态主题在受控浅色页即时切换并通过刷新检查。两份原包同时运行时，样式字间距和动态配色可独立改变。
- 将大脚本分块传输，限制每组原始脚本合计 1 MiB，完整校验后执行。新增 Android 字体列表、普通窗口筛选及按 ID 查询标签，处理宿主连接早于标签桥就绪的情况。
- 增加通用双 CRX3 测试驱动参数、跨块 UTF-8 和异常分块检查。仅对遇到并发上限的弹窗状态读取做有限重试，复测三扩展隔离和旧文档消息拒绝。[真机证据](artifacts/official-chrome-phase85.json)

### 2026-12-17　Phase 8.4 阶段进展

- 官方 Chrome 可用真实标签打开调用扩展自身的前台页面。新增受限的 `tabs.create` 和 `tabs.getCurrent`，保留原生页面、权限检查和发送方校验。
- 原版 Stylus 在公网 HTTPS 主文档完成样式应用与撤销。验收版中用原版编辑器完成新建、保存、重开修改和弹窗删除。
- 分离 CDP 目标附加与已暂停请求的处理。最终构建通过公网、编辑器及三扩展并发复验。新增系统返回、Android 输入法、标签身份与旧文档消息拒绝检查。[复验记录](artifacts/official-chrome-phase84-recheck.json)
- IPC 测试驱动改用单个 JAR 作为 D8 输入，避免 Windows 批处理命令行过长。

### 2026-12-17　普通网页中的隔离脚本和双向消息

- 通过 Chrome 实际提交、主框架和一次性随机值核验文档，为不同扩展创建各自的隔离执行环境。由 Chromium 的清单、权限、资源加载器及消息服务处理匹配、读取和投递。
- 支持同进程框架树的只读查询。同文档导航沿用原执行环境，刷新重新匹配。卸载后旧消息通道失效。
- 原版 Stylus 2.4.18 在两类受控 HTTP 网页上通过生产版冷启动、刷新、停用和再启用检查。另验证未匹配路径保持原样。测试用保存和删除通过验收版中的原版弹窗接口完成，未覆盖完整编辑器。

[网页样式实测](artifacts/official-chrome-stylus-styles.json) · [制品与静态检查](artifacts/phase8-extension-content-static.json)

### 2026-12-16　Phase 8.2 真机通过与首个原版第三方弹窗

- 官方 Chrome 159 真机通过管理页导航 15 项、交互和权限 68 项、签名 CRX3 回归 20 项。修复 release 构建缺失 AX 测试接口、资源加载、选择控制器初始化和运行时销毁顺序问题。
- 加入按鉴权会话隔离的分块 CRX3 传输，保留原生签名校验。接入上游离线 sync 存储、标签消息绑定，以及基于 Chrome 真实对象的只读标签、窗口和单框架查询。
- 原版 Stylus 2.4.18 已验证安装、重启恢复、弹窗复选框状态往返和卸载。该轮未覆盖普通网页效果和扩展上下文菜单。

[真机检查明细](artifacts/official-chrome-g82-159-device.json) · [制品与静态检查](artifacts/phase8-extension-g82-159-static.json) · [Stylus 实测](artifacts/official-chrome-third-party-stylus.json)

### Phase 8.2 — RemotePage 交互边界与宿主合同收口（2026-12-13/14）

- 统一 RemotePage 交互边界：新增 loader 侧 `RemotePageBridge` /
  `RemotePageChannel` / `RemoteInputConnection` / `RemoteTextMirror` /
  `RemoteAccessibilityProvider` 与 `RemotePageTextureView` /
  `RemotePageSurfaceView`；`chrome://extensions` 管理页与 action popup
  共用同一条真实通道。每页只有一个 in-flight 请求，队列上限 24，队满先
  丢弃最旧的 `set_composing_text`、仍满则明确拒绝；运行时 `seq` 快照是
  权威状态，宿主镜像只回答 IME 在主线程上的同步查询。具体 IME 操作名
  放在 `ime_op`，线协议统一为 `ime_command`；宿主 IME 连接关闭不发送
  任何请求（运行时 `close` 仅表示销毁页面）；显式编辑器查询期间抑制
  `created` 事件，消除“查询-建连事件-再查询”的无界回环。
- 文档/会话身份：每个非 same-document 提交递增文档代次，请求提交与响应
  交付两端校验 page/session/document；旧文档的迟到回调、事件与编辑命令
  一律丢弃。导航事件携带运行时 `document_generation`，宿主按值对齐（先
  从响应得知提交不会重复计数）；写请求携带代次，运行时在执行前拒绝陈旧
  代次；每个响应携带权威代次，宿主丢弃旧文档的迟到状态。action popup
  的提交导航同样上报，popup 内换文档不再留下陈旧 IME 镜像。
  pushState/replaceState/reload/同 URL 条目由运行时真实的
  `NavigationHandle` 与 `NavigationEntry` 唯一 id 表达，不以 URL 相等或
  时间窗口充当身份。
- 提交顺序屏障与自愈：`DidFinishNavigation` 在提交回调内同步上报，文档
  代次先于任何后续页面请求推进；已提交导航全部按序上报，移除会丢弃真实
  提交的 epoch 机制。宿主从任意响应看到更高代次时执行与导航事件相同的
  失效路径（关闭连接、清镜像、取消 ActionMode、失效 AX、重查编辑器），
  不会出现旧文档镜像配新代次的写请求；旧文档事件在失效后按代次丢弃。
- IME 细节：批编辑在会话层镜像上游嵌套语义（批内抑制 selection 事件，
  最外层关闭时经真实 `ImeAdapterImpl` 请求新状态）；`commitText("\n")`
  按上游语义改走清空组合区 + 软键盘 Enter；通道关闭/队满时 IME 收到
  `false`，宿主乐观镜像只在请求被接受后更新。
- 真实 IME：运行时 `RemotePagePeer` 使用 `ImeAdapterImpl` /
  `ThreadedInputConnection`；宿主 `InputConnection` 转发
  commitText/setComposingText/finishComposingText/setComposingRegion/
  deleteSurroundingText(InCodePoints)/setSelection/performEditorAction/
  sendKeyEvent/批量编辑/光标更新，`performContextMenuAction` 的
  selectAll/cut/copy/paste 走 `WebContentsImpl`；未实现的完成/纠正/内容
  提交显式返回 false。没有隐藏 `EditText`、逐字符 JS 注入或模拟按键。
- 文本选择：`SelectionPopupControllerImpl` 的真实选区/可编辑状态触发
  平台 `TYPE_FLOATING` ActionMode，本地化菜单项由 `WebContentsImpl`
  执行；管理页与 popup 使用同一实现与坐标（Surface/DIP/缩放/滚动/工具栏
  偏移）。
- 无障碍：运行时 `WebContentsAccessibilityImpl` 的真实 AX 树经 loader
  `AccessibilityNodeProvider` 提供给 TalkBack；provider/root manager 未
  连接时返回 pending，不编造节点；动作按真实 node id 转发。快照有界
  （400 节点、1 s、单 in-flight），内容哈希覆盖文本/描述/角色/flags/
  bounds/actions，编辑与动态 DOM 会发出 `TYPE_WINDOW_CONTENT_CHANGED`。
- 国际化与主题：引擎 bind intent 传递宿主 `Locale` 与 night mode，运行时
  在启动原生栈前应用；上游 WebUI 使用自身资源与译文渲染，loader 不自译。
- 生命周期：popup 关闭释放真实连接与 Surface；管理页 Back 保留运行时
  页面供标签恢复；Binder 断开/运行时死亡返回明确失败（`engine not
  attached` 等），下一次启动重建会话，不重放旧请求。
- 宿主合同：三态身份（SAME/DIFFERENT/UNKNOWN）与 `isStaleAgainst()`
  全面用于运行时会话、连接代次、文档与页面身份；恢复内容库
  `NavigationHandle.didStart/didFinish` 接缝与提交后 factory 判定，
  宿主菜单 reload 路由到运行时页面；`NativePageSemantics` 同形状槽位
  保持 fail-closed。
- 工具与门禁：新增 `tests/ime-driver`（ScriptedIme /
  MenuAccessibilityService / CommandReceiver）与
  `run_g7_interaction.py`；重写 `run_g7_navigation.py`（通过/失败/
  未覆盖三分类）；`HostIntegrationContractTest` 扩充三态身份、陈旧性
  与镜像语义；AGENTS 新增永久门禁 16，`architecture_gates.py` 新增
  `remote_page_interaction_stays_native`。

### Phase 8.1 — 宿主集成合同收敛（2026-12-13）

- 统一宿主上下文合同：新增 `HostTabContext`，跨进程只交换逻辑 ID、代次、
  标签/文档身份、已提交 URL 与运行时会话身份；迟到、过期与重复事件按文档
  身份丢弃，标签 ID 复用由代次区分，不再以 URL 相等代替标签或文档身份。
  宿主导航条目身份新增 `NavigationMirror`：pushState 产生新条目、
  replaceState 原地更新、reload 重绑当前条目、宿主发起的历史遍历复用原
  映射，未提交/被取消的导航不产生条目，固定时间窗口猜测已移除。
- 宿主能力发现严格化：`HostInterfaceResolver` 只接受唯一且经真实制品验证
  的候选；`NativePageSemantics` 对同形状槽位（reload/download/
  notifyHidingWithBack/destroy）拒绝猜测，歧义时明确不可用，其余能力继续
  工作。官方 Chrome 158 没有 5 参 navigation-commit Java 方法，加载器报告
  `entry identity disabled` 并 fail-closed，不以 URL 或首个候选代替。
- 页面桥与注入生命周期：`HostPageBridge` 以 profile+标签+逻辑 ID+代次+
  文档身份校验请求，标签移除时显式撤销注入，`WeakHashMap` value 不再反向
  强引用 key；`ExtensionActionButtons` 与 `ExtensionsMenuBridge` 捕获请求
  文档并在文档切换后丢弃陈旧结果，轮询改为有界退避并随宿主 attach 状态
  暂停。
- 工具栏消费真实 `extensions.pinned_extensions`：运行时 `engine.extension.
  list` 增加 `pinned`/`pinned_index`，安装完成按上游
  `toolbar_actions_model.cc` 的默认固定策略（`extensions.pinned_by_default`
  为 true 且存在 action）固定新扩展；loader 只绘制固定 action，并按 pref
  顺序排序。固定/取消固定经运行时的真实 pref 更新并在菜单操作后立即刷新。
- 验收脚本：G6 扩展菜单脚本更新为移植后的上游菜单（注册表行数与真实
  夹具一致，9/9）；新增 G7 导航验收（管理页承载、运行时条目身份、双管理
  标签独立页面、Back 保留运行时页面、宿主能力 fail-closed，11/11）；G6
  action/badge 在默认固定路径上复验 18/18。生产运行时 APK
  `264f0b58…`（后随 pinned 顺序修复为 `7a181a65…`）、ELF build id
  `2166cdc096e3c30f`，非 debuggable、ACL 仅官方 Chrome；loader release
  663.2 KiB 且与运行时 host pin 一致。
- 永久架构门禁新增五项（AGENTS.md 11–15）：管理页 NativePage、无固定时间
  窗口导航猜测、发现失败不用未验证候选、身份不是 URL、权限 fail-closed；
  `architecture_gates.py` 与 `tests/run_tests.py` 自动执行。

### Added (2026-12-13)

- Machine-readable upstream provenance: `provenance/upstream-provenance.json`
  records repo, pinned commit, original path, git blob id, SHA-256, derivation
  rule and adaptation patch for eight upstream-derived components (49 files).
  `tools/sync/gen_provenance.py --check` fails CI when the manifest is stale.
- Permanent architecture gates in `tools/analysis/architecture_gates.py`,
  wired into `tests/run_tests.py` and CI: stack coverage of every tracked
  upstream modification, no build-script patch application, production safety
  defaults, zero browser-product targets in the runtime GN closure, and current
  provenance.
- Upstream automation: daily `upstream-watch.yml`, manual `upstream-sync.yml`
  (probe before lock write; PR branch only, never `main`), production/acceptance
  `runtime-build.yml`, and weekly `compatibility-matrix.yml`. Supporting tools
  `upstream_watch.py`, `upstream_sync.py`, `run_sync_drills.py` and
  `compatibility_matrix.py` are locally runnable.
- Evidence for the clean-tree reconstruction (333 files byte-identical after
  18 declared patches), upstream drift at Chromium 160, conflict/update
  drills, architecture gates and the compatibility matrix under `artifacts/`.
- Device evidence for the tab-content hosting and deep-link routing under
  `artifacts/phase8-chrome-extensions-tabhost/` (screenshots, filtered logcat,
  README with build hashes).

### Changed

- Patch ownership is explicit: `chromorph-production` now contains only the
  three Thorium patches the runtime closure needs plus four Chromorph patches;
  the full ten-patch Thorium series remains in `chromorph-engine-build` and
  `chromorph-legacy`. A real arm64 build proved the runtime compiles, links and
  packages with the seven browser-product-only Thorium patches absent.
- Build scripts (`build_engine`, `build_extension_apk`,
  `build_extension_runtime`, `build_enginehost_apk`) no longer edit upstream
  files or apply patches. They verify the declared stack before building; the
  only mutating entry is `tools/sync/apply_patches.py`.
- `chrome://extensions` hosting was reworked from a same-window `SurfaceView`
  overlay to the host's real tab lifecycle: the tab navigates to the
  registered `chrome-native://extensions` URL and the runtime's upstream
  `ExtensionsUI` is installed as that tab's `NativePage` through
  `TabDelegateFactory.createNativePage`, with its `WebContents` rendered into
  the page's `TextureView`. Content, address bar, title, navigation entries,
  thumbnails, freeze/revive and destroy are Chrome's own; there is no Activity
  root overlay, no PopupWindow, no z-order override and no second browser.
  Routes the page commits with `history.pushState` are mirrored into the tab's
  real history via `TabImpl.loadUrl` so Back/Forward, session restore and the
  tab switcher follow the page. Device-verified on official Chrome 158:
  cold-start restore of the detail route, detail Back to list, menu Forward,
  Chrome refresh keeping the route, rotation, thumbnails and the restored-tab
  factory seam.
- `native-engine-build.yml` is archived as a reference-only path; production
  artifacts come from `runtime-build.yml` and never bundle EngineHost.

### Fixed

- Native-page Back on the management page: `reload()`, `download()` and
  `notifyHidingWithBack()` share one obfuscated no-arg void shape, and the
  proxy treated all three as refresh. A host Back therefore reloaded the
  runtime page and overwrote the tab history Chrome had just committed, so
  system Back from an extension's detail view exited Chrome instead of
  returning to the list. The refresh is now deferred 200 ms, cancelled by any
  host route change (real Back/Forward), and a recreated proxy keeps the live
  runtime page and steers it to the URL the host committed.
- Tab-switcher thumbnails for the management page are no longer black: the
  page's root view paints the texture's last frame into Chrome's software
  thumbnail canvas (`View.draw`), and the host's thumbnail-provider interface
  is discovered structurally from live host native pages so later proxies
  implement it as well.
- Session-restore tab events no longer starve control requests: the
  `engine.event.broadcast` request class has its own bounded rate window in
  `IpcPeer` instead of sharing the 200 req/s control budget. A 22-tab cold
  start produced zero `request rate exceeded` failures and delivered every
  tab event.
- Restored tabs hook the delegate-factory implementation class read from the
  tab's own factory field and match the create method by signature, covering
  processes where the factory class differs (`vbc`/`pbs`); this removes the
  blank management page after a cold restore.
- Production extension-runtime APK is no longer debuggable: `debuggable_apks`
  is pinned false and the manifest only emits `android:debuggable` for the
  explicit acceptance GN arg. The production ACL contains only
  `com.android.chrome`; the test driver package exists only in the acceptance
  ACL.
- Loader packaging defaults to release and strips `assets/acceptance/**` and
  `AcceptanceHarness`; a static APK gate rejects debuggable or test-bearing
  release output.
- With the management page now persisting while Chrome owns focus, the
  extensions menu's "Manage extension" deep link was swallowed by the idempotent
  `open()` early return. `engine.extensions.page` gained `op=navigate`, backed
  by the real `ChromorphPopup::Navigate` on the same page WebContents (page
  host only, `chrome://extensions` URLs only), so the page's `?id=` route opens
  in place and host Back routes it to the list again.

### Added (earlier phases)

- Phase 8 foundation separates the Android ARM64 `chromorph_extension_runtime`
  target from the full Chromium reference and EngineHost builds. The native
  manifest core uses upstream extension loaders, schema and permissions and
  passes eight on-device checks. The build records GN and Ninja closures,
  native link evidence, ELF identity and artifact hashes.
  [Architecture and reproduction](docs/architecture/phase8-extension-runtime.md)
- Phase 8 G3 builds a Service-only Android APK with no activity or launcher.
  A foreground service boots the Chromium content browser process in-process,
  and JNI creates the real `PrefService`, `BrowserContext`, extension keyed
  services, `ExtensionSystem`, `ExtensionRegistry` and registrar before
  loading an unpacked MV3 sample. The APK passes fifteen static checks covering
  package identity, activity absence, the merged service manifest, arm64
  library packaging, assets, DEX classes, v2 signature, ELF build id, 16 KB
  segment alignment, `JNI_OnLoad`, JNI service methods, absence of Chrome
  product symbols in 744,776 defined symbols, presence of the runtime classes,
  and a 17,763-edge GN closure with zero browser-product targets. Fourteen
  on-device checks pass on Android 16 arm64: install, service start, real
  extension fields, process liveness, Preferences persistence, force-stop
  restart, stable extension id, and persistence across restart.
  [Build manifest](artifacts/phase8-extension-apk-build.json) ·
  [Static evidence](artifacts/phase8-extension-apk-static.json) ·
  [On-device evidence](artifacts/phase8-extension-apk-smoke.json)
- Phase 8 G3 independent semantic review covers extension semantics, APK
  packaging and the content startup chain, with every finding adversarially
  verified. Of 19 findings, one confirmed and four uncertain items are
  recorded as G4 prerequisites (extension host delegate, content
  child-process services, URL scheme sets, compositor initialization); three
  uncertain items are G3 risks exercised by the on-device smoke, and eleven
  are refuted. No additional blocker was confirmed for the minimal G3 load
  path. [Review evidence](artifacts/phase8-extension-semantic-review.json)
- Phase 8 G4 runs real MV3 extension service workers inside the Service-only
  APK. The manifest now carries an app zygote and the upstream native
  sandboxed/privileged child-process services; the javaless renderer installs
  the Chromium extensions renderer client, maps the runtime pak, and routes
  Service Worker lifecycle callbacks into the extensions dispatcher. The
  browser client populates `ProcessMap`, exposes the extension associated
  interfaces (`RendererHost`, `ServiceWorkerHost`, `EventRouter`,
  `WebRequestHost`), indexes declarativeNetRequest static rulesets at install
  time, initializes permissions through a no-policy management client, and
  supplies the webstore delegate. The final APK is 209,203,348 B with a
  175,966,792 B arm64 library (Build ID `31afacfd6fd798c3`); static checks
  pass 15/15 and nineteen on-device checks pass on Android 16 arm64, covering
  worker tracking, `storage.local` persistence across force-stop restart, the
  `g4_static_rules` static ruleset, and stable extension ids. The G3
  minimal-path smoke also passes 14/14 on the same final APK.
  [Build manifest](artifacts/phase8-extension-g4-build.json) ·
  [Static evidence](artifacts/phase8-extension-g4-static.json) ·
  [On-device evidence](artifacts/phase8-extension-g4-smoke.json)
- Phase 8 G4 hardening after an independent adversarial review of the new
  browser seams. The embedder now implements
  `DoesSiteRequireDedicatedProcess`/`IsSuitableHost` so two enabled
  extensions cannot share a renderer and leave `ProcessMap` ambiguous,
  registers the per-frame `LocalFrameHost` associated interface required by
  extension pages, and denies the whole `webstorePrivate` function surface
  with an explicit error because the standalone runtime has neither an
  `IdentityManager` nor a Web Store install flow.
  The rebuilt APK is 209,203,348 B (sha256
  `4fe600adfe1f9ed34c7c77e3799604b6ff8afdf0571dc15648147d5651600772`) with
  a 175,966,792 B arm64 library (Build ID `8a606651b47de771`). Static checks
  pass 15/15, the G4 on-device suite passes 19/19, and the G3 minimal path
  passes 14/14 on the same APK. Multi-extension isolation and extension-page
  API delivery still need G5 fixtures.
  [Build manifest](artifacts/phase8-extension-g4-build.json) ·
  [Static evidence](artifacts/phase8-extension-g4-static.json) ·
  [On-device evidence](artifacts/phase8-extension-g4-smoke.json)
- Phase 8 G5 moves the official-Chrome host bridge onto the production
  `org.chromorph.extension_runtime` service and replays the Phase 7
  acceptance ladder against real upstream objects. The runtime now serves
  `engine.extension.list/get/install/uninstall/enable/disable/reload`,
  `engine.extension.storage`, `engine.extension.action`, event dispatch and
  broadcast, `engine.runtime.message` and `engine.dnr.evaluate`; unpacked
  installs go through `UnpackedInstaller` and
  `ExtensionRegistrar::AddNewOrUpdatedExtension`, and a recorded restore pass
  reloads them before the capability table turns READY. The production APK is
  209,367,267 B (sha256
  `13b606da1c0895771316b6ffc761bd601cc24c4d033f875f6dd58642556ba62e`) with a
  176,032,328 B arm64 library (Build ID `222013caf5d11774`); static checks
  pass 15/15 with zero Chrome product symbols in 759,235 defined symbols and
  zero browser-product targets in a 17,766-edge GN closure. Official Chrome
  passes M2–M9 on the new runtime (19+12+10+12+12+11+5+12+9 = 102 checks)
  plus a new M3b disable-across-restart suite (5 checks), and the production
  ACL refuses the acceptance driver 4/4. Three defects were fixed on the way:
  the empty loader `OnExtensionInstalled` delegate, the missing
  `MessagingDelegate` that made `MessageService::OpenChannelToExtension` crash
  on a null `messaging_delegate_`, and the acceptance WAL parser that dropped
  LevelDB records split across 32 KiB block boundaries. Independent review
  then fixed four more: every asynchronous install/storage operation gets a
  monotonic `operation_id`, and its terminal result is kept in a bounded
  `operation_results` table until the matching waiter reads it, instead of one
  shared, overwrite-prone `last_operation` slot; restore keeps persisted disable reasons by overriding
  `GetDisableReasonsOnInstalled`; message cancel, expiry, eviction and
  `timeout_ms` now close the real `MessageService` channel instead of only
  dropping the pending record; and DNR evaluation derives the extension's real
  `PageAccess` through `WebRequestPermissions::CanExtensionAccessURL` instead
  of forcing host access.
  [Build manifest](artifacts/phase8-extension-g5-build.json) ·
  [Static evidence](artifacts/phase8-extension-g5-static.json) ·
  [Production build](artifacts/phase8-extension-g5-production-build.json) ·
  [Production static evidence](artifacts/phase8-extension-g5-production-static.json) ·
  [M3b disable-across-restart](artifacts/official-chrome-m3-disable-restore.json) ·
  [Production ACL](artifacts/official-chrome-acl-production.json)
- Phase 8 G6 grafts the upstream extensions toolbar entry into official
  Chrome. The loader retries after `Activity.onCreate` on the main looper,
  finds the host strip by its `toolbar_buttons` resource-entry name (no
  obfuscated class or field is named), and appends an `ImageButton` using the
  upstream M159 `chrome_extension` vector. Tapping it opens an extensions menu
  ported from the M159 `extensions_menu` layout structure; rows come from
  `engine.extension.list` over the authenticated IPC session, not from a local
  model. Each row's switch drives the existing
  `engine.extension.enable/disable` and both success and failure re-read the
  real registry, so a failed toggle snaps back instead of keeping a lie.
  Module resources are resolved through the module's own package context:
  resolving module ids against the host had crashed Chrome with
  `Resources$NotFoundException` on the first injection attempt. Twelve
  on-device checks pass (injection, engine session, registry probe,
  accessibility reachability, menu open, row count equals the registry count,
  menu text in the host, screenshot, switch visible, disable applied, refresh
  count 3 to 2, re-enable restored), and M2 still passes 19/19.
  [G6 evidence](artifacts/official-chrome-g6-extensions-ui.json) ·
  [screenshot](artifacts/official-chrome-g6-extensions-ui.png)
- Phase 8 G6 also wires real extension actions into the toolbar. The M159
  upstream `extension_action_api` is ported to `engine/extension_apk/` and
  registered by `ChromorphActionAPIProvider` for `action`, `browserAction` and
  `pageAction`; `engine.extension.action op=get` returns the live
  `ExtensionAction` badge/title/popup state plus a PNG produced by
  `ExtensionActionIconFactory`, and `op=click` dispatches
  `action.onClicked` through `EventRouter`. The loader appends up to four
  action buttons after the menu entry and polls them every three seconds.
  Concurrent bind clients exposed a real defect: Android calls `onBind` once
  per service instance, so the loader's registration was rejected after the
  acceptance driver had connected. `EngineIpcService.RouterBinder` now routes
  by `Binder.getCallingUid()` to an independent `EngineBinder`/`IpcPeer`
  session per UID and re-runs the ACL on every registration. Unregister is
  matched by the callback binder supplied at registration, so a replaced
  client's teardown cannot clear the newer session for the same UID. The action-badge
  suite passes 17/17 (pre-clean of same-name fixtures, install, real icon and
  `G6` badge, accessibility reachability, click, runtime badge `G6+`, worker
  click record, host refresh, uninstall), and M2 still passes 19/19.
  [G6 action evidence](artifacts/official-chrome-g6-action-badge.json) ·
  [screenshot](artifacts/official-chrome-g6-action-badge.png)
- Phase 8 G8 installs and runs signed CRX3 packages through the production
  runtime. `engine.extension.install` accepts a staged CRX3 file and invokes
  upstream `CrxInstaller::CreateSilent` through the settings-page off-store
  path, so CRX3 parsing, RSA signature verification and extension-id
  derivation stay in upstream code. `SandboxedUnpacker` unzips in the utility
  process, which now registers `unzip::UnzipperImpl` through the new
  `ChromorphContentUtilityClient` and ships `components_strings`. Installs
  land in `Extensions/<id>/<version>` with `kInternal` location; the runtime
  commits Preferences before publishing the install result, so a force-stop
  restart rebuilds the extension through `RestoreInstalledCrx` (falling back
  to the on-disk `manifest.json` and using `Extension::Create`). Uninstall,
  enable and disable also commit Preferences. Sandbox failures now report
  `CrxInstallError::sandbox_failure_detail()` instead of the non-sandbox
  `detail()`. The acceptance APK is 209,957,091 B (sha256
  `9b3980206b579f0fe4f4fedb6580100dd83f97f7739b603e34747368d210f2f8`) with a
  176,425,544 B arm64 library (Build ID `cbeff15d544bee5c`); static checks
  pass 15/15 (761,252 defined symbols, zero Chrome product-class hits, 17,771
  GN dependency edges over 15,965 targets, zero browser product targets) and
  the G8 on-device suite passes 19/19, covering signed install,
  registry identity, a real MV3 service-worker external-message answer,
  `storage.local`, tampered-signature refusal typed as
  `CRX_SIGNATURE_VERIFICATION_FAILED` with `sandbox_failure_detail=18`,
  restart restoration and uninstall. The same build re-passes M2–M9
  (102/102) plus M3b (5/5) and the G6 action/badge suite (17/17); the
  production APK (sha256
  `4cecb5753ca11b1e440f998f7bd4ac61fdaeef973bfeaa961f880d8c22e17f6d`) passes
  static checks 15/15, the production ACL refuses the driver 4/4 and M9 passes
  9/9 on the production APK.
  [Build manifest](artifacts/phase8-extension-g8-build.json) ·
  [Static evidence](artifacts/phase8-extension-g8-static.json) ·
  [On-device evidence](artifacts/phase8-extension-g8-crx-install.json) ·
  [Production static](artifacts/phase8-extension-g8-production-static.json) ·
  [Production M9](artifacts/phase8-extension-g8-production-m9.json)
- Phase 8 G7 opens real extension action popups inside official Chrome.
  The runtime creates a genuine `content::WebContents` for the manifest
  `default_popup`, hosts it on a runtime-owned `ui::WindowAndroid`, and renders
  it through upstream `content::Compositor` and `cc::slim` layers into an
  `android.view.Surface` supplied by the host. Auto-resize mirrors upstream
  `ExtensionActionPopupContents` (25–800×600 via `EnableAutoResize` and
  `ResizeDueToAutoResize`); `CloseContents`, `DidFinishLoad` and
  `WebContentsDestroyed` are implemented, and new-window requests are refused
  rather than dropped. Host-side `ExtensionPopupWindow` ports the upstream
  `ExtensionActionPopup` lifecycle: anchored to the action button, shown only
  after `onLoaded`, capped to the decor, 25 dp initial size, dismissed by
  outside touch, Back/Escape, a second action tap or `window.close()`, with a
  20 s load timeout. Touch/key events cross the authenticated Binder session
  (`CODE_ATTACH_SURFACE`, `CODE_POPUP_INPUT`) and are injected through the
  runtime's real `EventForwarder`; no WebView and no local page copy exist.
  The popup URL comes from the real `ExtensionActionManager` and must be
  `chrome-extension://<id>/...`. Using a minimal `FrameLayout` plus upstream's
  `EmptyInternalAccessDelegate` instead of `ContentView` keeps the
  embedder_support/optimization_guide JNI closure out of the runtime APK, and
  the popup request no longer goes through the generic `requireId` check that
  had rejected every `state`/`close` before it reached the controller. A new
  `action-popup` fixture records its own `opens`, `clicks`, `grows` and
  `closes` in `chrome.storage.local`; the on-device suite passes 9/9
  (`has_popup` and URL, rendered screenshot, `opens=2`, two forwarded taps
  with `clicks=2`, GROW resize, CLOSE/window.close dismissal, storage readback
  and uninstall). Static checks pass 15/15: APK 210,466,339 B (sha256
  `7a2df99972b622663990f3ac24a08b96d253b282ea49b4715b5c13c27381dc6e`),
  Build ID `4754737fd66f3784`, zero Chrome product-class hits among 761,356
  defined symbols, and 17,810 GN edges over 16,004 unique targets with zero
  browser product targets. The management WebUI/developerPrivate, content
  script isolated world, IME/accessibility for Surface content, CWS install UI
  and third-party extension acceptance remain open.
  [G7 evidence](artifacts/phase8-extension-g7-popup.json) ·
  [Static evidence](artifacts/phase8-extension-g7-popup-static.json) ·
  [Rendered popup](artifacts/g7-popup-render.png)
- Phase 8 G7 also fits toolbar actions to the official host width. The loader
  no longer injects a fixed four buttons: it sums the measured widths of the
  host `toolbar_buttons` children (skipping GONE stubs and its own views),
  reserves a minimum omnibox width, and divides the remainder by the host's
  `toolbar_button_width`, mirroring upstream
  `ExtensionActionListMediator.fitActionsWithinWidth`. `engine.extension.list`
  now exposes `has_action`/`has_popup` from the real
  `ExtensionActionManager::GetExtensionAction`, so only extensions with a
  manifest action are queried and menu rows know how to execute it. Actions
  that do not fit stay in the extensions menu: a row with a popup opens the
  same runtime popup anchored to its inline button (or the extensions entry
  when hidden), and an observer row dispatches the real `action.onClicked`.
  With four fixture actions on the 1440 px device the toolbar reports
  `capacity=1 hidden=3`; the URL bar keeps 345 px, home/+/entry/action/tab
  switcher/menu are contiguous and non-overlapping, the menu popup renders,
  grows and closes, and the menu observer click returns `ok=true`.
  [Overflow evidence](artifacts/phase8-extension-g7-toolbar-overflow.json) ·
  [Toolbar](artifacts/g7-toolbar-overflow.png) ·
  [Menu](artifacts/g7-extensions-overflow-menu.png)
- Phase 8 G7 grafts a chrome://extensions entry into the unmodified official
  Chrome. A tab navigated to `chrome://extensions/` commits an
  `ERR_INVALID_URL` page, so the loader keeps Chrome's own navigation (the
  omnibox and tab history retain the real URL), observes the active tab URL
  through the JNI-locked `TabImpl.getUrl()` surface, and paints the runtime's
  real upstream Thorium M159 management page (real `ExtensionRegistry` and
  `developerPrivate`) over the tab's content area below Chrome's toolbar. No
  second browser, WebView, or hand-drawn management UI is involved.
  `HostTabBridge` resolves `TabImpl.loadUrl` by shape (a single parameter
  whose simple name is `LoadUrlParams`; Chrome 158 keeps the `(String,int)`,
  `(GURL)`, and `(int,GURL)` constructors), so the extensions menu's "Manage
  extensions" performs a real host navigation and "Manage this extension"
  deep-links `chrome://extensions/?id=<id>` into the page's own details view;
  the loader's self-drawn details sheet is gone. The page window is placed
  from the feature-matched `control_container`/`toolbar_container` bounds,
  retries while the engine Binder session attaches, deduplicates in-flight
  opens (a late result is closed when the host tab has left the page), and
  reopens when a tab returns to the same `chrome://extensions` URL. Back is
  attributed through the page window's own `OnBackInvokedCallback`; focus
  loss to a Chrome menu only hides the overlay and never rewrites Chrome's
  URL or history. Four on-device flows pass (manual omnibox entry, back,
  menu entry, `?id=` deep link) plus two regression checks (tab return,
  focus loss); screenshots and logs are in
  [artifacts/phase8-chrome-extensions-entry](artifacts/phase8-chrome-extensions-entry/README.md).
- Initial public source release under GPL-3.0-or-later.
- Phase 6 capability framework: evidence-backed `CapabilityRegistry` (no
  AVAILABLE without validation, no provider stealing a validated contract),
  `CapabilityResolver`/`ProviderSelector`/`CompatibilityReport`, five-layer
  provider types, complete `HostIdentity` (package, signer, versions, actual
  process ABI, base/split APK SHA-256, native build id, schema/resolver
  versions), `HostSession` generations and `HostObjectRegistry` logical ids.
- Production IPC: strict framed wire (`CEMI`, protocol 1, JSON, 256 KiB cap),
  handshake with identity/build/capability negotiation, request correlation,
  timeout/CANCEL, inbound/outbound backpressure, rate limiting, default-deny
  subscriptions, resume tokens, and typed error codes. Android transport is a
  `Binder` subclass with three plain transactions plus a delivery callback; no
  AIDL.
- Independent engine host app `org.cem.enginehost` with its Binder service,
  `EngineRuntime` seam and `AbsentEngineRuntime`. The host advertises only what
  it can observe: health DEGRADED and `runtime_state=UNAVAILABLE` when the
  engine is absent, every extension/DNR/event capability UNSUPPORTED, and
  extension calls fail `NOT_AVAILABLE`.
- `tools/build/build_engine_host.py` builds the host APK, generates the
  module's `assets/engine/host.properties` pin (package, action, signer,
  engine build id, protocol), and embeds a caller ACL from repeatable
  `--allow-host PACKAGE=SHA256` arguments. `build_module.py` gained
  `--engine-host-pin`; without a pin the module does not bind.
- `HostAttachment` production path: resolves the host artifact on a private
  background thread, registers providers, writes
  `files/cem/compatibility.json` atomically, and connects the engine only when
  the pinned package/signer and a complete host identity agree.
- Phase 7 productive engine host: a full Chromium 159 APK
  (`org.cem.enginehost`) whose `NativeEngineRuntime` starts the real browser
  process, attaches the regular `Profile`, and reads the live
  `extensions::ExtensionRegistry` through a jni_zero bridge.
  `engine.health`, `engine.capabilities`, `engine.runtime_state`,
  `engine.extension.list` and `engine.extension.get` become AVAILABLE only
  when the registry actually answered; management/storage/action/event/DNR
  stay UNSUPPORTED.
- `tools/build/build_enginehost_apk.py` and
  `tools/build/apply_enginehost_patch.py` build the engine host APK from the
  pinned Chromium tree and wire its Java sources, JNI bridge, caller ACL
  asset, conditionally-declared IPC service and R8 keep rules into the build.
  Every insertion is marker-delimited and `--check`/`--revert`-able.
- `tests/official-chrome-acceptance/run_m2_attachment.py` restarts official
  Chrome over adb and asserts the five engine capabilities, the live registry
  probe, handshake ordering and the compatibility report; evidence is
  `artifacts/official-chrome-m2.json` plus the filtered logcat.
- Phase 7 M3 (engine side): `engine.extension.install`/`uninstall`/
  `enable`/`disable`/`reload` now run Chromium's real
  `ExtensionRegistrar` and `UnpackedInstaller` on the engine host's own
  profile and become AVAILABLE only when the extension system is READY.
  Installs are recorded inside the profile and reloaded after a process
  restart (`status.unpacked_restores_in_progress` reports the asynchronous
  reloads); uninstall drops the record and only deletes directories under the
  engine's own `cem/extension-staging/`. The Java runtime accepts a base64
  zip or an existing directory, with entry-count, total-size and path-escape
  caps. Device acceptance passed on 2026-12-11 with a test-only ACL build
  (`cem_enginehost_acceptance=true` admits the self-contained
  `dev.cem.ipcdriver`); the acceptance ACL asset and switch are excluded
  from release products. Immediately afterwards the productive ACL was
  restored, the host rebuilt and reinstalled, and the driver was proven
  refused at callback registration with a `denied uid` audit line
  (`artifacts/official-chrome-acl-production.json`).
- `tests/ipc-driver/` builds the non-exported, input-free M3 acceptance
  client from the loader's real framed-protocol classes;
  `tests/official-chrome-acceptance/run_m3_management.py` drives it and
  asserts install, restart restoration, disable/enable/reload/uninstall
  transitions, NOT_FOUND and the capability rows.
- Phase 7 M4–M9 acceptance on official Chrome 158.0.8127.107:
  - M4: `engine.extension.storage` (`get/set/keys/remove`),
    `engine.extension.action`, `engine.event.dispatch` and
    `engine.dnr.evaluate` verified against the real
    `StorageFrontend`, `EventRouter` and `CompositeMatcher`;
  - M5: `host.browser_process`, `webcontents.is_destroyed`,
    `webcontents.is_incognito`, `tabs.model_list`, `tabs.model_active` and
    `profile.regular` become AVAILABLE from live host objects;
  - M6: real `tabs` lifecycle events from official Chrome reach a real MV3
    service worker (created/activated/updated/removed, resync without
    duplicates, incognito withheld, stable host↔logical identity);
  - M7: `cdp.browser` / `cdp.target` AVAILABLE through an in-process
    `chrome_devtools_remote` WebSocket (`Browser.getVersion`,
    `Target.getTargets`);
  - M8: `DnrFetchExecutor` applies the engine's real DNR decisions to
    official Chrome loopback traffic through CDP Fetch — block
    (`ERR_BLOCKED_BY_CLIENT`), priority allow, redirect, no-match;
  - M9: an authorized page calls the engine MV3 worker through
    `runtime.onMessageExternal` over a native-app `MessageService` channel
    and receives its answer; a page without the host permission gets
    neither the bridge nor a worker record.

  Evidence: `artifacts/official-chrome-m4.json`,
  `-m4-capabilities.json`, `-m5-host-capabilities.json`,
  `-m6-tabs.json`, `-m7-cdp.json`, `-m8-dnr.json`,
  `-m9-page-bridge.json` and the matching logcat files.

### Changed

- `IpcPeer` now writes frames from a single per-connection writer thread
  instead of calling the transport while holding the peer lock. The lock
  only orders the outbound queue; `transport.send` (a synchronous Binder
  transaction) runs with no lock held, so a slow or busy peer can no longer
  stall the frame-delivery path behind it. A bounded queue drops with a
  counted warning instead of growing without limit, and `close()` flushes
  the frames that explain the close for at most 500 ms. `flushOutbound` is
  the explicit test hook the JVM suites use to keep frame order observable.
- `DnrFetchExecutor` treats browser contexts by membership in
  `Target.getBrowserContexts` rather than "non-empty `browserContextId`":
  Android Chrome puts a non-empty context id on regular tabs too. Targets in
  an explicitly created (incognito) context are still never attached.
- DNR decision evaluation skips an extension that answers `NO_RULESETS` and
  continues with the next enabled extension; the target page is attached
  after `Target.setDiscoverTargets` settles (up to 5 s) so a cold browser's
  empty first `Target.getTargets` no longer produces an `attached 0` ready
  line.
- `HostPageBridge` authorization refresh uses a 10 s list timeout, advances
  its cache timestamp only on success, and backs off 3 s on failure; the
  message reply window is 16 s with a 15 s worker deadline.
- The module no longer loads `libcem_engine.so` into the official Chrome
  process. `BrowserProcessHook` starts the attachment pipeline instead;
  engine capabilities come only from a real IPC session.
- IPC handshake ordering: the server commits the session before sending
  `HELLO_ACK`, and the loader performs its post-handshake health round trip
  on the attachment thread instead of the Binder delivery thread. The
  previous order left two synchronous Binder transactions waiting on each
  other until the request timed out.
- Host identity fails closed: `ProcessAbi` uses `Process.is64Bit()` with the
  matching supported-ABI list, APK digest failures are recorded and make the
  identity incomplete, and `HostInterfaceManifest.matches()` requires a
  complete identity plus both native build ids to be non-null and equal.
- `engine/BUILD.gn` derives the Chromium version and commit at `gn gen` time
  from `//chrome/VERSION` and `//build/util/LASTCHANGE`
  (`engine/gen_identity.py`); missing or malformed inputs fail the build
  instead of falling back to `159.0.8154.58`/`dddaafb3…`.
- `cem_profile_create` now returns `CEM_ERR_WRONG_THREAD` off the browser UI
  thread and advances `EXTENSION_SYSTEM_READY` only after the bound profile
  yields a live `ExtensionSystem` and `ExtensionRegistry`; a non-null
  `ExtensionsBrowserClient` is no longer treated as readiness.

### Fixed

- G3 on-device startup. `NativeStart` waited for the Preferences write with a
  nested `base::RunLoop().Run()`, which is `NOTREACHED` on Android because the
  UI thread is driven by the Java Looper; the write is now asynchronous and a
  generation counter prevents a stopped run from republishing `ready`. The APK
  also switched from the child-process-only `content_main_dex_java` to the
  browser-process `content_java` closure, added the variations JNI
  implementation it requires, and removed the Google Play Services
  `GoogleApiActivity` that closure contributes so the manifest stays
  Service-only. The smoke harness now reads Chromium's nested
  `extensions.settings` Preferences instead of a flat dotted key. All fourteen
  on-device checks pass.
- Cross-process deadlock between the loader and the engine host. Both sides
  called the other's synchronous Binder endpoint while holding their own
  IPC lock; the delivery callback needed that same lock, so the two
  transactions waited on each other forever. The first symptom was
  `engine.runtime.message` never leaving the loader, with every other IPC
  caller (authorization refresh, DNR warm-up, tab events) blocked behind the
  lock. Fixed by the outbound-writer change above; verified by the full M9
  round trip and by updated JVM tests.
- `profile.regular` never became visible because `Class.forName` was given
  JNI descriptors (`Lorg/...;`) instead of binary class names.
- `host.browser_process` resolution: the startup accessor is renamed by R8;
  it is now resolved by name first, then by the unique no-argument boolean
  method shape (excluding `shouldStartGpuProcessOnBrowserStartup`), with a
  one-time structured diagnostic that includes the method shape dump.
- Acceptance bookkeeping: M6 identity checks allow a host tab id to bind a
  new logical id only after its previous binding was observed removed;
  Chrome reuses numeric tab ids. M6 closes a single tab through the tab
  switcher card (content-desc `关闭"<title>"标签页`) because `KEYCODE_BACK`
  exits Chrome and destroys every tab. M9's negative-origin check matches
  the injection log line instead of any `for http://127.0.0.1:8138`
  substring (which DNR evaluation logs also contain).
- `run_m9_page_bridge.py` no longer emits a `SyntaxWarning` from `\d` in
  the JavaScript retry regex.
- CI on Windows: the engine-ladder behaviour probe no longer includes the
  host C++ standard library. A runner pairing an older clang with a newer
  MSVC STL fails with STL1000 before the probe is parsed; the probe now uses
  a minimal self-contained `std::string`/`std::mutex` shim that implements
  exactly what the two extracted functions call.
- CI artifact gate: curated evidence directly under `artifacts/` may now be
  `.json`, `.md`, or `.txt`. The previously tracked device logcat files were
  rejected even though they are the intended evidence; nested paths and
  `upstream/` remain blocked.
- Engine host IPC service now declares the pinned action
  (`org.cem.enginehost.IPC`) as an intent filter. Without it the system
  reported `Unable to start service Intent … not found` and `bindService`
  returned false before any authorization ran; the real device handshake now
  completes. The filter grants nothing: authorization remains the
  per-transaction UID → package → certificate ACL.
- After a successful engine handshake the compatibility report now records the
  real `HostSession` (session id and generation from HELLO_ACK, engine build
  id and protocol from the pin). Previously it wrote the capability map's
  `toString()` into `engine_build_id` and left `session` null.
- `HostDex` distinguishes overloads by the exact caller signature, returns
  AMBIGUOUS when caller sites disagree, and refuses truncated/unknown
  instruction streams instead of guessing a switch number.
- Engine host authorization now matches the real caller: the injected module
  runs under the browser's UID, so the service uses a per-transaction
  UID → package → certificate SHA-256 ACL rather than a manifest permission
  granted to `org.cem.loader`. An empty or malformed ACL denies every caller.
- LSPosed module that identifies the host, probes its capabilities, selects an
  adapter, and installs lifecycle hooks. Attaches to official Chrome packages
  only, and refuses to claim capability it has not measured.
- Native loader and host probe. Host access goes through the host's own
  registered JNI entries: the VM resolves and calls the method, its registered
  function pointer is read from the `ArtMethod`, that pointer is checked
  against the host's executable mapping, and the direct call must agree with
  the VM-mediated result.
- Cross-version measurement: `WebContentsImpl.isIncognito` resolves under the
  same name, through `J/N.ZJ` switch 133, with the same `ArtMethod` word
  index on Chrome 157.0.8103.78 and 158.0.8127.107. Both return `0` for a
  regular tab and `1` for an incognito tab, matching the Java API.
- Build and analysis tooling with no third-party Python dependencies: patch
  stack generation and verified application, export/JNI/mangling contract
  checks, extension-closure classification, and host capability matrices.
- Test suite that fails rather than skips silently: optional inputs are
  reported as explicit `SKIP` with a reason, and `--strict` turns them into
  failures on a machine that can run them.
- Native engine built from pinned Chromium 159.0.8154.58 plus the
  `cem-minimal-extensions` stack (10 patches): `libcem_engine.so`,
  120,719,944 B, 25 C ABI exports, build-id
  `faaf06e5233755167e0d4b540a7ffadaf39f2735`. See `docs/STATUS.md` §7.
- Engine rebuilt 2026-12-08 with the initialisation ladder: 27 C ABI exports,
  sha256 `dd0177ca…577ba`, manifest `engine/manifest.properties`. The module
  APK is packaged with it and the bundled bytes match the manifest exactly.
- Reference-runtime APK configuration and acceptance driver
  (`engine/configs/cem_reference_apk.args.gn`,
  `tests/reference-acceptance/`): `chrome_public_apk` under package
  `org.cem.reference`, non-official, `android_custom_env` so the APK is
  `android:debuggable` and the flags file can be written with `run-as` rather
  than root. At that point the driver stopped at the Seeded level and stated
  what it did not prove; it was later extended to Registered and Running (see
  the level-gated acceptance entry below).
- `tools/build/verify_reference_runtime_chain.py`: asserts the upstream facts
  the acceptance run rests on (`--load-extension` is still consumed, the
  Google-branding gate cannot fire for these args, `kEnableExtensionsAndroid`
  is still the runtime gate, the fixture is MV3 with content scripts, the
  first-run gate exists and the script disables it), so a future upstream
  change cannot leave a passing run measuring nothing.
- The reference runtime APK is built: `Thorium_Public_arm64.apk`,
  373,245,989 B, sha256 `414e30f4…c3ad`, package `org.cem.reference`, version
  159.0.8154.58, `android:debuggable=true`, fixture assets present at
  `assets/cem-reference/extensions/hello/`, and the bootstrap string present
  in `classes.dex`. This is the host the acceptance run needs; install and
  device evidence are recorded separately.
- The reference acceptance run reaches the **Seeded** level on a real device
  (2026-12-09): `run-as` writes the two-line flags file, a cold start brings
  `ChromeTabbedActivity` up, and `cr_CEM` logs
  "reference runtime bootstrap: 3 switch(es) appended" -- the two flags plus
  one `--load-extension` for the fixture, which is extracted from the APK
  assets into `files/cem/extensions/hello/`. Registry membership and content
  script execution are **not** claimed by this level. Raw log in
  `artifacts/reference-acceptance-logcat.txt`, written by `adb logcat`.
- Three acceptance-script defects fixed after measuring them on the device,
  each of which made a working build look broken or a broken one look fine:
  the logcat tag is `cr_CEM` (`org.chromium.base.Log` prefixes `cr_`), so the
  old filter matched nothing; `run-as` must write through the real
  `/data/data/<pkg>` path because the `runas_app` domain gets EACCES through
  the `/data/user/0` symlink; and the bootstrap only runs once per process, so
  the launch must `am force-stop` first or a cleared logcat hides it.
- Engine smoke result on a real Android process (2026-12-08, assertion-based
  harness, 21 checks, 0 failures): all 27 exports resolve; the state ladder
  reads `library_loaded` before init, exactly `cem_initialized` after it, and
  back to `library_loaded` after shutdown; `bind(NULL)` really clears a prior
  binding; `filesDir` `dlopen` succeeds at targetSdk 36. Raw log in
  `artifacts/engine-smoke-logcat.txt`.
- Prebuilt-artifact management: `artifacts.lock` records identity and
  measured facts, `verify-artifacts` is an executable `exact`-grade gate for
  engine inputs, and `binary-diff` reproduces the cross-build comparisons
  (see `docs/ARTIFACTS.md`).
- Runtime JNI Zero switch resolution in the module: `HostDex` reads the
  installed `classes*.dex`, matching the callee's declaring class and the
  register passed to `invoke-static`, so no switch number is hard-coded.
  Correct decoding of `const/4` (11n) vs `const/high16` (21h) and of the 35c
  and 3rc invoke argument-count fields, covered by a synthetic-dex regression
  suite plus four real APKs.
- Engine manifest (`EngineManifest`): the module pins the bundled engine's
  SHA-256, size, ABI, build id and Chromium tag, verifies the extracted bytes
  before any `dlopen`, and replaces a stale staged copy atomically. Tamper,
  truncation and path-traversal cases are exercised on the JVM by
  `tests/EngineManifestTest.java`.
- Engine initialisation ladder (`cem_engine_state`, `cem_engine_get_state`,
  `cem_engine_state_name`): a rung is advanced only where the condition is
  observed — init stops at `cem_initialized`, profile binding observes
  `extension_system_ready`, a non-empty registry observes
  `extension_registered`, and `extension_running` is never claimed without a
  host signal. Compiled and asserted by `tools/build/verify_engine_ladder.py`.
- Reproducible engine smoke host in `tests/engine-smoke/`: the C harness now
  asserts (and the Java activity exits non-zero on failure) instead of only
  printing, its export list is generated from `engine/exports/cem_engine.map`,
  it proves `bind(NULL)` clears a prior binding, and it copies the engine into
  `filesDir` and `dlopen`s it to test the staging design at `targetSdk 36`.
  The build signs with the same debug key as the module and aligns for 16 KB
  pages.
- Reference-runtime bootstrap patch (`tools/build/apply_reference_runtime_patch.py`
  + `tools/build/stage_reference_extension.py`): seeds the command line from
  the app's private directory after `initCommandLine` (via
  `appendSwitchesAndArguments`), extracts the acceptance fixture from APK
  assets, and adds `--load-extension` per extension, with the fixture packaged
  through `android_assets` and `renaming_sources`. It refuses to run unless
  Thorium's `android-extensions-support.patch` (which defines
  `kEnableExtensionsAndroid`) is already applied.
- Reference runtime APK configuration (`engine/configs/cem_reference_apk.args.gn`)
  and device driver (`tests/reference-acceptance/run_acceptance.py`): a
  separately-packaged (`org.cem.reference`) Chromium that can be installed
  beside official Chrome. The driver installs it, writes the
  `--enable-features=EnableExtensionsAndroid` flags file over `run-as` (no
  root), launches it, and reads the bootstrap line from logcat. It refuses to
  install an APK whose manifest lacks `android:debuggable`, because the
  non-root route depends on it and that is a property of the built artifact,
  not of the args one believes were passed. The driver distinguishes "seeded
  `--load-extension`" from "content script executed" and never conflates them.
- `tools/build/verify_reference_runtime_chain.py`: turns the four upstream
  facts the acceptance run rests on into assertions — `--load-extension` is
  still consumed, the Google-branding gate cannot fire for this build,
  `kEnableExtensionsAndroid` still defaults off and is still consulted by
  `AreExtensionsDisabled`, and the fixture is MV3 with content scripts.
- Level-gated reference acceptance (`tests/reference-acceptance/run_acceptance.py`
  with `cdp.py`): Seeded, Registered and Running are strict supersets, an
  unachieved requested level exits non-zero, and an empty level never passes.
  Observations come from the browser's own DevTools socket (with an
  `Android-Package` identity check before attaching), not log matching. The
  run collects registry snapshots, bootstrap logcat, Chromium log and full
  logcat tail per run; writes a report plus a compact committable summary;
  and covers repeat navigation, warm start, cold restart, disable/re-enable
  and uninstall through Chromium's native consent dialog. On 2026-12-09 the
  run reached **Running** (45/45 required checks plus one informational check)
  against the reference APK
  built from this tree — real registry membership, isolated-world content
  script execution, `chrome.runtime.sendMessage` echo from the MV3 service
  worker, `chrome.storage.local` round-trip, SW target and listeners.
- Runtime PoCs for DNR and `chrome.tabs` (`tests/reference-acceptance/run_engine_pocs.py`,
  fixtures under `tests/fixtures/extensions/`): static DNR block/allow/redirect
  rules exercised against a real page with a disable control proving the block
  comes from the extension; tab created/activated/updated/removed events
  recorded by an MV3 service worker with matching created/removed tab id.
  Summaries are committed; raw runs stay under the ignored evidence directory.
- `docs/ENGINE_CAPABILITY_MATRIX.md`: per-capability source classification
  (engine-only / host-state-sync / host-action / host-network / host-renderer /
  host-lacks) for storage, messaging, action, menus, notifications, MV3 SW
  lifecycle, DNR, tabs/windows/scripting/webNavigation, Web Store and
  `chrome://extensions`, with M159 file:line evidence and a clear split between
  source-level findings and what actually ran on the device.
- `docs/architecture/engine-host-graft.md`: Plan B boundary rules — two
  runtimes, no C++ pointers across them, capability split, the CDP Fetch seam
  and its session constraints, state-ladder separation, and security
  invariants. It states explicitly that the production IPC and the official
  Chrome graft are not implemented.
- `tests/run_tests.py` now exercises the acceptance contracts: canonical-path
  extension id derivation, marker parsing, reporter level gating (an empty
  level cannot pass; a failed registered check stops at seeded), and the
  fixture messaging contract (`sendMessage` callback, no second `onMessage`).

### Fixed

- The negative no-marker checks no longer accept a navigation that produced
  nothing as proof the extension did not run. `run_navigation` now records a
  positive load signal independent of the extension
  (`document.readyState === 'complete'` plus the page's own nonce stamped in
  `#status`), and `negative.disabled_no_marker` /
  `negative.uninstalled_no_marker` require it, so a dead loopback server, a
  dropped `adb reverse` or a renderer error page fails the check instead of
  passing it. `tests/run_tests.py` asserts the contract (`page_loaded`
  defaults False; both checks reference it). Verified by re-running the full
  acceptance on the same device (run `20261209T165330Z-412ca5`).
- `read_command_line()` returned the first line containing either
  `--load-extension=` or `--enable-features=`, so on a word-wrapped
  `chrome://version` it answered with the feature switch and its own
  whole-body fallback never ran; `registered.load_extension_switch` then
  reported a switch as absent that was present. It now searches the body for
  `--load-extension=` first, falls back to `--enable-features=` only when the
  switch is genuinely absent, and records a note when the page did not
  render. Covered by an offline two-line-body regression.
- `--summary-json` on an environment failure (no device, missing APK,
  package not installed) now writes an explicit `result=environment` summary
  instead of leaving the previous run's file in place, where it would read as
  this run's verdict.
- Patch-stack application is now idempotent. GNU patch as a fallback is not
  atomic: re-running `--apply` on a tree where a patch is already present but
  a later patch rewrote its context re-inserted the hunks, duplicating a
  function definition and leaving 277 `.rej` files on a real checkout. Every
  write is now preceded by a non-destructive reverse check and an added-line
  content check (allowing lines a later patch deliberately removed), and the
  GNU patch fallback runs only after a successful `--dry-run`, with `.rej` /
  `.orig` suppressed. Covered by a network-free regression test.
- Reference-runtime GN asset target no longer guards its import with a
  nonexistent function. GN 2616 has neither `exists()` nor `file_exists()`
  (`gn help` says "No help" for both), so `gn gen` failed with
  "Unknown function". The staging tool now always writes the `.gni` (empty
  lists when nothing is staged) and the import is unconditional; empty
  `renaming_sources` yields an empty group, so the dependency stays valid.
- Reference-runtime linking no longer fails with `mold: error: unknown command
  line option: -z force-bti`. Chromium defaults `use_mold = true` for
  non-official Linux Android arm64 builds, while the `lld_branch_target_hardening`
  config emits lld's `-z force-bti` based on `use_lld` alone; mold 2.41.0 warns
  about the flag, and `-Wl,--fatal-warnings` turns that warning into a link
  failure. The args set `use_mold = false`, which restores lld and keeps BTI
  hardening; no compile flag changes, so already-built objects are reused.
  Turning BTI off with `arm_control_flow_integrity = "none"` would have hidden
  the problem by weakening the artifact, and was rejected.
- Non-official Android builds no longer fail `gn gen` with "Unresolved
  dependencies". `chrome/android/expectations/expectations.gni` computes
  `enable_manifest_verification` without the `is_official_build` term its
  neighbouring `enable_libs_and_assets_verification` has, so a non-official
  arm64 stable build asked `validate_expectations` for manifest targets that
  only the official bundle path creates. `build_engine.py` adds the missing
  term idempotently (marker-guarded, exact match, warns instead of guessing
  if the formula changes); it is a no-op for official builds. The reference
  APK could not have matched Google's expected manifests anyway -- different
  package name and `android:debuggable`.
- The reference acceptance run no longer reports Seeded from a log line that
  proves nothing. On a fresh install the first-run experience aborts the
  requested activity, yet the Application bootstrap has already appended its
  switches: the old script saw the bootstrap line and passed while no browser
  window ever existed and `--load-extension` was never read. The flags file
  now also carries `--disable-fre` (the first check in
  `checkIfFirstRunIsNecessary()`), the launch waits for
  `ChromeTabbedActivity` to be genuinely resumed instead of for a pid, and
  the verdict requires the appended switch count to cover at least one
  `--load-extension` and rejects Chromium's "Extensions are disabled"
  signal. `verify_reference_runtime_chain.py` now asserts the upstream
  first-run gate still exists and that the script still defeats it.

- The acceptance fixture's `content.js` waited for the service worker's reply
  as a second `runtime.onMessage` event. `sendMessage`'s callback *is* the
  reply; there is no second event. A working runtime therefore reported
  `stage=content` forever. The fixture now uses the callback, and the harness
  requires a `stage=done` marker carrying the run id, extension id, storage
  value, echo and per-navigation nonce, so the false-failure shape cannot
  silently return.
- The direct `sendMessage` probe in the acceptance harness passed a numeric
  `contextId`, which collides when tabs share a renderer. It now uses
  `uniqueContextId`, so the isolated-world probe addresses the correct
  execution context.
- Uninstall could not be completed programmatically: `chrome.management.uninstall`
  requires a user gesture, and `chrome.developerPrivate.removeMultipleExtensions`
  brings up Chromium's native confirmation dialog. The harness now keeps the
  requesting `chrome://extensions` tab open (closing it cancels the dialog) and
  taps the positive button located through `uiautomator dump` — a real consent
  flow, not a bypass.
- Android's `chrome://version` reports an empty profile path. The harness falls
  back to `run-as` reading `app_chrome/Default` and requires the owner uid to
  equal the app uid, instead of accepting an unverified path.
- The tabs PoC lost `onCreated` under a burst of four events: the worker used
  an array read-modify-write, and interleaved writes based on stale snapshots
  overwrote the first entry. Each event now gets its own storage key and the
  harness reconstructs order from timestamps; `created` and `removed` are
  matched by numeric tab id, not by position.
- The committed acceptance summary omits device model and ABI (identifying
  data), keeping them only in the ignored per-run report; the Android release,
  APK SHA-256, fixture hashes and every check result remain in the summary.

### Known limitations

- The extension system is not compiled into official phone Chrome. The engine
  cannot initialise against an unpatched host, and this release does not
  claim otherwise.
- The native engine requires a Linux build host and a patched Chromium tree.
- Activity-level (T2) hooks do not resolve `finishNativeInitialization` on
  Chrome 157; see `docs/STATUS.md`.

[Unreleased]: https://github.com/100pangci/Chromorph/commits/main
