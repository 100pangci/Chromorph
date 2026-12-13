# Chromorph 项目约束

本文件是 Phase 8 及后续工作的长期方向约束。若与临时实现或单个里程碑的便利性冲突，以本文件为准。

## 最高设计原则

1. **官方 Google Chrome 是唯一的完整浏览器。** 普通网页、标签页、工具栏、账户、同步、更新与浏览器产品行为均由官方 Chrome 负责。
2. **只抽取 Chromium／Thorium 的原生扩展子系统及其必要依赖。** 不得在后台运行第二套完整浏览器；允许必要的独立扩展运行时、扩展 Service Worker 进程和扩展页面 renderer，但它们只能服务扩展子系统。
3. **最大程度复用上游原生实现。** 自研代码集中在宿主适配层、宿主委派、跨版本发现与动态嫁接；不得重写扩展 API、权限、DNR、消息、生命周期等上游语义。
4. **保留官方 Chrome 的 APK、包名、签名、账户同步与更新能力。** 不重打包、不替换签名、不改变官方产品身份。
5. **扩展工具栏、菜单、管理页面和 Popup 必须在官方 Chrome 内呈现。** 尽可能直接移植上游开源 UI、布局、资源、模型和 coordinator；不得跳转到另一个浏览器 Activity，也不得用自绘 UI 替代上游实现。
6. **允许必要的独立扩展运行时和 sandboxed renderer，但禁止重新引入完整 Chrome 产品依赖。** 生产 GN 闭包必须保持浏览器产品目标为零；独立运行时不得启动浏览器窗口、Activity 或第二套完整浏览器。
7. **不模拟完整扩展 API，不针对单个扩展堆砌专用兼容代码，不降低原生安全机制。** 安装、权限、Origin、进程隔离、消息发送方校验、DNR 优先级等必须走真实上游对象；不得以夹具专用分支绕过安全检查。

## 运行时边界

- 允许：独立扩展服务进程、扩展 Service Worker 进程、必要的扩展页面 renderer、经鉴权的 Binder／Mojo 宿主通道。
- 禁止：完整 EngineHost 作为生产依赖、第二套完整浏览器、WebView 模拟扩展页面、仅文档不实验、以自绘 UI 替代上游扩展 UI。
- 官方 Chrome 与扩展运行时各自负责 allocator、FeatureList、Mojo、对象销毁和进程生命周期；跨进程只交换经过鉴权的逻辑 ID、代次和结构化数据。

## 永久架构门禁

以下门禁由 `tools/analysis/architecture_gates.py`、`tests/run_tests.py` 和 `.github/workflows/` 自动执行，不得以“临时需要”为由绕过：

1. 官方 Chrome 是唯一完整浏览器；生产制品不得包含启动浏览器 Activity、第二套完整浏览器或 WebView 模拟的扩展页面。
2. 生产 GN 闭包中浏览器产品目标数量必须为 0（`//chrome/android`、`//chrome/browser`、`//chrome/test`、`//content/shell`、`//headless` 等）。
3. 构建脚本不得直接修改上游已有源文件，也不得自行调用 `git apply`／`patch`；上游修改只能来自 `patches/` 中声明、可逆、可复现的补丁栈。
4. 每个上游修改都必须在补丁栈清单中声明；`chromorph-production` 只包含生产闭包真正需要的补丁，浏览器产品专用补丁与历史 EngineHost／reference 补丁不得进入。
5. 生产运行时 APK 不得 `debuggable`，调用方 ACL 只能包含官方 Chrome 包名及其签名摘要；验收 APK 必须单独构建、单独命名、不得发布。
6. 扩展 API、权限、DNR、消息与生命周期必须使用真实上游对象；不得以假 API、夹具分支或降低安全校验的方式“兼容”单个扩展。
7. 跨进程只允许逻辑 ID、代次和结构化数据；禁止传递裸 C++ 指针、对象地址或依赖进程内对象身份。
8. 宿主 hook 必须基于反射、方法签名或特征匹配；禁止硬编码混淆类名、方法序号、偏移或 Chrome 版本。
9. 上游派生组件必须有机器可读的来源记录（`provenance/upstream-provenance.json`）：上游仓库／提交、原始路径、blob 与文件哈希、派生规则及适配补丁。
10. 上游同步必须经 `upstream-watch.yml` → `upstream-sync.yml` → PR 流程；同步工具不得直接推送 `main`，冲突时保留原锁文件并输出冲突报告。
11. `chrome://extensions` 必须是宿主真实标签的 `NativePage`／标签内容区；不得退回 Activity 根覆盖层、`PopupWindow` 或自绘 UI 替代上游页面。
12. 导航同步不得用固定时间窗口猜测语义；`reload`／`download`／`notifyHidingWithBack` 等同形状槽位必须有签名或调用关系证据，候选歧义时 fail-closed。
13. 宿主能力发现失败或候选不唯一时不得采用未经真实验证的候选；解析失败只禁用受影响能力，其余能力继续工作。
14. 禁止以 URL 相等代替标签、文档或导航条目身份；迟到、过期、重复事件不得影响新文档或新运行时会话。
15. 权限、`activeTab`、站点授权与标签级 action 状态必须 fail-closed；无法可靠判定时明确返回不可用，不得虚假成功或静默降级。
16. IME、文本选择与无障碍必须走真实上游对象：页面的 `ImeAdapterImpl`／`ThreadedInputConnection`、`WebContentsImpl` 编辑命令、`SelectionPopupControllerImpl` 选择状态与 `WebContentsAccessibilityImpl`／AXTree。禁止隐藏 `EditText`、`WebView` 模拟、逐字符 JS 注入、截图或 OCR 重建、手工 DOM/语义模型；跨进程只传结构化文本、选区、节点角色与动作。

## 验收纪律

- 每个门禁必须有真实构建产物、静态检查和真机证据；不得以日志、模拟器或静态推断代替真机结论。
- 证据写入 `artifacts/`，文档同步 `docs/STATUS.md`、`docs/COMPATIBILITY.md`、`docs/architecture/` 与 `CHANGELOG.md`。
- 失败时记录真实错误、根因和未覆盖面；阻塞时继续推进可独立完成的静态或有界实验，不伪装通过。
- 每个高风险跨模块修改都应有独立复核；复核发现必须逐条验证，确认后再修复。
- 不以“测试通过”为由保留架构偏差；G5–G9 的验收必须能追溯到上游对象和真实进程行为。

## 安全与设备纪律

- LSPosed／宿主适配层的 hook 必须使用反射、方法签名或特征匹配，禁止硬编码类名、方法序号、偏移或 Chrome 版本。
- 任何设备解锁凭据不得写入文件、日志、证据或提交；每次调试后必须锁屏。
- 运行需要 Java 运行库的构建或工具后，必须清理残留 Java 进程。
- 不提交构建产物、密钥、账户信息或设备私有数据；提交前检查工作区与证据内容。

## 文档入口

- 当前状态与真机证据：`docs/STATUS.md`
- Phase 8 架构、门禁与复现：`docs/architecture/phase8-extension-runtime.md`
- Phase 7 历史基线与 M1–M9：`docs/architecture/engine-host-graft.md`
- 兼容性矩阵：`docs/COMPATIBILITY.md`
- 上游来源与派生清单：`provenance/upstream-provenance.json`
- 自动上游监视／同步／构建／矩阵：`.github/workflows/upstream-watch.yml`、`upstream-sync.yml`、`runtime-build.yml`、`compatibility-matrix.yml`
- 变更记录：`CHANGELOG.md`
