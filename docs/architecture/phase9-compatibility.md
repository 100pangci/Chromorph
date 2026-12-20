# Phase 9 通用扩展兼容性

## Phase 9.7 宿主复用与更新

### 宿主协议、解析时序与重连

[同一双包的证据](../../artifacts/official-chrome-phase97-host.json)中 `common_device_run` 适用于各真机用例。各用例使用独立测试配置，四款原包用例共用一份配置。静态分析与设备操作分开记录。构建沿用开发证书、release Loader 和未开启调试的生产 Runtime，未改发行配置。

**扩展来源**　官方 Chrome 159 普通主帧在默认上下文中对原版 Popup 地址和同 ID 根路径各创建独立的 `Origin`。两组 `URL.origin` 均返回字符串 `null`，`opaque` 为真，同一 ID 的不同路径及不同 ID 均不相同。HTTPS 与 `chrome://version` 正对照有同源关系，未知协议负对照为不透明来源。两次实际导航均为 `net::ERR_ABORTED`，主帧保留，没有新的 loader。这是普通 WebContents 的观测，无法据此推断官方二进制的全部编译选项。

锁定 Chromium `dddaafb376ca` 的 `chrome/common/chrome_content_client.cc` 负责协议注册，`extensions/browser/extension_protocols.cc` 负责资源加载。上游 Popup 通过 `ExtensionViewHostFactory` 和 `ExtensionHost` 在同一个 BrowserContext 建立扩展文档，绑定注册表、进程、权限和 Renderer API。官方 Chrome 当前未能提交具备该来源的文档。保留 Runtime 内的真实 Popup 和 Chrome 窗口内的 Surface。单独转发 HTML 无法建立这些关系。验证宿主权限、进程锁、API、存储、输入和销毁前保留对应依赖。

**时序**　`run_start_order.py --require-early` 使用原签名测试扩展的两个有顺序要求的文件。记录网页首行可见性、文件事件、readyState 和单调时钟，另测 DOMContentLoaded、load、MAIN 权限及 ISOLATED 泄漏。冷开、暖导航、刷新、仅响应头先提交、前导注释与首个元素分开发送的五个用例均为网页先执行。最后一个用例先确认提交、无根节点和等待根的记录，再一起发送元素和首段脚本。另一个对照在元素之后等待扩展的两个文件都执行才发送网页脚本。对照被排除在成功数之外。驱动 `ok` 代表测量完成，严格时序条件仍失败。

上游 `ChromeContentRendererClient::RunScriptsAtDocumentStart` 经 `ExtensionFrameHelper`、`ScriptInjectionManager` 和 `ScriptInjection` 在 renderer 内同步执行，随扩展身份选择世界和 CSP。Android 的 `RenderFrameHostImpl::ExecuteJavaScriptInIsolatedWorld` 先检查已提交的帧，再通过 Mojo 发给 `LocalFrameMojoHandler`。接收后的同步执行没有暂停先前的解析。WebView 的 `AwContents.addDocumentStartJavaScript` 需要另一套 renderer 客户端，`JavascriptInjector` 只在 MAIN 绑定 Java 对象。以上路径均未引入。接入仍需可验证的宿主 renderer 回调，在首段脚本前按实际文档和扩展执行上游授权与世界选择。

Phase 9.7 已补齐独立 Runtime 自有扩展页面的 renderer 回调。`ChromorphContentRendererClient` 同步转发 `RunScriptsAtDocumentStart`、`RunScriptsAtDocumentEnd` 和 `RunScriptsAtDocumentIdle` 到上游 `ExtensionsRendererClient`，因此 Runtime 创建的 Popup、管理页及扩展自有标签继续走 `ExtensionFrameHelper`、`ScriptInjectionManager` 和真实执行世界。这条修复只作用于 Runtime 自己创建的扩展 WebContents。它没有挂接官方 Chrome 的普通标签 renderer，也没有改变 `HostTabBridge` 的 CDP 投递路径，不能作为官方 Chrome 网页的原生 `document_start` 证据。后者仍保持未完成并继续要求宿主 renderer 内同步入口。

**重连**　Binder 失败先关闭原 peer。宿主串行退休匹配的会话，清理标签、消息、DNR、页面事件与远端输入。旧页面 ID、回调和排队的 Surface 操作不能跨 peer 使用。可见管理页在原 Chrome NativePage 内重新打开，旧扩展自有页的一次性授权不会复用。连续失败仍有上限，成功附件断开重新计数。旧页面消息桥的授权来自定期更新的快照，过期或多候选拒绝投递。这一检查不证明实时撤权或完整的 `externally_connectable` 语义。

重连再次读取安装集和原生构建身份。构建改变时撤销旧清单和关联提供方，等待新进程重新发现。DEX 声明要求跨拆包唯一，重复类、未知容器格式和原生 ABI 冲突不能成为候选。原生句柄只通过 `WebContentsImpl.getNativePointer()J` 获取，禁止从字段顺序推测。对两个 WebContents 查询还要与 Java 结果核对。

**复现升级对照**　独立保留每个版本来自同一次安装的 base 与全部 split。使用 `tools/analysis/host_artifacts.py <旧目录> <新目录> --live <旧报告> --live <新报告> --out <矩阵>`。报告由两个版本各自运行 `run_start_order.py --reconnect` 产生。工具检查当前生产 ACL 对应的包名和签名、每个拆包的版本与 SHA-256、ABI、原生构建、重连探针、旧文档拒绝与双向 Port。两份报告还要求宿主版本码递增、base 改变和两个 APK 各自不变。单份报告只能关联当前安装集。静态扫描本身无法证明目录包含全部已安装拆包。关联报告也不能代替在同一设备经正常更新保留配置和复测原包的证据。

`--reconnect 5` 在同一 Chrome 进程和页面目标上连续停止五次 Runtime。各次要求新会话、相同安装集、未变的原 loader，再导航并核对旧文档拒绝及双向 Port。重复试验沿用签名夹具副本，全部五轮通过。管理页对照使用 `run_toolbar_pins.py --reconnect`，不发送重新打开管理页的命令。先核对新页面身份和原包列表，再用真实控件验证固定与取消固定。首轮停用后的重新启用未定位到稳定控件，原因尚未确认，复测完成启用及冷恢复。

157、158、159 的两个 WebContents JNI 查询与实例访问器均唯一。157 缺失当前帧身份绑定所需的具名 getter 和具名隔离执行方法。即使有相同参数形状，主帧、焦点帧和其他同型方法也需要调用关系和真实对象回查。未启用猜测性回退。158 和 159 具备所检查的具名方法，只有 159 完成真机验证。

### 四原包和冷启动复现

[同配置对照](../../artifacts/official-chrome-phase9-four-originals-reuse.json)从 Phase 8.6 保留 7px 样式的副本开始。经 Chrome 菜单安装两个待测签名包，在原版详情页授予用户脚本权限。分别从原版弹窗打开新脚本，通过 Android 输入法在编辑器录入仓库中的 `phase9-gm.user.js` 和 `phase9-network-input.user.js`，使用 Save & Close。每次独立试验使用完整的测试副本，不写入扩展内部数据库。第二次打开编辑器的受控网页也匹配首份脚本，计数仅在各组三次观测内部比较。

在 `tests/official-chrome-acceptance/` 运行 `python run_four_originals.py --crx-directory <以扩展ID命名的原包目录> --stylus <原包> --dark-reader <原包> --retained-style --compare-filter --out <报告>`。需测试输入服务及隔离的测试副本。验证四包哈希和启用状态后，通过真实管理页切换过滤，分别在冷启动和刷新后点击用户脚本生成的按钮。核对 frame、loader、请求 ID、响应来源、TLS 和接收字节。随后检查 GM 调用、两个样式所有者和弹窗所在的独立进程。普通网络失败单列，不能计为规则命中。

把上述两个测试开关替换为 `--cold-styles` 可单独测三次冷启动首个文档。该路径不预开管理页或弹窗。每次单独检查当前会话和宿主安装集，并保留超时样本。先前有三次在 15 秒内只出现一张暗色样式表。一个早期观测脚本还对第三次成功加载的文档重复检查了同一批上下文，被重用保护拒绝。后续驱动保留初次检查，按文档只执行一次。相同副本两版双包各三次及新增驱动三次均成功，仍需追踪间歇的动态主题启动失败。

### Popup 的实际所有者

使用 `run_original_coexistence.py --host-popup`，在保留样式配置的独立副本上，通过 Chrome 菜单安装两个未经改动的签名包。第一次走原生产路径。Chrome 的窗口接收 Surface 和真实输入，Runtime 创建带 `kExtensionPopup` 的 WebContents。主帧完成加载时检查活跃扩展、BrowserContext、渲染器存活及独立进程、上游 ProcessMap、已提交来源和完成加载的 URL。测试以新弹窗 ID、可操作 AX 节点和当前 Runtime 的新检查结果共同判定。再开公网 TLS 页面检查样式。

第二次在官方 Chrome 单独打开的受控 WebContents 里请求同一原包 Manifest 声明的地址。先核对原包 SHA-256、版本和 ZIP 内资源，再观察导航错误、主帧、loader、提交地址及来源。两版双包上各试了 Violentmonkey 的 `popup/index.html` 与 uBlock Origin Lite 的 `popup.html`，四次均为 `net::ERR_ABORTED`，未提交新 loader。此结果只覆盖普通宿主导航。它无法证明官方 Chrome 已注册对应扩展或有权从 Runtime 读取资源。

保留独立渲染器、管理页、扩展标签与 Worker。下一步需要宿主真实的扩展注册、协议服务、进程锁、绑定与权限委派。即便导航可用，仍须校验目标进程归属、API、存储、双向消息、输入和销毁。禁止转发裸对象、改写响应、伪造来源或给网页注入扩展 API。

### Chrome 升级

新进程重新扫描当前安装的 DEX。Loader 从 PackageManager 读取当前唯一签名者，重新计算 base 和全部 split 的 SHA-256，并将包名、版本名、版本码、进程 ABI、文件集合和原生构建 ID 与扫描清单比对。缺失、重复、冲突的文件以及不完整的身份阻止相应接口绑定。JNI 提供方和实际调用共用这份清单。能力失效后旧提供方不能自行恢复旧调用编号。Runtime 的调用方 ACL 仍独立核对官方包名和签名。

`CapabilityIpcTest` 覆盖单字段变更、失效和过期会话。真机 `run_frame_ports.py --cost` 逐次匹配本次 Chrome 进程的握手和 ACTIVE 报告，核对设备独立计算的每个 APK 摘要，不发布会话标识。当前只有同版本三个新会话。下一版官方更新后应在相同双包上重新运行本节两项驱动及脚本、恢复、工具栏和原包回归，保存新构建身份。发现失败时保留普通浏览，禁用依赖该能力的入口。不能由当前版本推断新版可用。

### 依赖和实际变化

[同机记录](../../artifacts/official-chrome-phase9-runtime-reuse.json)含原始采样、各包摘要、ELF 分段、DEX、PAK、选取的链接输入与 GN 统计。第一轮只优化 Runtime 自身，代码段小了 46,408 字节，文件对齐后 APK 不变。补丁 0011 在独立 Android 生产构建中另对 extensions 的 browser_sources、common、generated_api_types 和 renderer 启用 `-Oz`，不导出编译参数。生产闭包 17,838 项，完整浏览器产品目标 0。Blink、V8 和 Content 的链接输入不能直接作为可移除大小。媒体、FFmpeg、网络和沙箱配置不变。没有证据表明移除这些共享代码能保持扩展页面与 Worker 能力。

| 同一设备和签名夹具 | 优化前 | 优化后 |
|---|---:|---:|
| APK 字节 | 190,743,936 | 190,350,720 |
| 原生库字节 | 177,343,048 | 176,949,832 |
| ELF .text 字节 | 157,886,876 | 157,461,636 |
| 安装目录 KiB | 186,518 | 186,134 |
| 启动至观察到会话 ms | 1,391 | 1,281 |
| Chrome 主进程 PSS KiB | 189,920 | 184,907 |
| Runtime 主进程 PSS KiB | 59,164 | 57,883 |
| Runtime 含相关进程 PSS KiB | 194,304 | 192,680 |
| 内容脚本与 Worker 往返 ms | 133.70 | 133.87 |

时间与内存使用中位数。每组 3 次进程冷启动，含 ADB 和观测开销，4 秒后从稳定 PID 集读取 smaps_rollup。安装目录不含用户数据。12 次往返包含消息分发和调度，无法分离 Binder 开销。双包均有变动，样本不足以推断性能趋势。ARM64 制品门禁同时检查 APK 和原生库未回到优化前大小。升级上游若超出基线，复测归因后再单独评审。

## 真实标签的程序化执行

生产补丁 0010 在上游 `scripting_api.cc` 完成参数解析、函数和文件准备、CSS 本地化及注入键计算后，交给独立运行时的文档执行器。扩展身份来自实际发起调用的 ExtensionFunction。保留上游 `ScriptExecutor::FrameResult` 和三个完成回调。独立服务不拥有官方 Chrome 的普通标签 WebContents，故在同一个已鉴权的内容世界里核对当前启用实例、scripting 权限、显式 PageAccess、标签及唯一接收者。拒绝空列表、多目标、冲突 ID、不可用站点授权和用户激活转发。默认目标是主框架。

每个端点最多排队 8 个调用。请求和结果分别限制在 48 KiB，待答期限 10 秒。领取后不重发，结果同时核对 peer、世界、文档、调用随机数和当前权限。导航或释放会结束未决调用。宿主执行前后复核 frame tree、loader、来源和唯一上下文。MAIN 只使用默认上下文。ISOLATED 按需绑定同一扩展的消息端点。等待 Promise 时另行运行脚本，保持消息泵可用。

仅为 AUTHOR 创建独立 Blink 检查器样式表，要求宿主识别 force，且本次创建事件、目标 frame 与返回的样式表 ID 对齐。每个扩展和文档最多分配 64 张。Blink 的 InspectorStyleSheetText 按 OwnerDocument 缓存最近编辑的文本，不能用初始读数为空证明所有权。按 Chromium 注入键倒序撤销同一份匹配样式，写入后回读。检查器样式表排在页面样式之后，原生作者注入排在之前，等权冲突不保证一致。暂不提供 USER、MV2、跨恢复的旧样式撤销和全帧广播。

## 主文档激活与渲染器重建

按锁定版 NavigationHandleProxy 的签名读取 IsPageActivation 与当前 Page。仅在相同普通标签中确认同一个 PageImpl、WebContents 和主 RFH 时保留文档 ID，同时创建新的导航与文档代次。每个标签最多记住 32 组弱引用。只匹配激活标志会误收预渲染，匹配历史位置或 URL 也无法证明文档仍在。

恢复前核对私有证明世界的原标记、原隔离上下文 uniqueId 与会话代次。运行时最多保留 96 张一次性票据，逐一校验 peer、扩展实例、文档、标签、来源与脚本清单。卸载、权限变更及运行时关闭撤销票据。重新建立消息通道时不重新下发文件。受信任的 pagehide 关闭端口并清空旧请求，仅冻结的主隔离世界保留监听器。渲染器丢失时立即使当前提交失效，清理恢复记录。后续提交重新验证。

复现时分别使用空测试配置运行 `run_script_phases.py --injections`、`--lifecycle --renderer` 和 `--stream --oopif --toggle`，各自提供 `--out`。渲染器实验仅对无 opener、无子帧、无 Service Worker 控制的独占隔离回环来源使用 Chromium 自带的终止测试 URL。核对两个不同 Android 子进程实际消失、Inspector 退出事件、V8 isolate 变更和 Chrome 主进程保留。两次均复用逻辑渲染宿主编号。[真机记录](../../artifacts/official-chrome-phase9-execution-lifecycle.json)保留初次失败和修正后的对照。

## 解析器时序边界

锁定版 HTMLHtmlElement::InsertedByParser 同步进入 FrameLoader、RenderFrameImpl 与 ChromeContentRendererClient::RunScriptsAtDocumentStart。后者受 ENABLE_EXTENSIONS_CORE 控制，依赖渲染器内部 ExtensionFrameHelper 回调。宿主 Java 的 primaryMainDocumentElementAvailable 通知跨进程返回，无法阻止解析器继续。合并发送根元素和首段脚本时页面在 313.3 ms 执行，扩展在 322.6 ms 执行。只有主动延迟网页的对照组提前。下一步仍需可验证的同步宿主渲染器入口及提交前权限与文档绑定。保持现有 CSP、隔离和禁止暂停解析器的门禁。

## 工具栏的固定状态

管理页 `pin-to-toolbar` 与菜单均使用 ExtensionPrefs 的 `extensions.pinned_extensions`。监听 Chromium 的这份配置，在启用的扩展上发出 `kPinnedActionsChanged`。服务只向当前签名宿主发送无载荷的模型失效通知。接收端核对 peer 和代次，重新读取有序的启用动作。如果读取期间再发生变更，丢弃旧答案并合并后续读取。计算可见前缀时扣除地址栏与现有宿主按钮。窗口空间变化也参与刷新判断。

通过 `run_toolbar_pins.py --out <本地报告>` 在 8.6 的临时副本上复测。独立 AX 驱动操作真实菜单与上游详情控件，同时核对配置、在屏按钮的文本描述和左右顺序。[两份原包的操作及四包共存](../../artifacts/official-chrome-phase9-toolbar-pins.json)覆盖详情、菜单、停启和双进程冷启动。页面未暴露开关名称时仅允许匹配已核实的完整选项组及站点设置分隔行。

## Runtime 体积与运行开销

上游 android_apk 开启 R8 和资源优化，保留生成的 JNI 及 manifest 规则，关闭名称混淆。架构检查锁定构建设置。静态制品检查要求单 DEX 且 DEX 和 APK 均小于实测的优化前基线。复现命令为 `python tools/analysis/runtime_footprint.py --apk <apk> --map <so.map.gz> --deps <gn-deps-all.json> --out <报告>`，真机运行 `run_frame_ports.py --cost --out <报告>`。

| [同一设备和签名夹具](../../artifacts/official-chrome-phase9-runtime-footprint.json) | 裁剪前 | R8 | R8 与工具栏事件 |
|---|---:|---:|---:|
| APK MiB | 203.33 | 181.85 | 181.85 |
| Runtime 主进程空闲 PSS 中位数 KiB | 72101 | 59380 | 59231 |
| 冷启动至观测到会话中位数 ms | 1234 | 1454 | 1375 |
| 内容脚本到 worker 往返中位数 ms | 130.17 | 133.28 | 130.98 |

每版 3 次强停后启动，观测包含 ADB 轮询开销。每版 12 次串行回显，包含调度、脚本和 IPC。没有据此推断纯 Binder 性能或启动改善。DEX 和 Android 资源分别从 23,139,012 和 1,051,720 字节降至 1,357,920 和 401,183 字节。原生库仍为 177,277,512 字节，已启用链接段回收和相同代码折叠。两个 GN 试算都移除了 FFmpeg 目标，同时关闭媒体层 libvpx 仍有 7 个 libvpx 依赖目标。锁定的 `media/filters/demuxer_manager.cc` 在关闭 FFmpeg 时返回 `DEMUXER_ERROR_PROGRESSIVE_DISABLED`。保留媒体配置，避免损失扩展页面能力。未执行 4430 或 4439 步重编译。

[加入扩展视图和 XHR 后的双包](../../artifacts/official-chrome-phase9-production-regression.json)使用相同成本夹具，APK 为 190,743,936 字节（181.91 MiB，较裁剪前减少 10.53%），APK 目录占用 186,518 KiB。3 次冷启动观测的中位数为 1,297 ms，主进程 PSS 中位数 60,132 KiB。12 次回显中位数为 132.44 ms。样本量较小，设备缓存状态和后台进程会影响结果。

## 子帧执行与定向消息

在 PR #12 合并点 `34e5429` 上继续。使用空测试配置和已解锁的授权设备运行 `python tests/official-chrome-acceptance/run_frame_ports.py --out <本地报告>`。驱动通过 Chrome 原生菜单安装签名夹具。测试站点在 127.0.0.1 和 localhost 间形成两棵同 URL 的兄弟子树，另测全同进程树。脚本和 worker 自行收发消息，驱动只在当前主文档读取结果。两类树都必须核对每条边的实际进程关系。

1. 仅当有启用的 `all_frames` JS 注册时，生产 Runtime 才签发绑定调用方、配置、标签及主文档的随机凭据。主帧没有命中脚本也可发起子树查询。主文档替换会撤销旧集合，网络观察仍只由主文档持有。
2. Loader 在 UI 线程检查完整 RFH 集合并逐帧写入一次性随机挑战。临时附着仅允许该普通标签下的 iframe，校验父目标、嵌入帧、loader 和进程，复读帧树和 UI 集合。逻辑 ID 与 webNavigation 共用同一映射。Binder 不携带目标、调试会话、挑战、上下文标识或对象地址。
3. Runtime 按父先子后顺序校验完整快照，拒绝重复帧、重复文档、缺失父节点。仅处理安全来源与 URL 一致的普通 HTTP(S) 文档。准备与领取都执行上游 `MatchesDocument(url, true)`、注册和访问检查。Loader 对目标单独建会话，重验原挑战、来源、默认上下文、父帧和 loader，按唯一上下文运行脚本。MAIN 没有传输绑定。
4. 生产补丁 0009 校验活动状态、顶层或子帧身份、父文档与普通模式。MessageService 沿用同扩展边界，sender.url 和 origin 属于实际发送文档。子帧 sender.tab.url 另按主页面权限判断。指定 frameId 和 documentId 时必须同时匹配。多个候选且无法唯一定位时拒绝，尚未实现多接收者广播。
5. 树读取失败时暂停子帧交换，完整复核后保留未变的兄弟。换代文档由 Runtime 撤销 weak port，旧会话不得认领新文档。所有脚本共用每秒 76 次的滚动预算，给服务端每秒 100 次的普通请求限额留出余量。只对分派前的 RATE_LIMITED 重试一次。

[真机证据与失败复现](../../artifacts/official-chrome-phase9-frame-ports.json)记录首次误撤兄弟、第二次并发超时及修复后的两个完整回合。现有上限为每棵树 32 帧、Runtime 共 32 个脚本世界。子帧的文档根从已验证的私有上下文读取。未验证的来源、同文档子帧 URL 变更、BFCache 恢复都不能据此重新发放权限。普通响应中网页首次脚本全部先执行。仍需同一 renderer 内 Chromium 文档根回调的可信接入点。

## 四款签名原包复测

语言资源与上传节奏修复后的[最终双包复测](../../artifacts/official-chrome-phase9-four-recheck.json)覆盖同一配置中的四款原包。第一次在主题关闭后遇到无障碍动作拒绝。驱动改为在两次节点快照中确认目标唯一且位置稳定，单次触发，重新从编辑前快照完整复测。网络启停四态和本次同启用验收的双包哈希不同，分别保留证据。

[生产双包实测](../../artifacts/official-chrome-phase9-four-originals.json)在同一配置保留四款扩展，在不同页面依次验收各自功能。复现从同时启用两款脚本管理和网络过滤原包的临时配置开始，先通过原版编辑器保存本文下列两个用户输入，再运行 [run_four_originals.py](../../tests/official-chrome-acceptance/run_four_originals.py)。使用 `--crx-directory` 提供按 ID 命名的两个原包，`--stylus` 和 `--dark-reader` 分别提供原始签名文件。首次执行指定 `--install-styles`，`--out` 写到本地报告。安装前核对哈希，安装时检查身份和权限提示。输入服务需要支持 Chrome 无障碍节点与真实 Android IME。

驱动在冷启动及各项验收之间复核四个签名身份、版本及启用状态。网络和 GM 按下文的请求和文档对照判定。样式试验通过原生菜单的唯一主操作控件打开原版弹窗，进入编辑器保存规则。以页面计算样式、三份新文档各自的隔离世界身份和实际开关为准。此前的日志定位失败、坐标点击误选、输入服务恢复均记录在证据中。观察到文档切换时 IPC 交换异常，未据此推断全链路恢复或任意消息送达。

## 交叉验证发现的运行时问题

Tampermonkey 首次启动触发 `PrefService` 对未注册的 `intl.accept_languages` 的检查。Runtime 在创建独立 PrefService 之前调用 `language::LanguagePrefs::RegisterProfilePrefs`。默认值来自 Chromium 的 components_locale_settings，随英文回退包和两套中文资源一同重打包。静态检查用本次生成的 GRIT 头定位 `IDS_ACCEPT_LANGUAGES`，比对 APK 内三份数据的编码与原文。故障 APK 三份均缺，修复后全部一致。脚本夹具的 Worker 在每个文档调用原生 i18n API，只回传列表有效性。此配置不会获取或同步官方浏览器的个人语言设置。

AdGuard 原包需要 332 次分块发送。IPC 端继续限制共享请求窗口，保留 96 KiB 分块、严格顺序、摘要及原生签名检查。Loader 在独立 IO 线程上将块间隔限制为至少 10 ms。只有 `IpcPeer` 明确在派发前返回 `RATE_LIMITED` 的 append 允许等一个限流窗口后重试，整次上传最多两次，重发前复核同一连接及代次。超时、断连、取消、其他错误以及 finish 均不重放。用 [交叉验证驱动](../../tests/official-chrome-acceptance/run_cross_check.py) 在独立配置复现。脚本管理器使用空配置，过滤器使用仅装有提供输入的 Violentmonkey 的配置。

[大包安装对照](../../artifacts/official-chrome-phase9-large-crx.json)中的 CRX3 为 34,949,722 字节。32 MiB 以上的暂存只向服务端核实的官方 Chrome 安装会话开放，上限 64 MiB。Loader 写入和 Runtime 开始接收时均要求至少 192 MiB 可用空间。每个 peer 独立保存上传进度，断连即关闭。验收驱动仍限 32 MiB。该空间检查覆盖传输，不预测解包的占用。保持原生签名校验、用户确认和沙箱安装。

### 扩展窗口与 Worker 身份

浏览器侧曾收到未知 API 的 extension.getViews 请求。该方法须在当前渲染进程同步返回真实 Window。按 ChromeExtensionsRendererAPIProvider 注册未经修改的 ExtensionHooksDelegate。只有验证过所属扩展和动作 URL 的弹窗在首个导航前标记 kExtensionPopup。带内容票据的扩展标签按原流程标记 kTabContents。ExtensionFrameHelper 筛选类型、tab、window、来源、最外层主框架和 Blink 脚本可访问性。没有序列化窗口或向网页 MAIN 注入 API。

[签名夹具](../../artifacts/official-chrome-phase9-renderer-views.json)两次分别打开、点击并关闭原生弹窗。每次均须取回严格等于当前 Window 的对象，按 tab 类型和不存在的 tabId、windowId 筛选时均须为空。Bitwarden 后台仍记录 null.toString 及 Worker 注册错误 15。ContentBrowserClient 的默认 UA 为空。改用构建树中现有的 components/embedder_support:user_agent 生成 Runtime 自身的 UA 和元数据，保持上游版本收敛、平台与品牌策略。没有读取宿主的版本或登录状态。

在空白临时配置运行 `python tests/official-chrome-acceptance/run_renderer_views.py --out <报告>`。新版夹具要求 Worker 与弹窗的 UA 非空且一致，平台为 Android，Worker 具有 Chromium 品牌且没有 Google Chrome 品牌。只输出判定。另以已安装的原包副本和独立空白配置执行 run_cross_check.py，分别复测 Bitwarden 和 Tampermonkey。[真机记录](../../artifacts/official-chrome-phase9-extension-identity.json)保留弹窗可操作性与未解决的 API、消息错误。

## 9.4 默认用户脚本世界复测

基于 `main@8f8335d`。宿主必须在协议 2 中显式提供 `userWorlds`。Runtime 只为拥有生效的 userScripts 权限、上游用户开关和明确站点权限的已启用扩展选择默认 USER_SCRIPT 注册。按 ExtensionUserScriptLoader 的顺序合并文件和内联来源，分阶段认领时复查注册内容。会话、实例、文档、权限或世界配置变化均使旧通道失效。普通内容脚本、命名世界及 MAIN 不能借用该授权。

Blink 的检查器世界沿用文档安全来源。Runtime 用 Chromium CSP 解析器检查可表达的来源列表，将 self 显式绑定到扩展来源，拒绝缺失策略、歧义和依赖继承协议的来源。宿主先用不存在的 frame 和类型不匹配的策略探测参数支持，再将策略交给全新隔离世界。禁止通用访问和绕过 CSP 的求值。此路径没有把网页来源改成扩展来源。只有开启消息的 USER_SCRIPT 才接入同扩展 JSON 通道，其绑定不提供 getURL。生产补丁 0008 保留上游用户脚本发送方类型，交由 MessageService 派发。遇到多个可接收世界时拒绝投递。

[原包真机结果](../../artifacts/official-chrome-phase9-gm.json)显示脚本在 load 后执行。复现时使用隔离测试配置和原始签名包，通过详情页授权，在原版编辑器保存 [用户脚本](../../tests/official-chrome-acceptance/phase9-gm.user.js)，再运行 `python tests/official-chrome-acceptance/run_userscript_gm.py --crx <原包> --out <本地报告>`。驱动会停止并重新启动两端应用。默认比较公网 HTTPS 正文与直访结果。`--loopback` 独立检查两个明文回环来源。不能由上述结果推断程序化 execute、子框架、站点撤权或四包并发已通过。

## 9.0 基线与判定

审计以 `origin/main@a8a3b12` 及其直接后继 `8a648c0` 为基线。后者包含设备已验证的只读库与内核版本修复。开发分支为 `phase9/compatibility`。Chromium `dddaafb376caed960222ec039fe068737c3bb2db`、Thorium `95f35c9152e0f8ee83f9d9d795a6aa59663377e4` 与锁文件相符。Thorium 的 Android 扩展开关及 UI 补丁作用于构建树，无法为已发布的宿主 renderer 增补扩展观察器。

下表描述**进入 9.0 时**的能力。已验证仅指行内限定的验收项。证据来自 [8.6 生产真机](../../artifacts/official-chrome-phase86.json)、[保留数据升级](../../artifacts/official-chrome-phase86-in-place-upgrade.json)、[8.4 并发](../../artifacts/official-chrome-phase84-recheck.json)、[8.2 交互](../../artifacts/official-chrome-g82-159-device.json)、[G5](../../artifacts/official-chrome-m2.json) 与 [G8](../../artifacts/phase8-extension-g8-crx-install.json)。旧证据不得作为新制品回归结论。

| 能力与限定条件 | 分类 | 依据与下一项验证 |
| --- | --- | --- |
| 本地 CRX3 选包、取消、拒绝篡改和降级、更新提权停用与重新批准 | 已完整实现并真机验证 | 8.6 同密钥夹具，系统文件选择器、CrxInstaller、上游警告 |
| 管理页 NativePage、工具栏、菜单、Popup、扩展前台自有标签、IME、选择与 AX | 已实现但部分兼容 | 8.2–8.6 的具体操作，未覆盖所有链接、布局与多窗口 |
| 普通活动主文档，两个扩展独立 ISOLATED 世界及同扩展 JSON | 已实现但部分兼容 | 宿主 RFH 挑战与 V8 uniqueId，现有传输只接部分 runtime 方法 |
| 早于网页首段脚本的 document_start | 当前技术条件下无法可靠支持 | 宿主无 ExtensionFrameHelper，提交后证明晚于解析开始 |
| document_end、document_idle、MAIN | 宿主具备，但尚未嫁接 | Blink 有带 frame 和 loader 的生命周期通知与默认上下文，必须证明同一文档 |
| register/update/unregisterContentScripts、持久化 | 上游运行时具备，宿主连接缺失 | UserScriptManager 和 SCRIPTS StateStore 已构造，Prepare 只读清单 |
| executeScript、insertCSS、removeCSS、MV2 tabs 对应接口、清单 CSS | 需要结构性重构 | scripting_utils 的 ScriptExecutor 需要真实 WebContents 和逐帧结果，CSS 需保留 origin、样式表键与撤销语义 |
| 主框架 tabId、documentId、导航代次、刷新、同文档 SPA | 已实现但部分兼容 | NavigationHandle 与 CommitInfo，重载换文档，同文档保留，需覆盖晚到提交与进程退出 |
| 同进程 iframe、嵌套树和 getAllFrames | 已实现但部分兼容 | HostFrameQuery 与 HostFrameTree 只读枚举，未向子框架投递 |
| OOPIF、跨域、about:blank、srcdoc 的只读查询 | 已实现但部分兼容 | 普通活动标签跨进程树与单子帧重载通过，任意导航仍受限 |
| all_frames、子帧执行、两类来源回退 | 需要结构性重构 | 还需真实祖先及发起来源，不能用父 URL 推算 |
| 重定向、前后退、BFCache 恢复、renderer 重建 | 宿主具备，但尚未嫁接 | 需关联提交、原文档恢复和上下文失效，区分恢复与重建 |
| runtime.sendMessage、connect、Port、tabs.sendMessage、sender | 已实现但部分兼容 | MessageService 与 HostPort，主框架同扩展、超时和旧文档拒绝 |
| tabs.connect、多框架消息、跨扩展与 externally_connectable | 需要结构性重构 | HostContentReceiver 限一个接收端，须保留原生 sender、外部授权和端口断开 |
| MV3 Worker 冷启动、唤醒、storage.local、离线 sync | 已实现但部分兼容 | G4/G5/G8，空闲回收及事件重放待证，离线 sync 不连接账号 |
| storage.session、alarms | 已实现但未验证 | 上游 API 路径，尚需当前双包的清除、唤醒与重启对照 |
| MV2 后台页、事件页、options page | 上游运行时具备，宿主连接缺失 | 核对实际启用策略、后台宿主与自有页面委派，不跳过版本策略 |
| permissions、host_permissions、activeTab、无痕隔离 | 已实现但部分兼容 | 菜单的三态决策与脚本路径有差异，缺少可靠的临时授权时拒绝 |
| tabs、windows、webNavigation | 已实现但部分兼容 | 普通窗口、有限查询、前台自有标签与事件子集，需补全真实字段和导航事件 |
| contextMenus | 需要结构性重构 | MenuManager 与宿主 Android 菜单委派，不能引入浏览器产品目标 |
| DNR 静态 block、allow、redirect | 已实现但部分兼容 | 回环 HTTP 保留单扩展夹具路径。公网 HTTPS GET Fetch 走 RulesetManager，仅验证原包启停下的请求取消 |
| 动态和会话规则、modifyHeaders、多扩展仲裁、网络服务恢复 | 需要结构性重构 | 回环 HTTP 有动态及会话规则对照。公网缺少这些动作的逐项证据、响应阶段以及争用规则的真实对照 |
| CWS 页面与授权、自动更新及权限提升后的回滚 | 当前技术条件下无法可靠支持 | webstorePrivate 显式拒绝，缺可信服务、安装来源与更新后端，保留本地签名路径 |

## 执行顺序与安全边界

1. 先区分待授权与已授权。锁定版 `extensions/common/permissions/permissions_data.cc` 的 `CanRunContentScriptOnPage` 也接受 `kWithheld`。没有上游请求许可的交互时，只有 `PageAccess::kAllowed` 可交付文件和消息。静态脚本用 `GetContentScriptAccess`，动态脚本按 `renderer/user_script_set.cc` 使用显式主机权限。
2. 以 `extensions/renderer/script_injection_manager.cc` 的新文档、根元素、DOMContentLoaded 完成及 idle 调度为参照。上游 idle 由渲染器空闲回调与延迟任务竞争。宿主可观察 Blink 的 DOMContentLoaded 和 load，不能据此宣称同一调度。禁止预装可在未来未知文档执行的特权源码、关闭 CSP 或用时间窗判断导航身份。
3. 先在同一个已证明的 frame、loader、上下文和 IPC 代次内验证分阶段投递、撤权、销毁及同文档导航，再扩展至逐帧能力。MAIN 不得获得交换端点。对不确定的 frame、origin 或新旧代次拒绝投递。
4. [签名包离线核验](../../artifacts/phase9-original-inputs.json)中两份 MV3 包都没有静态内容脚本。Violentmonkey 2.50.0 声明 userScripts，必须独立验证上游用户开关、执行世界及 GM 行为。uBlock Origin Lite 2026.1218.1630 声明 57 组规则，清单数量不能证明实际加载或网络效果。核验使用 Google 更新服务返回的原始字节、CRX3 signed header 与各签名公钥，复核扩展 ID 与公钥摘要的关系，不产生商店授权。
5. 生产构建复用独立的开发缓存副本，严格检查 GN 闭包、补丁、ACL 和签名。正式签名、版本、发行工作流和缓存控制器保持原样。若将来需强制配对新的内容合同，须将能力协商与最低可用构建交给发行工程集成。

## 9.2 跨进程框架树

在空测试配置上使用 `run_script_phases.py --oopif`。[跨站试验](../../artifacts/official-chrome-phase9-oopif.json)的 127.0.0.1 主文档通过 COOP 和 COEP 启用跨源隔离。两个 localhost 子帧采用相同 URL，各含一个 srcdoc。主目标的 Page.getFrameTree 只返回本地 about:blank。夹具还要求跨站子帧进程与主帧不同，每个 srcdoc 和直接父帧同进程。浏览器可以在两个兄弟子树间复用进程。

请求同时携带 `framesFor` 和 `frameProcesses=true`。混装不支持此合同的旧双包会拒绝树查询。Loader 从当前普通主 RFH 枚举并反查每个全局 RFH 身份。跨进程时给每个后代的 Android 私有世界放置不同的短期随机值。仅从已证明的普通主目标递归附加 iframe，不暂停执行。逐边核对父目标、嵌入 frame token、子目标和子树根，逐帧在隔离上下文中核对随机值，再复读整树和 UI 线程 RFH 集合。任何缺失、重复、换文档、进程不符或超时均拒绝整树。会话和原生对象留在 Chrome，Runtime 要求每个子帧都有正的 Chrome 子进程 ID，继续检查权限和文档筛选。

首次给 iframe.src 重新赋值后，第二次查询被拒。子页面主动调用 location.reload() 的两轮测试通过。[同夹具前后对照](../../artifacts/official-chrome-phase9-joint-history.json)确认重新赋值时主 loader 保持不变，但联合会话历史的实际条目 ID 改变，位置从 0 变为 1。原有主框架导航回调无法观察这一变化，导致宿主拒绝旧条目。

处理此路径时，Loader 按 navigationEntryCommitted 的参数类型定位 LoadCommittedDetails 构造签名，仅消费本次回调的同一个对象。要求原生标记为子帧、未替换历史条目、前一位置匹配，并核对同一观察者、普通标签、WebContents、主 RFH 和实际控制器条目。只从当前控制器读取新位置。导航代次递增，主文档 ID、文档代次及元素信号沿用。原始 6 帧对照复测通过。新增 8 帧测试让两个 localhost 子页面各自嵌回 127.0.0.1，检查每条跨站边的进程差异、旧后代失效与兄弟子树保留。没有验证任意历史遍历或 BFCache。查询不授予子帧扩展权限，也不投递脚本或消息。

## 9.1 普通活动主文档的分阶段执行

配对版本在内容请求中协商 `scriptProtocol=2`，外层 Binder 协议未变。Runtime 从已启用实例的 ContentScriptsInfo 和 ExtensionUserScriptLoader 选择文件。动态来源限定为 `kDynamicContentScript`，不能把 userScripts 授权混入其中。按扩展和 world 分配执行计划，每一阶段交付前重新核对调用方、文档、实例、权限及脚本，并一次性认领。未确认的目标和已失效计划停止执行。旧 Runtime 缺少必要元数据时，新 Loader 不猜测阶段。

宿主先对齐 RFH 挑战、主框架、loader 和来源。隔离环境按扩展创建，MAIN 只用该文档唯一的默认上下文。按 uniqueContextId 执行，保持 CSP，不给 MAIN 安装消息端点。私有证明世界记录本次文档的投递，抵御重复提交。此标记不能证明 BFCache 恢复后的通道仍然可用。

| 清单阶段 | 宿主触发条件 | 实测范围 |
| --- | --- | --- |
| document_start | 提交证明后等待主文档根元素 | 未延后页面脚本的 12 个文档均未抢先，未达标 |
| document_end | 对应 frame、loader 的 DOMContentLoaded 信号 | 延迟资源页位于 DOMContentLoaded 和 load 之间，快页可晚于 load |
| document_idle | 对应 load 信号之后 | 仅证明下界，未接入渲染器原生 idle 调度 |

在已初始化的空测试配置上执行 `python tests/official-chrome-acceptance/run_script_phases.py --out report.json`。通过菜单安装签名夹具，脚本保留用于后续验证。测试页面用 defer 脚本与图片分开阻塞两个事件，快页取消阻塞。页面及两个执行世界自行写入事件序列，观察器只导航和读数。Worker 注册、更新、查询及注销持久脚本，向上一文档 ID 发消息并检查接收端不存在。片段与 replaceState 核对脚本状态，未覆盖所有 SPA。测试报告的 ok 只表示通过这些限定断言，早期注入独立读数见 [6 个文档和两款原包的实测](../../artifacts/official-chrome-phase9-scripts.json)。

锁定版 HTMLHtmlElement::InsertedByParser 先通过 FrameLoader::DispatchDocumentElementAvailable 把主框架通知发往浏览器，再在渲染器同一调用链进入 RunScriptsAtDocumentElementAvailable。上游 ScriptInjectionManager 在 DidCreateDocumentElement 登记回调，由 ExtensionFrameHelper 在此执行。ChromeContentRendererClient 中的调用受 ENABLE_EXTENSIONS_CORE 限制。浏览器收到的 WebContentsObserverProxy.primaryMainDocumentElementAvailable 只能确认根元素出现，无法同步阻止解析器继续。Blink 对新文档预注册的命名世界会调用 GrantUniversalAccess，现有门禁继续拒绝此入口。

Loader 按同一 NavigationHandle 和观察者实例关联真实提交。仅同文档导航共享根元素通知。附加较晚时可从已证明的私有环境确认元素存在，或等待同 frame、loader 的 DOMContentLoaded。通知与续期竞争时只有一个回调可以取出待执行任务，续期本身不放行。优先传输包含启动脚本的世界，每阶段仍由 Runtime 复验并认领。

用 `run_script_phases.py --stream --oopif --toggle` 复现[双包记录](../../artifacts/official-chrome-phase9-element.json)。两次均在根元素缺失时完成证明。第一次发送根元素后，服务器等两份扩展文件实际执行再交付首段脚本。第二次将根元素与内联脚本一次写出，页面在 290.6 毫秒执行，扩展在 299.9 毫秒执行。页面首段脚本的独立读数、性能时钟和 DOM 顺序一致。真正的同步时序仍需宿主渲染器在解析器继续前提供可验证的执行入口，并在该入口复核权限和文档身份。

尚需证明逐帧来源和销毁、样式表所有权、真实 ScriptExecutor 返回值及授权变更。

## 9.1 持久化及 9.3 选项页和权限

[更新后丢失的实测](../../artifacts/official-chrome-phase9-queries.json)显示重启后注册表和 URL 匹配偏好均为空。锁定版 ScriptingUpdateContentScriptsFunction::ApplyUpdate 在省略 persistAcrossSessions 时查询了用于输出的空集合。生产栈 0006 仅将该判断改为读取当前 ExtensionUserScriptLoader 的持久 ID 集合。显式 true 和 false 的原路径不变。串行更新后，夹具中三个注册分别按原设置、明确启用和明确停用处理。冷启动仅前两个恢复，开关扩展后仍然如此，注销后新文档未执行动态文件。[8 文档证据](../../artifacts/official-chrome-phase9-lifecycle.json)绑定 `375f112`。带 `--toggle` 的脚本回归还需要支持 chrome_nodes 的输入驱动。

windows.get 和 getAll 使用现有单普通窗口委派。先验证最新宿主快照、扩展实例及非无痕标签，再投影允许读取的属性。类型过滤没有命中时 getAll 返回空列表，取不到可信快照时报错。extension.isAllowedIncognitoAccess 与 isAllowedFileSchemeAccess 分别读取上游 IsIncognitoEnabled 和 AllowFileAccess。夹具默认均为 false，不能据此推导无痕窗口和文件站点支持。

Chromium Android 的 ExtensionTabUtil 将 options_ui 和 options_page 打开在标签中。管理页 showOptions 要求 WebUI、主框架及 chrome://extensions 宿主，目标必须是已启用实例。RuntimeAPIDelegate 接收上游 runtime.openOptionsPage 调用。二者只从 OptionsPageInfo 取 URL，与 tabs.create 共用受限的宿主真实标签创建、一次性票据和销毁检查。异步回调要求相同启用实例、有效 BrowserContext 及普通活动标签，返回值仅表示标签获批创建。尚未支持复用已打开的选项页，弹窗可能需手动关闭。

管理页开关原已接入 UserScriptManager。锁定版 ScopedChromeExtensionsClient 还会在注册全局 ExtensionsClient 前安装委派检查。运行时主进程和 renderer 均接入 user_scripts_availability::CreateAvailabilityCheckMap，按真实 context 和扩展读取授权，未确认时拒绝。注册成功不允许 Loader 将 USER_SCRIPT 或带用户脚本授权的 MAIN 作为普通动态内容脚本执行。完整实现还需由宿主提供上游世界配置、CSP、通信授权及逐文档销毁。

[授权与编辑器证据](../../artifacts/official-chrome-phase9-production.json)覆盖原生开关、默认不可用、允许后从选项页注册、查询和注销。另一次原包试验通过详情页进入 Violentmonkey Dashboard，经 Android 输入连接编辑，保存后重读并删除。匹配网页和刷新时均没有用户脚本标志。原包使用 userScripts.configureWorld 自定义 CSP 并开启通信，还会请求 allFrames 和 userScripts.execute。官方宿主缺少该类世界的原生绑定和授权通道。普通 ISOLATED 消息不能承载此身份。

### 自有标签的相邻插入

当 tabs.create 明确指定 index 时，额外要求 openerTabId 与当前普通活动标签一致。只支持紧邻该对象的后一位。ChromeTabCreator 使用带父对象的 Intent 重载，参数签名不能唯一解析就拒绝。创建后再读取真实模型，验证活动对象、父对象位置及结果索引。Runtime 核对窗口和位置后才发放一次性票据。无索引请求仍用原来的三字段合同，旧 Loader 会拒绝带第四字段的请求。

[真机记录](../../artifacts/official-chrome-phase9-tabs.json)包含失败尝试和复测。Violentmonkey 原版弹窗齿轮及加号分别进入 Dashboard 和新建编辑器，返回后复查受控网页的 target、frame 和 loader 均未变化。操作时能看到编辑器，但读不到相应 AX 标签。不能据此认定编辑器无障碍完整，也未验证任意位置插入、非活动父标签或后台创建。

## 9.2 查询框架与替换子树

锁定版 WebNavigationGetFrameFunction 能全局反查 RenderFrameHost 并核对 BrowserContext。当前跨进程桥仅能证明一个明确的普通标签。getFrame 和 getAllFrames 共用鉴权快照。宿主核对活动文档、RFH 归属和进程，对齐主框架与 loader 后返回完整的已证明树。Runtime 在回复时复验已启用实例、webNavigation 权限与 URL 可见性，校验全树的父边及唯一文档。单项查询要求 tabId 和至少一种选择条件。frameId 与 documentId 同时提供时须同时匹配。无匹配返回 null，非法文档 ID 报错，缺少标签的全局查询明确不可用。

[同 URL 兄弟与嵌套框架实验](../../artifacts/official-chrome-phase9-frames.json)中，每个受控树有一个主框架、两个同 URL 子框架、两个嵌套 srcdoc 和一个 about:blank。夹具把树保存在 storage.session，由受控网页单独刷新其中一个子框架，再次向宿主查询。被替换的框架保持 frameId，原文档和嵌套后代不再可达，兄弟子树身份保持。此前版本在遇到 OOPIF 时拒绝整树。新版的逐帧进程核验见上文。

同一轮暴露了另一条恢复失败路径。一次强制停止后，脚本库有更新文件名的字节，但 Preferences 缺少 persistent_script_url_patterns，重启时未加载注册。另一次注销后磁盘仍留有旧模式。锁定版 ExtensionUserScriptLoader 启动时先检查模式，更新时分别写入偏好和 StateStore。生产栈 0007 在排入脚本库写入后调用真实 PrefService::CommitPendingWrite，把偏好的延迟写入提前调度。[停止后的只读检查](../../artifacts/official-chrome-phase9-persistence.json)验证两个模式和注销后的空集合，并通过两个冷启动文档。两处写入仍异步，任意指令处被杀的原子性没有保证。

## 9.3 双向端口

主文档一次交换会向 Runtime 提交上一轮 JS 批次，再把 Runtime 当前事件交给隔离环境，最后取回新的 JS 批次。旧调度只看后两项，刚提交请求而后台尚未响应时会等待 300 毫秒。现在按整份文档汇总三个方向的活动，允许排队批次至多连续一次立即发送，持续流量恢复 45 毫秒间隔。空闲等待仍为 300 毫秒。调度只影响传输，不参与导航判断、权限验证或脚本阶段认领。

在原版 Violentmonkey 详情页明确允许用户脚本，使用原版编辑器保存 `phase9-start.user.js`，运行 `run_userscript_start.py --crx <原始包> --out <记录>`。测试页一次发出根元素与内联脚本，页面和用户脚本独立读取 performance.now()。观察成功只表示拿到了有效读数，抢先次数单列。对同一临时配置和用户脚本进行[调整前](../../artifacts/official-chrome-phase9-originals-parser.json)与[调整后](../../artifacts/official-chrome-phase9-dispatch.json)对照，三个样本的延迟均下降，仍全部晚于 load。样本不能用于推断一般延迟上限。

对四原包配置，`run_public_fetch.py` 允许同时提供 `--stylus` 与 `--dark-reader` 原始包。配合 `--state disabled --toggle` 和 `--state enabled --toggle` 通过真实管理页开关进行冷启动对照。仅在核对签名包摘要、扩展状态和唯一控制项后切换。

在 scriptProtocol 2 的准备请求中协商 tabPorts。只有双方支持并已经执行的 ISOLATED 世界可以接收标签端口。旧组合保留原有单次消息路径。上游 MessageService::OpenChannelToTabImpl 创建连接并提供扩展端点、来源和发起 URL。HostPort::DispatchOnConnect 拒绝来源、目标与已启用实例不一致的请求。传输层只转发该连接的结构化发送者、消息和关闭事件，扩展不能自行指定发送者。反向使用 OpenChannelToExtension 与已经证明的 RemoteFrame。两个方向仍限同扩展 JSON 和普通主框架。

执行 `python tests/official-chrome-acceptance/run_script_phases.py --toggle --out report.json` 需要已初始化的空测试配置和 AX 输入驱动。脚本由签名扩展实际执行。Worker 发起 tabs.sendMessage、tabs.connect，内容脚本发起 runtime.sendMessage、runtime.connect。两侧都核对各自可见的 sender 字段，端口各往返两次，以另一端的断开事件为结束条件。此测试没有覆盖长期休眠、跨扩展 externally_connectable、MV2 后台、跨框架广播或所有错误分支。

## 9.4 原包复现

用 `run_user_script_policy.py --out report.json` 在空测试配置上检查授权。真实开关只能由操作者在指定扩展详情页打开。另用 `run_original_coexistence.py --violentmonkey <CRX> --ubol <CRX> --out report.json` 验证四款同启用，需要带有已验证样式的 8.6 配置副本和 AX 输入驱动。两项均从 Chrome 菜单走安装流程。原包 Dashboard 和编辑器步骤通过真机界面点按和 Android 输入连接完成，未修改原包。

## 9.5 单扩展回环网络对照

[首次失败及诊断](../../artifacts/official-chrome-phase9-ports.json)覆盖两个独立测试配置。第一轮 42 个请求均到达服务器。第二轮出现其他目标的 Fetch.enable 超时，图片匹配的 COLLAPSE 被当成继续请求。测试还把 Android 调试列表的标签 ID 当成了浏览器协议 targetId，导致错误的挂接判断。现以受控页面会话自身的 Target.getTargetInfo 读取并复核协议身份。

TargetHandler::GetBrowserContexts 提供 defaultBrowserContextId。缺失、非默认上下文、非 page 或有 subtype 时不挂接。用有界线程池分开不同目标的 Fetch.enable。给每次挂接分配独立记录，销毁、分离或失败时按该记录和会话一起失效。延迟回复不能占用后来的目标。请求在调用引擎前后均核对记录和 IPC 会话。当前每次从真实 registry 枚举启用扩展，引擎再次核对启用实例。RulesetMatcherBase::CreateBlockOrCollapseRequestAction 产生的 BLOCK 和 COLLAPSE 都需要取消请求。仅后者的布局折叠标志仍无法传给宿主 renderer。

在已初始化的空测试配置上运行 `python tests/official-chrome-acceptance/run_network_rules.py --out report.json`。签名夹具自身调用 updateDynamicRules、updateSessionRules 及查询接口。测试页发出请求，受控服务器按随机路径计数并禁止缓存。每轮分别核验浏览器加载结果、服务端到达次数与规则状态。停用和启用通过管理页完成。

| 受控 HTTP 阶段 | 发出 | 到达 | 被取消 |
| --- | ---: | ---: | ---: |
| 仅静态规则 | 7 | 4 | 3 |
| 增加动态及会话规则 | 7 | 2 | 5 |
| 冷启动，保留动态规则 | 7 | 3 | 4 |
| 清除动态及会话规则 | 7 | 4 | 3 |
| 停用扩展 | 7 | 7 | 0 |
| 重新启用 | 7 | 4 | 3 |

[复测](../../artifacts/official-chrome-phase9-network.json)覆盖单扩展、已挂接目标、回环 HTTP、静态 block 与更高优先级 allow、脚本、图片、CSS、fetch 和 XHR。普通浏览流量未扩大。还需真实请求来源、tab 与 frame、响应阶段和网络服务生命周期，以及上游 RulesetManager 的多扩展仲裁。当前单扩展 CompositeMatcher 逐个求值并使用首个动作，不能外推至公网、重定向、modifyHeaders、首个主文档请求或原版广告过滤。

### 公网 HTTPS GET Fetch 与 XHR

生产路径使用独立的主文档会话。Chrome 必须提供普通浏览上下文、真实 tab、window、主框架进程号、文档 ID 和可信提交。宿主复核隔离世界挑战、唯一上下文、主框架、loader、HTTPS 来源和 Secure 状态。仅在已启用扩展拥有 DNR 权限时，Runtime 才发放绑定 Binder 会话和文档的短期凭据。页面和脚本均拿不到该凭据。无痕、无法判定上下文、文档变化、过期和跨会话请求不能取得取消权。

Chrome 与 Runtime 的 child ID 分配器互相独立。[早期试验](../../artifacts/official-chrome-phase9-https-order.json)发现相同的进程编号可指向另一端的本地 renderer。Runtime 现在通过 Chromium 的 `ChildProcessHost::GenerateChildProcessUniqueId` 分配宿主映射编号。只有相同 BrowserContext、鉴权会话和真实进程号的存活文档可以共用它。请求仍须匹配原始进程号、来源、递增序列和文档凭据。拒绝映射到本地 RenderProcessHost，不合成本地帧路由。

宿主用同一目标会话的 `Network.requestWillBeSent.requestId` 和 `Fetch.requestPaused.networkId` 关联两份事件，要求相同主框架、文档 loader、脚本发起的 Fetch 或 XHR、GET 与同一无重定向 HTTPS 资源。发起源取自挑战核验后的主框架，出现 Origin 头时必须一致。只保存核对所需字段。拒绝响应阶段、请求体、重复事件、异源头、iframe 和过期文档。两个事件可以倒序到达，300 ms 只限制等候证据的时长。每份文档最多保留 128 项，策略队列最多排队 16 项。证据不足、过载、IPC 失败时原样放行，浏览器不依赖运行时持续在线。

Runtime 将真实发起源、URL、请求种类与 frame data 交给 `WebRequestPermissions::HideRequest` 和 `RulesetManager::EvaluateBeforeRequest`。只执行唯一且仍有权限的已启用扩展获胜的 block 或 collapse。返回时再次核对序列、文档、会话与请求是否有效，由 Chrome 的 Fetch 通道取消请求。Chromium 的 DevToolsURLLoaderInterceptor 为此路径附加 kInspector，驱动要求对应的错误和原因且没有响应。此处没有移植 Network Service，不能支持首段脚本前请求、导航、重定向、响应修改或完整 webRequest 事件。

锁定版 FetchHandler 将 Fetch、XHR 和 EventSource 都映射到 Blink kXhr。暂停事件本身不能区分它们。只采用同一 networkId 绑定的 Network 事件中的 Fetch 和 XHR 类型，拒绝预取、预检、EventSource 和冲突事件。两种请求均按上游 WebRequestResourceType::XHR 参与 DNR。Network 没有暴露 XHR 的 async 参数，不推断其取值。HideRequest 及 DNR 无此依赖，此处的请求投影不可用于派发 webRequest 事件。

复现时在隔离测试配置里用原版编辑器保存[输入脚本](../../tests/official-chrome-acceptance/phase9-network-input.user.js)，通过生产菜单安装签名包。运行 `python tests/official-chrome-acceptance/run_public_fetch.py --crx-directory <以扩展ID命名的原包目录> --state enabled --out <报告>`。安装前可测 `absent`。使用测试输入服务时，可分别指定 `--toggle --state disabled` 和 `--toggle --state enabled`。驱动通过原生管理页开关、冷启动、刷新并点击按钮，读取 Chrome 的网络事件。脚本不执行下载内容。对照见[首次失败](../../artifacts/official-chrome-phase9-https-initial.json)与[启停复测](../../artifacts/official-chrome-phase9-https-fetch.json)。

在空白临时配置运行 `python tests/official-chrome-acceptance/run_public_rules.py --ubol <原包> --out <报告>`。签名夹具在 example.com 文档创建输入按钮。真实点击后，页面发出四个 XHR 和一个 Fetch，不执行响应。独立观察器校验类型、主框架、loader、发起者、TLS、响应、缓存和失败原因。每次导航都更换随机查询串，证据仅保存资源标签。动态与会话规则由原生弹窗内的扩展代码修改。测试只点击按钮、导航及读数。

| [公网观测](../../artifacts/official-chrome-phase9-public-rules.json) | 静态 block 的 XHR | 动态 block 的 XHR | 会话 Fetch | Cloudflare XHR | 同源对照 |
|---|---|---|---|---|---|
| 静态规则 | 取消 | 200 | 200 | 200 | 200 |
| 增加动态 allow、block 及会话 block | 200 | 取消 | 取消 | 200 | 200 |
| 双进程冷启动 | 200 | 取消 | 200 | 200 | 200 |
| 移除动态规则 | 取消 | 200 | 200 | 200 | 200 |
| 安装原版 uBlock Origin Lite 后冷启动 | 取消 | 200 | 200 | 取消 | 200 |
| 管理页停用并冷启动 | 取消 | 200 | 200 | 200 | 200 |
| 管理页重新启用并冷启动 | 取消 | 200 | 200 | 取消 | 200 |

首次从最后一个测试标签关闭后的状态发起第二次安装时，Chrome 未显示可唯一识别的确认框，原生安装器返回 USER_CANCELED。重启后从该临时配置的副本重新选择签名包，确认权限和身份后安装成功。驱动现在在第二次安装前单独冷启动。没有重放确认或放宽窗口焦点检查。该现象的根因仍待查。

独立运行 `run_public_rules.py --conflict --out <报告>` 可比较两个签名夹具。实测从移除动态规则后的测试配置副本开始，重新通过弹窗设置第一款的规则。两次观察之前都冷启动。第一款的动态 allow 优先级 2 覆盖自身静态 block，XHR 返回 200。第二款加入优先级 1 的静态 block 后，该 XHR 被取消。另一资源上第一款的动态 block 在第二款加入优先级 100 的 allow 后仍然生效。两次同源对照均为 TLS 1.3 和 200。环境、输入及逐项结果见[最终双包回归](../../artifacts/official-chrome-phase9-production-regression.json)。与上游 RulesetManager::GetAction 的跨扩展动作优先级一致。未覆盖同类动作按安装先后决胜、重定向或多方请求头修改。

## 9.6 商店服务边界

在空白临时配置运行 `run_store_surface.py --out <报告>`。[官方 Chrome 实测](../../artifacts/official-chrome-phase9-production-regression.json)只读检查商店扩展分类页面。确认 TLS 1.3、200 和稳定的主文档 ID 后，页面主世界的 `beginInstallWithManifest3`、`completeInstall`、`getExtensionStatus` 三项类型均为 `undefined`。没有调用商店 API、读取账号或发起安装。这次结果限于该宿主和该页面，不能判定其他浏览器或服务端的授权。

锁定版 `extensions/browser/api/webstore_private/webstore_private_api.cc` 的 beginInstallWithManifest3 经安装提示建立 InstallApproval。completeInstall 按上下文和 ID 消费待处理授权。WebstoreInstaller 关联下载与授权后交给 CrxInstaller，设置预期扩展 ID 与商店来源。更新另走 `extensions/browser/updater/update_service.cc` 和 update_client。持有一个签名 CRX 不能证明网页获得了商店安装授权。

当前 ChromorphDisabledWebstoreFunction 拒绝 webstorePrivate，运行时的 CheckForUpdates 不提供服务。接通前需证明真实商店文档及账号上下文、安装确认和下载归属、ID 与签名一致性、更新清单来源、提权重新授权及回滚一致性。保留现有本地 CRX3 安装与更新，不传递虚构的商店身份，也未改动发行接口。
